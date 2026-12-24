package com.dobinkim.money

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.browser.customtabs.CustomTabsIntent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.concurrent.TimeUnit

// Same cloud as the Mac app: Google sign-in → Firebase Auth → Firestore REST (no SDK).
// The Mac running the helper uploads users/{uid}/state/*; this phone only reads them
// (plus chatReq/relayResp for one-shot requests such as price charts).

class CloudError(message: String) : Exception(message)

data class Session(val uid: String, val email: String?, val refreshToken: String) {
    companion object {
        private const val PREFS = "cloud"

        fun load(ctx: Context): Session? {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val uid = p.getString("uid", null) ?: return null
            val rt = p.getString("refreshToken", null) ?: return null
            return Session(uid, p.getString("email", null), rt)
        }

        fun clear(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }

    fun save(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        .putString("uid", uid).putString("email", email).putString("refreshToken", refreshToken).apply()
}

/** A Firestore document's fields (strings and timestamps are all we use). */
class CloudDoc(private val fields: JSONObject) {
    fun string(k: String): String? = fields.optJSONObject(k)?.optString("stringValue")?.takeIf { fields.optJSONObject(k)!!.has("stringValue") }
    fun json(k: String): JSONObject? = string(k)?.let { runCatching { JSONObject(it) }.getOrNull() }
    fun date(k: String): Instant? = fields.optJSONObject(k)?.optString("timestampValue")?.let { parseInstant(it) }
}

object Http {
    fun form(v: Map<String, String>) = v.entries.joinToString("&") {
        URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()

    /** Returns (status, body). Blocking: call on Dispatchers.IO. */
    fun request(url: String, method: String = "GET", body: String? = null, contentType: String? = null,
                headers: Map<String, String> = emptyMap()): Pair<Int, String> {
        val rb = body?.toRequestBody((contentType ?: "application/json").toMediaType())
        val req = Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }
            .method(method, rb ?: if (method in setOf("POST", "PATCH")) ByteArray(0).toRequestBody() else null)
            .build()
        client.newCall(req).execute().use { r -> return r.code to (r.body?.string() ?: "") }
    }

    fun json(url: String, method: String = "GET", body: String? = null, contentType: String? = null,
             headers: Map<String, String> = emptyMap()): JSONObject {
        val (code, text) = request(url, method, body, contentType, headers)
        if (code != 200) throw CloudError("클라우드 오류 $code: ${message(text)}")
        return runCatching { JSONObject(text) }.getOrElse { JSONObject() }
    }

    fun message(body: String): String = runCatching {
        val j = JSONObject(body)
        j.optJSONObject("error")?.optString("message")?.takeIf { it.isNotEmpty() }
            ?: j.optString("error_description").takeIf { it.isNotEmpty() }
            ?: body.take(200)
    }.getOrElse { body.take(200) }
}

class CloudClient(private val session: Session) {
    private val apiKey = BuildConfig.FIREBASE_API_KEY
    private val project = BuildConfig.FIREBASE_PROJECT
    private var token: String? = null
    private var expires = 0L
    private val lock = Mutex()

    private suspend fun idToken(): String = lock.withLock {
        token?.let { if (System.currentTimeMillis() < expires - 120_000) return it }
        val j = withContext(Dispatchers.IO) {
            Http.json("https://securetoken.googleapis.com/v1/token?key=$apiKey", "POST",
                Http.form(mapOf("grant_type" to "refresh_token", "refresh_token" to session.refreshToken)),
                "application/x-www-form-urlencoded")
        }
        val t = j.optString("id_token").ifEmpty { throw CloudError("로그인이 만료됐어요 — 다시 로그인해주세요") }
        token = t
        expires = System.currentTimeMillis() + (j.optString("expires_in").toLongOrNull() ?: 3600) * 1000
        t
    }

    private fun docUrl(path: String) =
        "https://firestore.googleapis.com/v1/projects/$project/databases/(default)/documents/users/${session.uid}/$path"

    /** null when the document doesn't exist yet. */
    suspend fun get(path: String): CloudDoc? {
        val auth = mapOf("Authorization" to "Bearer ${idToken()}")
        return withContext(Dispatchers.IO) {
            val (code, body) = Http.request(docUrl(path), headers = auth)
            when (code) {
                404 -> null
                200 -> CloudDoc(JSONObject(body).optJSONObject("fields") ?: JSONObject())
                else -> throw CloudError("클라우드 오류 $code: ${Http.message(body)}")
            }
        }
    }

    /** Upsert: String → stringValue, numbers → doubleValue. */
    suspend fun put(path: String, values: Map<String, Any>) {
        val fields = JSONObject()
        values.forEach { (k, v) ->
            when (v) {
                is String -> fields.put(k, JSONObject().put("stringValue", v))
                is Number -> fields.put(k, JSONObject().put("doubleValue", v.toDouble()))
            }
        }
        fields.put("updated", JSONObject().put("timestampValue", Instant.now().toString()))
        val auth = mapOf("Authorization" to "Bearer ${idToken()}")
        withContext(Dispatchers.IO) {
            val (code, body) = Http.request(docUrl(path), "PATCH", JSONObject().put("fields", fields).toString(),
                "application/json", auth)
            if (code != 200) throw CloudError("클라우드 오류 $code: ${Http.message(body)}")
        }
    }

    suspend fun delete(path: String) {
        val auth = mapOf("Authorization" to "Bearer ${idToken()}")
        withContext(Dispatchers.IO) { Http.request(docUrl(path), "DELETE", headers = auth) }
    }
}

/**
 * Google sign-in with the Mac app's OAuth client: PKCE + a loopback redirect to a one-shot
 * listener on 127.0.0.1 in this app, opened in a Custom Tab.
 */
object GoogleSignIn {
    const val RETURN_URI = "com.dobinkim.money://signed-in"

    val configured get() = BuildConfig.FIREBASE_API_KEY.isNotEmpty() && BuildConfig.GOOGLE_CLIENT_ID.isNotEmpty()

    @Volatile private var server: ServerSocket? = null

    /** Stops waiting for the browser (the user closed the Google page). */
    fun cancel() { runCatching { server?.close() } }

    suspend fun signIn(ctx: Context): Session = withContext(Dispatchers.IO) {
        if (!configured) throw CloudError("클라우드 설정(cloud-config.json)이 앱에 없어요")
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).also { this@GoogleSignIn.server = it }.use { server ->
            val redirect = "http://127.0.0.1:${server.localPort}"
            val verifier = random(32)
            val challenge = b64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
            val state = random(16)
            val auth = Uri.parse("https://accounts.google.com/o/oauth2/v2/auth").buildUpon()
                .appendQueryParameter("client_id", BuildConfig.GOOGLE_CLIENT_ID)
                .appendQueryParameter("redirect_uri", redirect)
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("scope", "openid email profile")
                .appendQueryParameter("code_challenge", challenge)
                .appendQueryParameter("code_challenge_method", "S256")
                .appendQueryParameter("state", state)
                .appendQueryParameter("prompt", "select_account")
                .build()
            withContext(Dispatchers.Main) { CustomTabsIntent.Builder().build().launchUrl(ctx, auth) }

            val q = waitForCallback(server)
            q["error"]?.let { throw CloudError("로그인 취소됨 ($it)") }
            if (q["state"] != state) throw CloudError("로그인 취소됨 (state mismatch)")
            val code = q["code"] ?: throw CloudError("로그인 취소됨")

            val tok = Http.json("https://oauth2.googleapis.com/token", "POST", Http.form(mapOf(
                "code" to code, "client_id" to BuildConfig.GOOGLE_CLIENT_ID,
                "client_secret" to BuildConfig.GOOGLE_CLIENT_SECRET, "redirect_uri" to redirect,
                "grant_type" to "authorization_code", "code_verifier" to verifier,
            )), "application/x-www-form-urlencoded")
            val googleId = tok.optString("id_token").ifEmpty { throw CloudError("Google이 id_token을 주지 않았어요") }

            val fb = Http.json(
                "https://identitytoolkit.googleapis.com/v1/accounts:signInWithIdp?key=${BuildConfig.FIREBASE_API_KEY}",
                "POST", JSONObject()
                    .put("postBody", "id_token=$googleId&providerId=google.com")
                    .put("requestUri", "http://localhost")
                    .put("returnSecureToken", true)
                    .put("returnIdpCredential", true).toString(),
                "application/json")
            val uid = fb.optString("localId")
            val refresh = fb.optString("refreshToken")
            if (uid.isEmpty() || refresh.isEmpty()) throw CloudError("Firebase 로그인 응답이 이상해요")
            Session(uid, fb.optString("email").ifEmpty { null }, refresh).also { it.save(ctx) }
        }
    }

    /** Serves the redirect page and returns its query once Google sends the browser back. */
    private fun waitForCallback(server: ServerSocket): Map<String, String> {
        server.soTimeout = 300_000
        val deadline = System.currentTimeMillis() + 300_000
        while (System.currentTimeMillis() < deadline) {
            val sock = try { server.accept() } catch (e: SocketTimeoutException) { break }
            sock.use { s ->
                s.soTimeout = 10_000
                val line = try { s.getInputStream().bufferedReader().readLine() ?: "" } catch (e: IOException) { "" }
                val target = line.split(" ").getOrNull(1) ?: ""
                val path = target.substringBefore("?")
                val query = target.substringAfter("?", "").split("&").filter { it.contains("=") }.associate {
                    URLDecoder.decode(it.substringBefore("="), "UTF-8") to URLDecoder.decode(it.substringAfter("="), "UTF-8")
                }
                val isCallback = path == "/" && ("code" in query || "error" in query)
                val html = if (isCallback) page("code" in query) else "not found"
                val head = "HTTP/1.1 ${if (isCallback) "200 OK" else "404 Not Found"}\r\n" +
                    "Content-Type: text/html; charset=utf-8\r\nContent-Length: ${html.toByteArray().size}\r\n" +
                    "Connection: close\r\n\r\n"
                runCatching { s.getOutputStream().apply { write((head + html).toByteArray()); flush() } }
                if (isCallback) return query
            }
        }
        throw CloudError("로그인 시간이 초과됐어요")
    }

    private fun page(ok: Boolean): String {
        val title = if (ok) "로그인됐어요" else "로그인이 취소됐어요"
        val body = if (ok) "앱으로 돌아가면 포트폴리오가 보여요." else "아무것도 바뀌지 않았어요. 앱에서 다시 시도해주세요."
        return """
        <!doctype html><html lang="ko"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1"><title>money — $title</title>
        <style>
        :root{--bg:#f4f8f5;--card:#fff;--ink:#0f1f16;--sub:#5b6b61;--line:#e3ebe6;--green:#064E3B}
        @media (prefers-color-scheme:dark){:root{--bg:#0d1410;--card:#151e18;--ink:#e8f1eb;--sub:#94a69b;--line:#24302a}}
        *{box-sizing:border-box;margin:0}
        body{min-height:100vh;display:grid;place-items:center;background:var(--bg);color:var(--ink);
          font:16px/1.5 system-ui,-apple-system,Roboto,sans-serif;padding:24px}
        .card{width:100%;max-width:380px;background:var(--card);border:1px solid var(--line);border-radius:20px;padding:36px 28px;text-align:center}
        h1{font-size:22px;font-weight:650;margin-bottom:6px}
        p{color:var(--sub)}
        a{display:block;margin-top:24px;padding:14px;border-radius:14px;background:var(--green);color:#fff;text-decoration:none;font-weight:600}
        </style></head><body><main class="card">
        <h1>$title</h1><p>$body</p><a href="$RETURN_URI">앱으로 돌아가기</a>
        </main><script>setTimeout(function(){location.href="$RETURN_URI"},300)</script></body></html>
        """.trimIndent()
    }

    private fun random(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }.let(::b64)
    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
}

/** Python emits "…+00:00" with microseconds; Instant.parse wants Z / offset. */
fun parseInstant(raw: String): Instant? = runCatching {
    java.time.OffsetDateTime.parse(raw).toInstant()
}.getOrElse { runCatching { Instant.parse(raw) }.getOrNull() }
