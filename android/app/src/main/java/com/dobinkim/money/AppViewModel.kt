package com.dobinkim.money

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("app", Context.MODE_PRIVATE)

    var session by mutableStateOf(Session.load(app)); private set
    var portfolio by mutableStateOf<Portfolio?>(null); private set
    var watchlist by mutableStateOf<List<WatchItem>>(emptyList()); private set
    var history by mutableStateOf<Map<String, History>>(emptyMap()); private set
    var updated by mutableStateOf<Instant?>(null); private set
    var error by mutableStateOf<String?>(null); private set
    var loading by mutableStateOf(false); private set
    var signingIn by mutableStateOf(false); private set
    var demo by mutableStateOf(false); private set

    /** "" = follow the Mac's setting. */
    var currencyOverride by mutableStateOf(prefs.getString("currency", "") ?: ""); private set
    var historyRange by mutableStateOf(prefs.getString("historyRange", "1M") ?: "1M"); private set

    private var client: CloudClient? = session?.let(::CloudClient)
    private var historyAt = 0L

    val money get() = portfolio?.let { Money(currencyOverride.ifEmpty { it.displayCurrency }, it.fx) }
    val colors get() = PLColors(portfolio?.colorStyle)

    fun setCurrency(c: String) { currencyOverride = c; prefs.edit().putString("currency", c).apply() }
    fun setRange(r: String) { historyRange = r; prefs.edit().putString("historyRange", r).apply() }

    private var signInJob: kotlinx.coroutines.Job? = null

    fun cancelSignIn() {
        signInJob?.cancel()
        GoogleSignIn.cancel()
        signingIn = false
    }

    fun signIn(ctx: Context) {
        if (signingIn) return
        signingIn = true
        error = null
        signInJob = viewModelScope.launch {
            try {
                val s = GoogleSignIn.signIn(ctx)
                session = s
                client = CloudClient(s)
                refresh(force = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (signingIn) error = e.message ?: "로그인 실패"
            } finally {
                signingIn = false
            }
        }
    }

    fun signOut() {
        Session.clear(getApplication())
        session = null; client = null; portfolio = null; watchlist = emptyList(); history = emptyMap()
        updated = null; error = null; demo = false
    }

    fun showDemo() {
        demo = true
        val d = Demo.make()
        portfolio = d.first; watchlist = d.second; history = d.third; updated = Instant.now()
    }

    /** Called every 30 s while the app is on screen (the Mac uploads price moves every 30 s). */
    suspend fun refresh(force: Boolean = false) {
        if (demo) return
        val c = client ?: return
        loading = true
        try {
            val doc = c.get("state/live")
            val p = doc?.json("portfolio")?.let(Portfolio::parse)
            if (doc == null || p == null) {
                error = "아직 올라온 데이터가 없어요 — Mac mini에서 같은 Google 계정으로 로그인해주세요"
            } else {
                portfolio = p
                watchlist = WatchItem.list(doc.json("watchlist"))
                updated = doc.date("updated")
                error = null
            }
            if (force || System.currentTimeMillis() - historyAt > 300_000) {
                c.get("state/history")?.json("ranges")?.let { history = parseHistory(it) }
                historyAt = System.currentTimeMillis()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "불러오지 못했어요"
        } finally {
            loading = false
        }
    }

    // ---- one-shot requests to the Mac mini (helper/brokerd/chat_relay.py) ----

    private val chartCache = mutableMapOf<String, Pair<PriceChart, Long>>()
    private var presenceAt = 0L

    suspend fun chart(symbol: String, range: String): PriceChart {
        if (demo) return Demo.chart(symbol, range)
        val c = client ?: throw CloudError("로그인이 필요해요")
        val key = "$symbol|$range"
        val ttl = if (range == "1D") 25_000 else 110_000
        chartCache[key]?.let { (v, at) -> if (System.currentTimeMillis() - at < ttl) return v }
        if (System.currentTimeMillis() - presenceAt > 60_000) {
            presenceAt = System.currentTimeMillis()
            runCatching { c.put("chatReq/presence", mapOf("until" to Instant.now().epochSecond + 180.0)) }
        }
        val rid = UUID.randomUUID().toString()
        c.put("chatReq/$rid", mapOf("op" to "chart", "symbol" to symbol, "range" to range,
            "created" to Instant.now().epochSecond.toDouble()))
        val started = System.currentTimeMillis()
        try {
            while (System.currentTimeMillis() - started < 35_000) {
                delay(600)
                val doc = c.get("relayResp/$rid") ?: continue
                runCatching { c.delete("relayResp/$rid") }
                if (doc.string("status") == "error") throw CloudError(doc.string("error") ?: "차트 오류")
                val v = doc.json("data")?.let(PriceChart::parse) ?: throw CloudError("Mac mini 응답을 읽지 못했어요")
                chartCache[key] = v to System.currentTimeMillis()
                return v
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { runCatching { c.delete("chatReq/$rid") } }
            throw e
        }
        runCatching { c.delete("chatReq/$rid") }
        throw CloudError("Mac mini가 응답하지 않아요 — Mac mini가 켜져 있는지 확인해주세요")
    }
}
