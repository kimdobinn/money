"""Ready-made reports for the assistant (연간 리포트, 월간 리포트, 투자 성적표, 베스트 & 워스트 거래).

The app sends a short visible message plus a report key ("year:2026", "month:2026-12", "grades:2026",
"trades:2026"). Every number is computed here from the trade records and daily closes; Claude gets them
as JSON with writing instructions, so it explains figures instead of working them out.

profit over a period = realized (average cost) + unrealized at the end − unrealized at the start.
"""
from __future__ import annotations

import json
import logging
import re
from bisect import bisect_right
from collections import defaultdict
from datetime import date, timedelta

log = logging.getLogger("brokerd.report")

KEY = re.compile(r"^(year|grades|trades):(\d{4})$|^(month):(\d{4}-(?:0[1-9]|1[0-2]))$")
BENCH = ("QQQ", "VOO")
EPS = 1e-6


def parse(key) -> tuple[str, date, date] | None:
    """'month:2026-12' → ('month', first day, last day)."""
    m = KEY.match(key) if isinstance(key, str) else None
    if not m:
        return None
    if m[3]:
        start = date.fromisoformat(m[4] + "-01")
        return "month", start, (start + timedelta(days=32)).replace(day=1) - timedelta(days=1)
    y = int(m[2])
    return (m[1], date(y, 1, 1), date(y, 12, 31)) if y > 0 else None


# ---- trade records --------------------------------------------------------
class Prices:
    def __init__(self, closes: dict[str, list[tuple[str, float]]]):
        self._s = {k: ([d for d, _ in v], [c for _, c in v]) for k, v in closes.items() if v}

    def at(self, sym: str, d: str) -> float | None:
        """Last close on or before d."""
        ds, cs = self._s.get(sym, ((), ()))
        i = bisect_right(ds, d) - 1
        return cs[i] if i >= 0 else None

    def days(self) -> set[str]:
        return {d for ds, _ in self._s.values() for d in ds}

    def mean(self, sym: str, after: str, until: str) -> float | None:
        ds, cs = self._s.get(sym, ((), ()))
        v = [c for d, c in zip(ds, cs) if after < d <= until]
        return sum(v) / len(v) if v else self.at(sym, until)


def events(trades: list[dict], px: Prices) -> list[dict]:
    """Trades in order, buys first within a day. Rows without a price are either a split / transfer pair
    (both directions on one day: shares change, cost doesn't) or not settled yet (priced at that day's close)."""
    groups: dict[tuple, list[dict]] = defaultdict(list)
    out = []
    for t in trades:
        if t["price"] is None:
            groups[(t["broker"], t["symbol"], t["currency"], t["date"][:10])].append(t)
        else:
            out.append({**t, "date": t["date"][:10], "kind": "trade", "estimated": False})
    for (b, s, c, d), rows in groups.items():
        base = {"broker": b, "symbol": s, "currency": c, "date": d}
        if any(r["qty"] > 0 for r in rows) and any(r["qty"] < 0 for r in rows):
            out.append({**base, "qty": sum(r["qty"] for r in rows), "price": 0.0, "kind": "split", "estimated": False})
        else:
            for r in rows:
                if (p := px.at(s, d)) is not None:
                    out.append({**base, "qty": r["qty"], "price": p, "kind": "trade", "estimated": True})
    out.sort(key=lambda e: (e["date"], e["kind"] != "split", e["qty"] < 0))
    return out


def openings(evs: list[dict]) -> dict[tuple, tuple[float, float]]:
    """Shares that must have been there before the records start (sold more than was ever bought),
    at the first recorded price: (broker, symbol, currency) → (qty, price)."""
    run, low, first = defaultdict(float), defaultdict(float), {}
    for e in evs:
        k = (e["broker"], e["symbol"], e["currency"])
        run[k] += e["qty"]
        low[k] = min(low[k], run[k])
        if e["kind"] == "trade":
            first.setdefault(k, e["price"])
    return {k: (-v, first[k]) for k, v in low.items() if v < -EPS and k in first}


# ---- the numbers ----------------------------------------------------------
def build(start: date, end: date, today: date, trades: list[dict], closes: dict[str, list[tuple[str, float]]],
          p: dict, fx_usd: dict[str, float]) -> dict:
    """p: portfolio JSON (what the brokers report now). fx_usd: currency → USD."""
    px = Prices(closes)
    evs = [e for e in events(trades, px) if e["currency"] in fx_usd]
    live, running = end >= today, end > today
    end = min(end, today)
    s_iso, e_iso = start.isoformat(), end.isoformat()
    before = (start - timedelta(days=1)).isoformat()

    qty: dict[tuple, float] = defaultdict(float)
    cost: dict[tuple, float] = defaultdict(float)
    for k, (q, price) in openings(evs).items():
        qty[k], cost[k] = q, q * price
    realized: dict[str, float] = defaultdict(float)   # USD, inside the period
    sales: list[dict] = []
    flows: list[tuple[str, float]] = []               # (date, USD put in; negative = taken out)
    unpriced: set[str] = set()

    def apply(e: dict) -> None:
        k, fx = (e["broker"], e["symbol"], e["currency"]), fx_usd[e["currency"]]
        inside = e["date"] >= s_iso
        if e["kind"] == "split" or e["qty"] > 0:
            qty[k] += e["qty"]
            cost[k] += e["qty"] * e["price"]
        else:
            n = -e["qty"]
            basis = cost[k] * min(1.0, n / qty[k]) if qty[k] > EPS else n * e["price"]
            gain = (n * e["price"] - basis) * fx
            qty[k] -= n
            cost[k] -= basis
            if qty[k] < EPS:
                qty[k] = cost[k] = 0.0
            if inside:
                realized[e["symbol"]] += gain
                sales.append({"date": e["date"], "symbol": e["symbol"], "shares": n, "price": e["price"],
                              "avgCost": basis / n, "gainUSD": gain, "gainPct": gain / (basis * fx) if basis else None})
        if inside and e["kind"] == "trade":
            flows.append((e["date"], e["qty"] * e["price"] * fx))

    def mark(d: str) -> tuple[float, dict[str, float]]:
        """Market value and unrealized P/L per symbol, from the records."""
        value, unreal = 0.0, defaultdict(float)
        for (_, s, c), q in qty.items():
            if q <= EPS:
                continue
            price = px.at(s, d)
            if price is None:
                unpriced.add(s)   # no close known: worth its cost, no P/L
                price = cost[(_, s, c)] / q
            value += q * price * fx_usd[c]
            unreal[s] += (q * price - cost[(_, s, c)]) * fx_usd[c]
        return value, unreal

    i = 0
    while i < len(evs) and evs[i]["date"] < s_iso:
        apply(evs[i])
        i += 1
    v0, u0 = mark(before)
    u0_total = sum(u0.values())
    curve: list[tuple[str, float, float]] = []        # (date, value, profit since the start)
    days = sorted({d for d in px.days() if s_iso <= d <= e_iso} | {e["date"] for e in evs if s_iso <= e["date"] <= e_iso})
    for d in days:
        while i < len(evs) and evs[i]["date"] <= d:
            apply(evs[i])
            i += 1
        v, u = mark(d)
        curve.append((d, v, sum(u.values()) + sum(realized.values()) - u0_total))
    v1, u1 = mark(e_iso)

    # Now: the brokers' own numbers win where the records are incomplete (e.g. IBKR's report has expired).
    caveats, est_missing, missing = [], 0.0, []
    if live:
        last = {b: max((e["date"] for e in evs if e["broker"] == b), default="") for b in {e["broker"] for e in evs}}
        held: dict[tuple, dict] = {}
        for x in p["positions"]:
            for leg in x["legs"]:
                held[(leg["broker"], x["symbol"], x["currency"])] = {**leg, "last": x.get("lastPrice") or leg["avgCost"]}
        v1, u1 = 0.0, defaultdict(float)
        for k in set(held) | {k for k, q in qty.items() if q > EPS}:
            b, s, c = k
            fx, h, q = fx_usd.get(c), held.get(k), qty.get(k, 0.0)
            if fx is None:
                continue
            hq = h["quantity"] if h else 0.0
            if h:
                basis = cost[k] if abs(hq - q) < 1e-3 else hq * h["avgCost"]
                v1 += hq * h["last"] * fx
                u1[s] += (hq * h["last"] - basis) * fx
            if abs(hq - q) >= 1e-3:
                missing.append({"broker": b, "symbol": s, "sharesDiff": round(hq - q, 4), "recordsEnd": last.get(b)})
                if hq < q and (m := px.mean(s, last.get(b, s_iso), e_iso)):
                    gain = (q - hq) * (m - cost[k] / q) * fx   # sold at some point since; use the average close
                    realized[s] += gain
                    est_missing += gain
    profit = sum(realized.values()) + sum(u1.values()) - u0_total
    net_in = v1 - v0 - profit
    known = sum(a for _, a in flows)
    if missing and abs(net_in - known) > 1:           # money moved by the unrecorded trades: spread over the gap
        gap = max((m["recordsEnd"] or s_iso for m in missing))
        mid = date.fromisoformat(max(gap, s_iso)) + (end - date.fromisoformat(max(gap, s_iso))) / 2
        flows.append((mid.isoformat(), net_in - known))
    if missing:
        caveats.append("Trade records are incomplete for: " + ", ".join(
            f"{m['broker']} {m['symbol']} ({m['sharesDiff']:+g} shares since {m['recordsEnd'] or 'unknown'})" for m in missing)
            + f". Sales among them are estimated at the average price since then (about ${est_missing:,.0f}, included). "
              "Months after that date are approximate.")
    if any(e["estimated"] and e["date"] >= s_iso for e in evs):
        caveats.append("The newest trades have not settled, so their price is that day's close.")
    if unpriced:
        caveats.append("No price history for " + ", ".join(sorted(unpriced)) + "; counted at cost until sold.")
    caveats.append("Fees, taxes, dividends and exchange-rate gains are not included.")

    span = max((end - start).days + 1, 1)
    base = v0 + sum(a * (end - date.fromisoformat(d)).days / span for d, a in flows)   # average money at work
    r = lambda v: round(v, 2)  # noqa: E731

    # month (or week, for a month report) by month; the last one takes whatever the records missed
    by_week = span <= 31
    steps: dict[str, float] = {}
    for d, _, pr in curve:
        x = date.fromisoformat(d)
        steps[(x - timedelta(days=x.weekday())).isoformat() if by_week else d[:7]] = pr
    if steps:
        steps[list(steps)[-1]] = profit
    parts, prev = [], 0.0
    for name, pr in steps.items():
        parts.append({"weekOf" if by_week else "month": name, "profitUSD": r(pr - prev)})
        prev = pr
    top = max((abs(x["profitUSD"]) for x in parts), default=0) or 1
    for x in parts:
        x["bar"] = ("🟩" if x["profitUSD"] >= 0 else "🟥") * max(1, round(abs(x["profitUSD"]) / top * 8))

    moves = [(b[0], b[2] - a[2]) for a, b in zip([("", 0.0, 0.0)] + curve, curve)]
    hi, lo = max(curve, key=lambda x: x[2], default=None), min(curve, key=lambda x: x[2], default=None)
    symbols = sorted(({"symbol": s, "profitUSD": r(realized.get(s, 0) + u1.get(s, 0) - u0.get(s, 0)),
                       "gainAlreadyThereAtStartUSD": r(u0.get(s, 0)),
                       "realizedUSD": r(realized.get(s, 0)), "unrealizedNowUSD" if live else "unrealizedAtEndUSD": r(u1.get(s, 0)),
                       "heldAtEnd": s in u1} for s in set(realized) | set(u0) | set(u1)), key=lambda x: -x["profitUSD"])
    real = [e for e in evs if e["kind"] == "trade" and s_iso <= e["date"] <= e_iso]
    count, per_day = defaultdict(int), defaultdict(int)
    for e in real:
        count[e["symbol"]] += 1
        per_day[e["date"]] += 1

    def amount(e: dict) -> float:
        return abs(e["qty"] * e["price"]) * fx_usd[e["currency"]]

    def tell(e: dict | None) -> dict | None:
        return e and {"date": e["date"], "symbol": e["symbol"], "shares": abs(e["qty"]), "price": r(e["price"]), "amountUSD": r(amount(e))}

    def sale(x: dict) -> dict:
        return {k: (round(v, 4) if k == "gainPct" and v is not None else r(v) if isinstance(v, float) else v) for k, v in x.items()}

    # one entry per symbol and day, so an order filled in pieces counts once
    merged: dict[tuple, dict] = {}
    for x in sales:
        m = merged.setdefault((x["date"], x["symbol"]), {"date": x["date"], "symbol": x["symbol"], "shares": 0.0, "price": 0.0,
                                                         "avgCost": 0.0, "gainUSD": 0.0, "gainPct": None})
        n = m["shares"] + x["shares"]
        for f in ("price", "avgCost"):
            m[f] = (m[f] * m["shares"] + x[f] * x["shares"]) / n
        m["shares"], m["gainUSD"] = n, m["gainUSD"] + x["gainUSD"]
        m["gainPct"] = m["price"] / m["avgCost"] - 1 if m["avgCost"] else None
    ranked = sorted(merged.values(), key=lambda x: -x["gainUSD"])
    wins = sum(x["gainUSD"] > 0 for x in ranked)

    bench = {}
    for b in BENCH:
        a, z = px.at(b, before) or 0, px.at(b, e_iso)
        if a and z:
            same = v0 * (z / a) + sum(m * z / (px.at(b, d) or z) for d, m in flows)
            bench[b] = {"priceReturnPct": round(z / a - 1, 4), "profitIfSameMoneyWentHereUSD": r(same - v0 - net_in)}

    out = {
        "period": {"from": s_iso, "to": e_iso, "stillRunning": running},
        "currency": "USD", "usdKrwNow": r(1 / fx_usd["KRW"]) if fx_usd.get("KRW") else None,
        "summary": {
            "profitUSD": r(profit), "returnPct": round(profit / base, 4) if base > 0 else None,
            "stocksAtStartUSD": r(v0), "netMoneyAddedUSD": r(net_in), "stocksAtEndUSD": r(v1),
            "realizedUSD": r(sum(realized.values())), "unrealizedAtEndUSD": r(sum(u1.values())),
        },
        "byWeek" if by_week else "byMonth": parts,
        "bestDay": moves and dict(zip(("date", "profitUSD"), max(((d, r(v)) for d, v in moves), key=lambda x: x[1]))),
        "worstDay": moves and dict(zip(("date", "profitUSD"), min(((d, r(v)) for d, v in moves), key=lambda x: x[1]))),
        "highPoint": hi and {"date": hi[0], "profitSoFarUSD": r(hi[2])},
        "lowPoint": lo and {"date": lo[0], "profitSoFarUSD": r(lo[2])},
        "bySymbol": symbols,
        "trading": {
            "trades": len(real), "buys": sum(e["qty"] > 0 for e in real), "sells": sum(e["qty"] < 0 for e in real),
            "daysWithTrades": len(per_day), "symbols": len(count),
            "mostTraded": [{"symbol": s, "trades": n} for s, n in sorted(count.items(), key=lambda x: -x[1])[:3]],
            "busiestDay": per_day and dict(zip(("date", "trades"), max(per_day.items(), key=lambda x: x[1]))),
            "biggestBuy": tell(max((e for e in real if e["qty"] > 0), key=amount, default=None)),
            "biggestSell": tell(max((e for e in real if e["qty"] < 0), key=amount, default=None)),
            "winningSales": wins, "losingSales": len(ranked) - wins,
            "bestSales": [sale(x) for x in ranked[:5] if x["gainUSD"] > 0],
            "worstSales": [sale(x) for x in ranked[::-1][:5] if x["gainUSD"] < 0],
        },
        "ifSameMoneyInIndex": bench,
        "caveats": caveats,
    }
    if live:
        t = p["totals"]
        out["now"] = {
            "netWorthUSD": t["netWorthUSD"], "cashUSD": t["cashUSD"],
            "holdings": [{"symbol": x["symbol"], "shares": x["quantity"], "weight": round(x.get("weight") or 0, 4),
                          "valueUSD": r(x.get("marketValueUSD") or 0), "unrealizedPLPct": round(x.get("unrealizedPLPct") or 0, 4)}
                         for x in p["positions"]],
        }
    return out


# ---- collecting the data --------------------------------------------------
class Reports:
    def __init__(self, engine):
        self.engine = engine
        self._closes: dict[str, tuple[str, str, list]] = {}   # symbol → (fetched on, from, rows)

    async def _series(self, client, sym: str, start: date) -> list[tuple[str, float]]:
        from .history import daily_closes

        today, hit = date.today().isoformat(), self._closes.get(sym)
        if hit and hit[0] == today and hit[1] <= start.isoformat():
            return hit[2]
        rows = await daily_closes(client, sym, start)
        self._closes[sym] = (today, start.isoformat(), rows)
        return rows

    async def data(self, key: str) -> dict | None:
        """None when it can't be computed (demo data, no Toss for prices, no trades)."""
        eng, spec = self.engine, parse(key)
        if not spec or eng.is_demo() or not eng.toss:
            return None
        _, start, end = spec
        trades = eng.store.trades(limit=1_000_000)
        if not trades or start > date.today():
            return None
        held: dict[str, float] = defaultdict(float)
        need = set(BENCH)
        for t in sorted(trades, key=lambda t: t["date"]):
            if t["date"][:10] < start.isoformat():
                held[t["symbol"]] += t["qty"]
            elif t["date"][:10] <= end.isoformat():
                need.add(t["symbol"])
        need |= {s for s, q in held.items() if abs(q) > EPS}
        closes = {}
        for sym in sorted(need):
            try:
                closes[sym] = await self._series(eng.toss.client, sym, start - timedelta(days=10))
            except Exception as e:  # noqa: BLE001 — a delisted symbol shouldn't stop the report
                log.info("no closes for %s: %r", sym, e)
        return build(start, end, date.today(), trades, closes, eng.portfolio(), eng.fx_to_usd())

    async def prompt(self, key: str, text: str) -> str:
        """What Claude gets instead of the short message shown in the chat."""
        spec = parse(key)
        if not spec:
            return text
        data = None
        try:
            data = await self.data(key)
        except Exception:  # noqa: BLE001
            log.exception("report %s failed", key)
        numbers = (f"All the numbers are below, already computed. Use them as they are, don't recompute them, and don't call tools "
                   f"for figures.\n<report_data>\n{json.dumps(data, ensure_ascii=False)}\n</report_data>" if data else
                   "The precomputed numbers aren't available, so get what you need with the money tools and say what you couldn't check.")
        return f"{text}\n\n<report_request period=\"{spec[1]} to {spec[2]}\">\n{BASE}\n{STYLE[spec[0]]}\n{numbers}\n</report_request>"


BASE = """The user pressed a report button in the app. Write the report itself, no preamble. Write in Korean, 요체.
Easy to read is the whole point: someone who knows nothing about investing should enjoy it.
- Short sentences and everyday words. Avoid jargon; if a term is unavoidable, explain it in a few words the first time.
- Main amounts in USD with 만원 in parentheses (usdKrwNow); round sensibly ($1,234 → 약 164만원). Small ones in USD only.
- Each section: a "##" heading with one emoji, then at most a few lines. Tables: 3 columns at most, short cells.
- A light, warm sense of humour. Be honest about losses: call them losses, don't mock and don't promise a recovery.
- "profitUSD" is what the investments made or lost; "netMoneyAddedUSD" is money the user put in, which is not profit. Never mix them up.
- In bySymbol, profitUSD counts only this period. "realizedUSD" is against the price originally paid, so the two can point opposite
  ways: a stock can lose this year by giving back gains from before (gainAlreadyThereAtStartUSD) and still have been sold at a
  profit. When that happens to a stock you mention, say so in plain words.
- Don't explain why prices moved unless you looked it up. Don't invent anything that isn't in the data.
- If the caveats matter, put them in one or two plain sentences at the very end, in the user's words, not the field names.
- Use what you remember about the user (goals, plans) only where it fits naturally."""

STYLE = {
    "year": """Report: 연간 리포트 (쉬운 버전), like a "Wrapped" for their investments. Sections, in this order:
1. Title line with the year, then "한 줄 요약": the whole year in one sentence with the profit or loss.
2. 올해의 숫자: start → money added → profit/loss → end, as a tiny table anyone can follow.
3. 월별 날씨: a table of month, bar, profit, using the given "bar" strings exactly. One sentence on the best and worst month.
4. 올해의 MVP / 올해의 아픈 손가락: top and bottom of bySymbol, one line each.
5. 기억할 순간들: 3 to 4 bullets from best/worst day, high point, biggest buy, busiest day, trade count.
6. 지수랑 비교하면: one or two sentences using ifSameMoneyInIndex, explaining QQQ/VOO in a few words.
7. 내년의 나에게: 2 to 3 short, concrete things worth thinking about, based on this data (not orders to buy or sell).""",
    "month": """Report: 이번 달 리포트. Shorter than a yearly one, readable in 30 seconds:
1. 한 줄 요약 with the month's profit or loss.
2. 주별 흐름: table of week, bar, profit, using the given "bar" strings exactly.
3. 잘한 종목 / 아쉬운 종목: one line each.
4. 이번 달에 한 일: trades and money added in one or two sentences.
5. 다음 달 체크포인트: one or two bullets.""",
    "grades": """Report: 투자 성적표, a playful school report card.
1. A table of 과목, 학점, 선생님 한마디 with these subjects: 수익 (profit and return), 지수 대결 (vs ifSameMoneyInIndex),
   분산 (how concentrated the holdings are), 매매 타이밍 (winning vs losing sales, best and worst sales), 침착함 (number of trades and
   trading days), 꾸준함 (money added). Grades A+ to F, strict but fair, and each comment must cite its number.
2. 종합 학점 with one sentence.
3. 담임 선생님 종합 의견: 2 to 3 sentences, warm and a little funny.
4. 다음 학기 목표: 2 bullets.
Leave a subject out if the data for it is missing. Say once that the grades are for fun.""",
    "trades": """Report: 베스트 & 워스트 거래.
1. 한 줄 요약: winning and losing sales, and the total realized.
2. 🏆 베스트: table of 종목 (날짜), 번 돈, 수익률 from bestSales. One line on the best one.
3. 😵 워스트: the same from worstSales, amounts as losses. One line on the worst one.
4. 패턴: 2 to 3 bullets on what the winners and losers have in common, only if the data really shows it.
5. 다음에 써먹을 교훈: one or two sentences.""",
}
