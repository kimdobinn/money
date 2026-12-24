package com.dobinkim.money

import androidx.compose.ui.graphics.Color
import java.text.DecimalFormat
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.abs

// Same formatting rules as app/Shared/Format.swift.

class Money(code: String, private val fx: FX) {
    val currency = if (code in setOf("USD", "SGD", "KRW")) code else "USD"

    fun convert(usd: Double) = when (currency) {
        "SGD" -> usd * (fx.usdSgd ?: 1.0)
        "KRW" -> usd * (fx.usdKrw ?: 1.0)
        else -> usd
    }

    fun full(usd: Double, signed: Boolean = false) = Fmt.amount(convert(usd), currency, signed)

    /** "S$154.2K" / "₩1.62억" */
    fun compact(usd: Double): String {
        val v = convert(usd)
        val sign = if (v < 0) "-" else ""
        val a = abs(v)
        if (currency == "KRW") return when {
            a >= 1e8 -> "$sign₩${"%.2f".format(a / 1e8)}억"
            a >= 1e4 -> "$sign₩${"%.0f".format(a / 1e4)}만"
            else -> "$sign₩${"%.0f".format(a)}"
        }
        val s = Fmt.symbol(currency)
        return when {
            a >= 1e6 -> "$sign$s${"%.2f".format(a / 1e6)}M"
            a >= 1e4 -> "$sign$s${"%.1f".format(a / 1e3)}K"
            else -> "$sign$s${"%.0f".format(a)}"
        }
    }
}

object Fmt {
    fun symbol(code: String) = when (code) {
        "USD" -> "$"; "SGD" -> "S$"; "KRW" -> "₩"; "HKD" -> "HK$"; "EUR" -> "€"; "GBP" -> "£"; "JPY" -> "¥"
        else -> "$code "
    }

    private fun digits(code: String) = if (code == "KRW" || code == "JPY") 0 else 2

    fun amount(v: Double, currency: String, signed: Boolean = false, digits: Int? = null): String {
        val d = digits ?: digits(currency)
        val f = DecimalFormat(if (d == 0) "#,##0" else "#,##0." + "0".repeat(d))
        val sign = if (v < 0) "-" else if (signed && v > 0) "+" else ""
        return sign + symbol(currency) + f.format(abs(v))
    }

    fun price(v: Double?, currency: String): String {
        v ?: return "—"
        return amount(v, currency, digits = if (currency == "KRW") 0 else if (v < 1) 4 else 2)
    }

    fun pct(v: Double?): String {
        if (v == null || !v.isFinite()) return "—"
        return (if (v > 0) "+" else if (v < 0) "-" else "") + "%.2f%%".format(abs(v) * 100)
    }

    fun arrowPct(v: Double?): String {
        if (v == null || !v.isFinite()) return "—"
        return (if (v > 0) "▲" else if (v < 0) "▼" else "") + "%.2f%%".format(abs(v) * 100)
    }

    fun qty(v: Double): String = DecimalFormat(if (v == Math.rint(v)) "#,##0" else "#,##0.####").format(v)

    fun relative(t: Instant?): String {
        t ?: return "—"
        val s = Duration.between(t, Instant.now()).seconds
        return when {
            s < 60 -> "방금"
            s < 3600 -> "${s / 60}분 전"
            s < 86400 -> "${s / 3600}시간 전"
            else -> DateTimeFormatter.ofPattern("M/d HH:mm").withZone(ZoneId.systemDefault()).format(t)
        }
    }
}

/** 한국식(상승=빨강, 하락=파랑) or 미국식(상승=초록, 하락=빨강). */
class PLColors(style: String?) {
    private val us = style == "us"
    val up = if (us) Color(0xFF21A861) else Color(0xFFF04545)
    val down = if (us) Color(0xFFF04545) else Color(0xFF3373F2)

    fun of(v: Double?, neutral: Color): Color = when {
        v == null || v == 0.0 -> neutral
        v > 0 -> up
        else -> down
    }
}

object BrokerStyle {
    fun color(id: String) = when (id) {
        "toss" -> Color(0xFF3082F5)
        "ibkr" -> Color(0xFFF5942E)
        else -> Color.Gray
    }

    fun short(id: String) = when (id) {
        "toss" -> "토스"; "ibkr" -> "IBKR"; else -> id
    }
}
