package com.dobinkim.money

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

// Mirrors the helper's JSON (helper/brokerd/aggregate.py, engine.py), as uploaded to state/live.

private fun JSONObject.d(k: String): Double? = if (has(k) && !isNull(k)) optDouble(k).takeIf { !it.isNaN() } else null
private fun JSONObject.s(k: String): String? = if (has(k) && !isNull(k)) optString(k) else null
private fun JSONObject.t(k: String): Instant? = s(k)?.let(::parseInstant)
private inline fun <T> JSONArray?.map(f: (JSONObject) -> T): List<T> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }.map(f)

data class FX(val usdKrw: Double?, val usdSgd: Double?)

data class Totals(
    val marketValueUSD: Double, val costBasisUSD: Double, val unrealizedPLUSD: Double, val unrealizedPLPct: Double?,
    val dayPLUSD: Double, val dayPLPct: Double?, val cashUSD: Double, val netWorthUSD: Double,
)

data class KRWSummary(val costKRW: Double, val valueKRW: Double, val plKRW: Double, val plPct: Double?,
                      val pricePLKRW: Double, val fxPLKRW: Double)

data class Broker(
    val id: String, val name: String, val status: String, val source: String, val asOf: Instant?,
    val message: String?, val cached: Boolean, val marketValueUSD: Double, val dayPLUSD: Double,
    val cashUSD: Double, val positions: Int, val krw: KRWSummary?,
) {
    val isLive get() = source in setOf("api", "gateway", "webapi") && !cached
}

data class Leg(val broker: String, val quantity: Double)

data class Position(
    val symbol: String, val name: String, val market: String, val currency: String, val quantity: Double,
    val avgCost: Double?, val lastPrice: Double?, val prevClose: Double?, val marketValue: Double?,
    val unrealizedPL: Double?, val unrealizedPLPct: Double?, val dayChangePct: Double?, val dayPL: Double?,
    val marketValueUSD: Double?, val weight: Double, val legs: List<Leg>,
) {
    val id get() = "$symbol|$currency"
}

data class Portfolio(
    val asOf: Instant?, val displayCurrency: String, val colorStyle: String, val fx: FX, val totals: Totals,
    val brokers: List<Broker>, val positions: List<Position>,
) {
    companion object {
        fun parse(j: JSONObject): Portfolio {
            val t = j.optJSONObject("totals") ?: JSONObject()
            val fx = j.optJSONObject("fx") ?: JSONObject()
            return Portfolio(
                asOf = j.t("asOf"),
                displayCurrency = j.s("displayCurrency") ?: "USD",
                colorStyle = j.s("colorStyle") ?: "kr",
                fx = FX(fx.d("USDKRW"), fx.d("USDSGD")),
                totals = Totals(
                    t.d("marketValueUSD") ?: 0.0, t.d("costBasisUSD") ?: 0.0, t.d("unrealizedPLUSD") ?: 0.0,
                    t.d("unrealizedPLPct"), t.d("dayPLUSD") ?: 0.0, t.d("dayPLPct"), t.d("cashUSD") ?: 0.0,
                    t.d("netWorthUSD") ?: 0.0,
                ),
                brokers = j.optJSONArray("brokers").map { b ->
                    Broker(
                        b.s("id") ?: "", b.s("name") ?: "", b.s("status") ?: "", b.s("source") ?: "", b.t("asOf"),
                        b.s("message"), b.optBoolean("cached", false), b.d("marketValueUSD") ?: 0.0,
                        b.d("dayPLUSD") ?: 0.0, b.d("cashUSD") ?: 0.0, b.optInt("positions"),
                        b.optJSONObject("krw")?.let { k ->
                            KRWSummary(k.d("costKRW") ?: 0.0, k.d("valueKRW") ?: 0.0, k.d("plKRW") ?: 0.0,
                                k.d("plPct"), k.d("pricePLKRW") ?: 0.0, k.d("fxPLKRW") ?: 0.0)
                        },
                    )
                },
                positions = j.optJSONArray("positions").map { p ->
                    Position(
                        p.s("symbol") ?: "", p.s("name") ?: "", p.s("market") ?: "", p.s("currency") ?: "USD",
                        p.d("quantity") ?: 0.0, p.d("avgCost"), p.d("lastPrice"), p.d("prevClose"),
                        p.d("marketValue"), p.d("unrealizedPL"), p.d("unrealizedPLPct"), p.d("dayChangePct"),
                        p.d("dayPL"), p.d("marketValueUSD"), p.d("weight") ?: 0.0,
                        p.optJSONArray("legs").map { l -> Leg(l.s("broker") ?: "", l.d("quantity") ?: 0.0) },
                    )
                },
            )
        }
    }
}

data class WatchItem(
    val symbol: String, val name: String?, val englishName: String?, val market: String, val currency: String?,
    val starred: Boolean, val price: Double?, val changePct: Double?, val spark: List<Double>, val heldQty: Double?,
) {
    val ccy get() = currency ?: if (market == "KR") "KRW" else "USD"
    val displayName get() = name?.takeIf { it.isNotEmpty() && it != symbol } ?: englishName ?: symbol

    companion object {
        fun list(j: JSONObject?): List<WatchItem> = j?.optJSONArray("items").map { w ->
            val sp = w.optJSONArray("spark")
            WatchItem(
                w.s("symbol") ?: "", w.s("name"), w.s("englishName"), w.s("market") ?: "", w.s("currency"),
                w.optBoolean("starred"), w.d("price"), w.d("changePct"),
                if (sp == null) emptyList() else (0 until sp.length()).map { sp.optDouble(it) }.filter { !it.isNaN() },
                w.optJSONObject("held")?.d("quantity"),
            )
        }
    }
}

data class HistoryPoint(val t: Instant, val valueUSD: Double?, val investedUSD: Double?)
data class History(val range: String, val intraday: Boolean, val points: List<HistoryPoint>)

fun parseHistory(j: JSONObject?): Map<String, History> {
    if (j == null) return emptyMap()
    return j.keys().asSequence().mapNotNull { r ->
        val h = j.optJSONObject(r) ?: return@mapNotNull null
        r to History(r, h.optBoolean("intraday"), h.optJSONArray("points").map { p ->
            HistoryPoint(p.t("t") ?: Instant.EPOCH, p.d("valueUSD"), p.d("investedUSD"))
        })
    }.toMap()
}

data class PricePoint(val t: Instant, val price: Double)
data class PriceChart(val symbol: String, val range: String, val intraday: Boolean, val prevClose: Double?,
                      val points: List<PricePoint>) {
    companion object {
        fun parse(j: JSONObject) = PriceChart(
            j.s("symbol") ?: "", j.s("range") ?: "", j.optBoolean("intraday"), j.d("prevClose"),
            j.optJSONArray("points").map { p -> PricePoint(p.t("t") ?: Instant.EPOCH, p.d("price") ?: 0.0) },
        )
    }
}
