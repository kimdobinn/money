package com.dobinkim.money

import java.time.Duration
import java.time.Instant
import kotlin.math.sin

/** Made-up numbers for checking the layout without signing in (adb: --ez demo true). Never uploaded. */
object Demo {
    fun make(): Triple<Portfolio, List<WatchItem>, Map<String, History>> {
        fun pos(sym: String, name: String, mkt: String, ccy: String, q: Double, avg: Double, px: Double, prev: Double,
                usdRate: Double, broker: String): Position {
            val mv = q * px
            return Position(sym, name, mkt, ccy, q, avg, px, prev, mv, mv - q * avg, px / avg - 1, px / prev - 1,
                q * (px - prev), mv / usdRate, 0.0, listOf(Leg(broker, q)))
        }
        val krw = 1385.0
        val ps = listOf(
            pos("QLD", "ProShares Ultra QQQ", "US", "USD", 120.0, 61.2, 75.18, 75.98, 1.0, "toss"),
            pos("VOO", "Vanguard S&P 500", "US", "USD", 18.0, 470.0, 541.3, 538.9, 1.0, "ibkr"),
            pos("AAPL", "Apple", "US", "USD", 25.0, 182.5, 231.4, 229.8, 1.0, "ibkr"),
            pos("005930", "삼성전자", "KR", "KRW", 40.0, 71200.0, 68400.0, 69100.0, krw, "toss"),
        )
        val mvUSD = ps.sumOf { it.marketValueUSD ?: 0.0 }
        val cash = 4210.0
        val dayPL = ps.sumOf { (it.dayPL ?: 0.0) / (if (it.currency == "KRW") krw else 1.0) }
        val cost = ps.sumOf { it.quantity * (it.avgCost ?: 0.0) / (if (it.currency == "KRW") krw else 1.0) }
        val positions = ps.map { it.copy(weight = (it.marketValueUSD ?: 0.0) / mvUSD) }.sortedByDescending { it.weight }
        val p = Portfolio(
            Instant.now(), "KRW", "kr", FX(krw, 1.34),
            Totals(mvUSD, cost, mvUSD - cost, (mvUSD - cost) / cost, dayPL, dayPL / (mvUSD - dayPL), cash, mvUSD + cash),
            listOf(
                Broker("toss", "토스증권", "ok", "webapi", Instant.now(), null, false, 10997.0, -96.0, 1200.0, 2, null),
                Broker("ibkr", "Interactive Brokers", "ok", "gateway", Instant.now(), null, false, 15528.0, 83.0, 3010.0, 2, null),
            ),
            positions,
        )
        fun spark(base: Double, drift: Double) = (0 until 40).map { base * (1 + drift * it / 40 + 0.004 * sin(it * 0.9)) }
        val w = listOf(
            WatchItem("QLD", null, "ProShares Ultra QQQ", "US", "USD", true, 75.18, -0.0105, spark(76.0, -0.01), 120.0),
            WatchItem("TQQQ", null, "ProShares UltraPro QQQ", "US", "USD", true, 82.41, -0.0158, spark(83.7, -0.016), null),
            WatchItem("NVDA", null, "NVIDIA", "US", "USD", false, 184.9, 0.0213, spark(181.0, 0.021), null),
            WatchItem("000660", "SK하이닉스", "SK hynix", "KR", "KRW", false, 214500.0, 0.0071, spark(213000.0, 0.007), null),
        )
        val now = Instant.now()
        val ranges = mapOf("1D" to 1L, "1W" to 7L, "1M" to 30L, "3M" to 90L, "YTD" to 335L, "1Y" to 365L, "ALL" to 900L)
        val h = ranges.mapValues { (r, days) ->
            val n = 80
            History(r, r == "1D", (0..n).map { i ->
                val f = i.toDouble() / n
                val v = (mvUSD + cash) * (1 - 0.18 * (1 - f) * days / 900 + 0.012 * sin(i * 0.37 + days))
                HistoryPoint(now.minus(Duration.ofMinutes((days * 1440 * (1 - f)).toLong())), v,
                    (mvUSD + cash) * (0.86 - 0.2 * (1 - f) * days / 900))
            })
        }
        return Triple(p, w, h)
    }

    fun chart(symbol: String, range: String): PriceChart {
        val now = Instant.now()
        val base = 75.0
        return PriceChart(symbol, range, range == "1D", base, (0..60).map { i ->
            PricePoint(now.minus(Duration.ofHours((60 - i).toLong())), base * (1 + 0.03 * sin(i * 0.2) + 0.001 * i))
        })
    }
}
