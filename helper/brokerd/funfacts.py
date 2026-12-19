"""Rotating fun facts about the portfolio ("재미있는 사실").

Every number is computed here from the user's own data. Claude only writes the wording and refers to
numbers through {placeholders}, which are filled with live values each time the facts are served — so the
text can be silly while the figures stay right and current. Without Claude, each fact's own template is used.
Every card exists in Korean and English; the app picks one.
"""
from __future__ import annotations

import asyncio
import json
import logging
import math
import os
import random
import re
import time
from dataclasses import dataclass, field
from datetime import date, datetime, timedelta

import httpx

log = logging.getLogger("brokerd.funfacts")

DAILY = 24 * 3600
EVENT_GAP = 2 * 3600     # a new milestone asks Claude again, at most this often
RETRY = 3600
COUNT = 20

KINDS = {  # emoji, Korean label, English label
    "milestone": ("🏆", "업적 달성", "Achievement"),
    "next": ("🎯", "다음 목표", "Next up"),
    "whatif": ("🔮", "만약에", "What if"),
    "world": ("🌍", "세계 여행", "World tour"),
    "record": ("📜", "기록실", "Record book"),
    "silly": ("🧮", "쓸데없는 계산", "Useless math"),
}

# code: (country, unit, country in English, unit in English)
COUNTRIES = {
    "AUD": ("호주", "호주 달러", "Australia", "Australian dollars"), "BRL": ("브라질", "헤알", "Brazil", "reais"),
    "CAD": ("캐나다", "캐나다 달러", "Canada", "Canadian dollars"), "CHF": ("스위스", "프랑", "Switzerland", "Swiss francs"),
    "CNY": ("중국", "위안", "China", "yuan"), "CZK": ("체코", "코루나", "Czechia", "koruna"),
    "DKK": ("덴마크", "크로네", "Denmark", "Danish kroner"), "EUR": ("유럽", "유로", "the eurozone", "euros"),
    "GBP": ("영국", "파운드", "the UK", "pounds"), "HKD": ("홍콩", "홍콩 달러", "Hong Kong", "Hong Kong dollars"),
    "HUF": ("헝가리", "포린트", "Hungary", "forints"), "IDR": ("인도네시아", "루피아", "Indonesia", "rupiah"),
    "ILS": ("이스라엘", "셰켈", "Israel", "shekels"), "INR": ("인도", "루피", "India", "rupees"),
    "ISK": ("아이슬란드", "크로나", "Iceland", "krónur"), "JPY": ("일본", "엔", "Japan", "yen"),
    "MXN": ("멕시코", "페소", "Mexico", "Mexican pesos"), "MYR": ("말레이시아", "링깃", "Malaysia", "ringgit"),
    "NOK": ("노르웨이", "크로네", "Norway", "Norwegian kroner"),
    "NZD": ("뉴질랜드", "뉴질랜드 달러", "New Zealand", "New Zealand dollars"),
    "PHP": ("필리핀", "페소", "the Philippines", "Philippine pesos"), "PLN": ("폴란드", "즈워티", "Poland", "złoty"),
    "RON": ("루마니아", "레우", "Romania", "lei"), "SEK": ("스웨덴", "크로나", "Sweden", "Swedish kronor"),
    "THB": ("태국", "밧", "Thailand", "baht"), "TRY": ("튀르키예", "리라", "Türkiye", "lira"),
    "ZAR": ("남아공", "랜드", "South Africa", "rand"), "KRW": ("한국", "원", "Korea", "won"),
    "SGD": ("싱가포르", "싱가포르 달러", "Singapore", "Singapore dollars"), "USD": ("미국", "달러", "the US", "dollars"),
}
HOME = ("KRW", "USD", "SGD")
STEP = {"KRW": 5e6, "USD": 5e3, "SGD": 5e3}

# (name, English name, metres); compared with 10,000-won notes (148 mm) laid end to end
PLACES = [("남산서울타워", "N Seoul Tower", 237), ("에펠탑", "the Eiffel Tower", 330), ("롯데월드타워", "Lotte World Tower", 555),
          ("북한산", "Bukhansan", 836), ("한라산", "Hallasan", 1947), ("백두산", "Baekdusan", 2744),
          ("에베레스트", "Mount Everest", 8849)]


@dataclass
class Fact:
    id: str          # stable while the fact stays true; text written for an id that vanished is dropped
    kind: str
    about: str       # what it means, for Claude
    template: str    # used as is when Claude has not written anything
    vars: dict[str, str] = field(default_factory=dict)


# ---- formatting -----------------------------------------------------------
def man(v: float, unit: str = "") -> str:
    """12345678 → '1,234만'; 123456789 → '1억 2,345만'."""
    sign, a = ("-" if v < 0 else ""), abs(v)
    if a >= 1e8:
        eok, m = int(a // 1e8), int(a % 1e8 // 1e4)
        return f"{sign}{eok:,}억{f' {m:,}만' if m else ''}{unit}"
    if a >= 1e4:
        return f"{sign}{int(a // 1e4):,}만{unit}"
    return f"{sign}{int(a):,}{unit}"


def big(v: float) -> str:
    """English: 55237432 → '55.2M'; below a million, all the digits."""
    for size, unit in ((1e9, "B"), (1e6, "M")):
        if abs(v) >= size:
            return f"{v / size:.1f}".removesuffix(".0") + unit
    return f"{v:,.0f}"


def money(v: float, ccy: str, lang: str = "ko") -> str:
    sign, sym = ("-" if v < 0 else ""), {"USD": "$", "SGD": "S$"}.get(ccy)
    if sym:
        return f"{sign}{sym}{abs(v):,.0f}"
    if lang == "en":
        return f"{sign}₩{big(abs(v))}" if ccy == "KRW" else f"{big(v)} {COUNTRIES[ccy][3]}"
    return man(v, "원") if ccy == "KRW" else f"{man(v)} {COUNTRIES[ccy][1]}"


def day(d: str, lang: str = "ko") -> str:
    x = date.fromisoformat(d)
    return f"{x:%b} {x.day}, {x.year}" if lang == "en" else f"{x.year}년 {x.month}월 {x.day}일"


def pct(v: float) -> str:
    return f"{abs(v) * 100:.1f}%"


# ---- milestones -----------------------------------------------------------
def floor_round(v: float, ccy: str) -> float:
    """Largest 'nice' number at or below v: steps of 500만원 / $5K at home, 1·2·3·5 × 10ⁿ abroad."""
    if v <= 0:
        return 0.0
    if ccy in STEP:
        return math.floor(v / STEP[ccy]) * STEP[ccy]
    p = 10.0 ** math.floor(math.log10(v))
    return next(m * p for m in (5, 3, 2, 1) if v >= m * p)


def crossing(series: list[tuple[str, float]], level: float) -> tuple[str, str] | None:
    """('first', date) if the series reached `level` for the first time on that date and never dropped back
    before it, ('back', date) if it returned above it on that date after being below. Last point must be ≥ level."""
    if not series or series[-1][1] < level:
        return None
    since = len(series) - 1
    while since > 0 and series[since - 1][1] >= level:
        since -= 1
    if since == 0:
        return None  # above it for the whole record
    return ("back" if any(v >= level for _, v in series[:since]) else "first"), series[since][0]


# ---- facts ----------------------------------------------------------------
def build(p: dict, stock: list[tuple[str, float]], fx_hist: dict[str, dict[str, float]], fx: dict[str, float],
          closes: dict[str, list[tuple[str, float]]], trades: list[dict], goals: dict, today: date,
          lang: str = "ko") -> list[Fact]:
    """p: portfolio JSON. stock: (date, 주식 평가금액 USD) per day, oldest first. fx: units per USD now.
    Same ids and variable names in both languages; only templates and the values' formatting differ."""
    t, ccy = p["totals"], p["displayCurrency"]
    net, mv, pl, day_pl = t["netWorthUSD"], t["marketValueUSD"], t["unrealizedPLUSD"], t["dayPLUSD"]
    if net <= 0 or mv <= 0:
        return []
    en = lang == "en"
    ccy = ccy if fx.get(ccy) else "USD"
    krw = fx.get("KRW")

    def cash(v: float, c: str) -> str:
        return money(v, c, lang)

    def m(usd: float) -> str:
        return money(usd * fx[ccy], ccy, lang)

    def on(d: str) -> str:
        return day(d, lang)

    def place(c: str) -> str:
        return COUNTRIES[c][2 if en else 0]

    out: list[Fact] = []

    def add(fid: str, kind: str, about: str, ko: str, english: str, **v: str) -> None:
        out.append(Fact(fid, kind, about, english if en else ko, v))

    iso = today.isoformat()

    # 업적: round numbers the stock value crossed lately, in any currency (history covers stocks, not cash)
    days = [(d, v) for d, v in stock if d < iso] + [(iso, mv)]
    fx_days = sorted(fx_hist)
    for c, rate in fx.items():
        if c not in COUNTRIES or not rate:
            continue
        if c == "USD":
            s = days
        else:
            s, i, r = [], 0, None
            for d, v in days[:-1]:
                while i < len(fx_days) and fx_days[i] <= d:
                    r = fx_hist[fx_days[i]].get(c, r)
                    i += 1
                if r:
                    s.append((d, v * r))
            s.append((iso, mv * rate))
        level = floor_round(mv * rate, c)
        hit = crossing(s, level)
        if not hit:
            continue
        how, since = hit
        ago = (today - date.fromisoformat(since)).days
        if ago > 10 or (how == "back" and ago > 4):
            continue
        when = ({0: "today", 1: "yesterday"}.get(ago, f"{ago} days ago") if en
                else {0: "오늘", 1: "어제"}.get(ago, f"{ago}일 전"))
        v = {"level": cash(level, c), "when": when, "country": place(c)}
        fid = f"milestone:{how}:{c}:{level:.0f}"
        if how == "first":
            add(fid, "milestone", f"주식 평가금액이 {COUNTRIES[c][0]} 통화로 level을 생애 처음으로 넘었다 (when에). 축하할 일.",
                "주식 평가금액이 {when} 처음으로 {level}을 넘었어요!",
                "Your stocks passed {level} for the first time ever {when}!", **v)
        else:
            add(fid, "milestone", f"주식 평가금액이 {COUNTRIES[c][0]} 통화로 level 위로 다시 올라왔다 (when에). 처음은 아니고 복귀.",
                "주식 평가금액이 {when} {level} 위로 돌아왔어요. 컴백!",
                "Your stocks climbed back above {level} {when}. The comeback is real!", **v)
    # every "first" (four abroad at most), but only one comeback at home and one abroad: they tend to come together
    random.Random(iso).shuffle(out)
    out.sort(key=lambda f: f":{ccy}:" not in f.id)
    groups: dict[tuple[bool, bool], list[Fact]] = {}
    for f in out:
        groups.setdefault((f.id.split(":")[2] in HOME, ":first:" in f.id), []).append(f)
    out = (groups.get((True, True), []) + groups.get((True, False), [])[:1]
           + groups.get((False, True), [])[:4] + groups.get((False, False), [])[:1])

    # 다음 목표
    for c in HOME:
        if not fx.get(c):
            continue
        nxt = floor_round(net * fx[c], c) + STEP[c]
        need = nxt / fx[c] - net
        add(f"next:{c}:{nxt:.0f}", "next", f"총자산(주식+현금)이 {c} 기준 다음 고지 level까지 gap 남았다 (주식이 up 오르면 도달).",
            "총자산 {level}까지 {gap} 남았어요. 주식이 {up}만 오르면 도착!",
            "{gap} to go until {level} in total. That's stocks up {up}.",
            level=cash(nxt, c), gap=cash(need * fx[c], c), up=pct(need / mv))

    pos = [x for x in p["positions"] if x.get("lastPrice") and x.get("marketValueUSD") and x["quantity"] > 0]
    usd_pos = [x for x in pos if x["currency"] == "USD"]
    top = usd_pos[0] if usd_pos else None
    if top:
        sym, qty, last = top["symbol"], top["quantity"], top["lastPrice"]
        high = max(closes.get(sym) or [("", 0.0)], key=lambda x: x[1])
        for c, g in goals.items():
            amount = float(g.get("amount") or 0)
            if not fx.get(c) or amount <= 0:
                continue
            gap = amount / fx[c] - net
            if gap <= 0:
                add(f"goal:done:{c}:{amount:.0f}", "milestone", "총자산이 사용자가 세운 목표 goal을 이미 달성했다.",
                    "목표 {goal} 달성 상태예요. 다음 목표를 세울 시간!",
                    "Goal reached: {goal}. Time to dream up the next one!", goal=cash(amount, c))
                continue
            target = last + gap / qty
            add(f"goal:{c}:{amount:.0f}:{sym}", "whatif",
                f"다른 건 그대로이고 {sym}만 price(지금보다 up 상승)가 되면 총자산이 사용자의 목표 goal에 도달한다. 지금 달성률 done.",
                "{symbol} 하나가 {price}까지만 가주면 목표 {goal} 완성이에요. 지금 {done} 왔어요.",
                "If {symbol} alone went to {price}, you'd hit your {goal} goal. You're {done} there.",
                symbol=sym, price=f"${target:,.2f}", up=pct(target / last - 1), goal=cash(amount, c),
                done=f"{net / (amount / fx[c]) * 100:.0f}%", now=f"${last:,.2f}")
        if high[1] > last * 1.02:
            add(f"whatif:high:{sym}", "whatif",
                f"{sym}가 최고 종가 high(high_date 기록)로 돌아가면 총자산이 net이 된다 (지금보다 gain 증가).",
                "{symbol}가 최고 종가 {high}로 돌아가면 총자산은 {net}. 지금보다 {gain} 많아요.",
                "If {symbol} went back to its best close of {high}, you'd have {net}. That's {gain} more than now.",
                symbol=sym, high=f"${high[1]:,.2f}", high_date=on(high[0]), net=m(net + qty * (high[1] - last)),
                gain=m(qty * (high[1] - last)))
        add(f"whatif:double:{sym}", "whatif", f"{sym} 가격이 두 배(price)가 되면 총자산이 net이 된다.",
            "{symbol}가 두 배인 {price}가 되면 총자산은 {net}이에요. 상상은 무료!",
            "If {symbol} doubled to {price}, you'd have {net}. Daydreaming is free!",
            symbol=sym, price=f"${last * 2:,.2f}", net=m(net + qty * last))
        add(f"whatif:dollar:{sym}", "silly", f"{sym}를 shares주 들고 있어서 주가가 1달러(one) 움직일 때마다 자산이 move씩 바뀐다.",
            "{symbol}가 {one} 움직일 때마다 자산이 {move}씩 출렁여요. {shares}주의 무게!",
            "Every {one} move in {symbol} swings your money by {move}. The weight of {shares} shares!",
            symbol=sym, one="$1", move=m(qty), shares=f"{qty:,.0f}")
        if top["weight"] >= 0.4:
            add(f"record:weight:{sym}", "record", f"주식의 weight가 {sym} 한 종목이다. 거의 팬클럽 수준이라는 농담 소재.",
                "주식의 {weight}가 {symbol}. 이쯤이면 주주가 아니라 팬클럽 회장이에요.",
                "{weight} of your stocks is {symbol}. That's not a holding, that's a fan club.",
                symbol=sym, weight=f"{top['weight'] * 100:.0f}%")
        hist = closes.get(sym) or []
        low = min(hist, key=lambda x: x[1]) if len(hist) > 500 else None
        if low and last > low[1] * 1.5:
            add(f"record:low:{sym}", "record",
                f"{sym}는 low_date에 종가 low까지 내려간 적이 있다. 지금은 그때의 times배. (사용자가 그때 보유했다는 뜻은 아님)",
                "{symbol}는 {low_date}에 {low}였어요. 지금은 그때의 {times}배!",
                "{symbol} closed at {low} on {low_date}. It's {times}x that now!",
                symbol=sym, low=f"${low[1]:,.2f}", low_date=on(low[0]), times=f"{last / low[1]:.1f}")
    if pl < 0:
        add("whatif:breakeven", "whatif", "지금 총 손익은 손실 loss. 주식 전체가 up 오르면 본전이 된다. 놀리지 말고 유쾌하게 응원.",
            "주식이 {up} 오르면 본전이에요. 생각보다 가깝죠?",
            "Stocks up {up} and you're back to even. Closer than it feels, right?", up=pct(-pl / mv), loss=m(-pl))
    else:
        add("record:profit", "record", "지금 총 손익이 이익 profit(rate)이다.",
            "지금 총수익 {profit}. 과거의 나에게 박수!", "You're up {profit} overall. Nice work, past you!",
            profit=m(pl), rate=pct(t["unrealizedPLPct"] or 0))
    worst = min(usd_pos, key=lambda x: x.get("unrealizedPLPct") or 0, default=None)
    if worst and (worst.get("unrealizedPLPct") or 0) < -0.15:
        add(f"whatif:recover:{worst['symbol']}", "whatif",
            f"{worst['symbol']}가 평균 매수가 avg로 돌아가면(지금보다 up 상승) 자산이 gain 늘어난다.",
            "{symbol}가 평단 {avg}로 돌아오면 {gain}이 돌아와요. 기다릴게...",
            "If {symbol} made it back to your average of {avg}, {gain} would come home with it.",
            symbol=worst["symbol"], avg=f"${worst['avgCost']:,.2f}", up=pct(worst["avgCost"] / worst["lastPrice"] - 1),
            gain=m(worst["costBasis"] - worst["marketValue"]))

    # 세계 여행
    rich = [(c, net * r) for c, r in fx.items() if c in COUNTRIES and net * r >= 1e6]
    poor = [c for c in fx if c in COUNTRIES and net * fx[c] < 1e6]
    if rich and poor:
        add("world:millionaire", "world",
            "총자산을 각국 통화로 바꾸면 total개 통화 중 count개에서 '백만 단위' 자산가(밀리어네어)다. examples는 그 나라들 일부.",
            "총자산을 현지 통화로 바꾸면 {examples} 등 {count}개 통화에서 이미 밀리어네어예요!",
            "You're already a millionaire in {count} of {total} currencies, including {examples}!",
            count=str(len(rich)), total=str(len(rich) + len(poor)),
            examples=", ".join(place(c) for c, _ in sorted(rich, key=lambda x: -x[1])[:3]))
        nc = max(poor, key=lambda c: net * fx[c])
        add(f"world:next:{nc}", "world", f"다음으로 백만을 넘길 통화는 {COUNTRIES[nc][0]} {COUNTRIES[nc][1]}. 지금 now이고 총자산이 up 늘면 된다.",
            "다음 밀리어네어 후보지는 {country}. 지금 {now}, {up}만 더 늘면 돼요.",
            "Next stop on the millionaire tour: {country}. You're at {now}, just {up} short.",
            country=place(nc), now=cash(net * fx[nc], nc), up=pct(1e6 / (net * fx[nc]) - 1))
    far = [c for c, _ in rich if c not in HOME]
    for c in random.Random(iso).sample(far, k=min(3, len(far))):
        add(f"world:as:{c}", "world", f"총자산을 {COUNTRIES[c][0]} 통화로 바꾸면 amount다.",
            "{country}에 가면 총자산이 {amount}로 변신해요.", "In {country}, your money turns into {amount}.",
            country=place(c), amount=cash(net * fx[c], c))
    if krw:
        chicken = cash(2e4, "KRW")
        add("world:fx10", "silly", "원/달러 환율이 ten 오르기만 해도 원화 총자산이 move 늘어난다 (내리면 줄어든다). 지금 환율 rate.",
            "환율이 {ten}만 올라도 원화 자산이 {move} 늘어요. 가만히 있었을 뿐인데!",
            "If the dollar gains just {ten}, your won total grows by {move}. And you did nothing!",
            ten=cash(10, "KRW"), move=cash(net * 10, "KRW"), rate=f"₩{krw:,.0f}" if en else f"{krw:,.0f}원")
        won = net * krw
        metres = won / 1e4 * 0.148
        near = [x for x in PLACES if metres >= x[2]]
        if near:
            name = near[-1]
            add(f"silly:notes:{name[0]}", "silly", f"총자산을 만원권으로 바꿔 한 줄로 이으면 length. {name[0]}(place) 높이의 times배.",
                "총자산을 만원권으로 쭉 이으면 {length}. {place} 높이의 {times}배예요.",
                "Your money in {note} notes, laid end to end, runs {length}. That's {times}x the height of {place}.",
                length=f"{metres / 1000:.1f}km" if metres >= 1000 else f"{metres:.0f}m", place=name[1 if en else 0],
                times=f"{metres / name[2]:.1f}", note=cash(1e4, "KRW"))
        add("silly:chicken", "silly", "총자산으로 치킨(한 마리 price로 가정)을 count마리 살 수 있고, 하루 한 마리씩 먹으면 years년 걸린다.",
            "치킨 한 마리 {price}이면 {count}마리. 매일 한 마리씩으로 {years}년 치예요.",
            "At {price} a bird, you own {count} fried chickens. One a day lasts {years} years.",
            price=chicken, count=f"{won / 2e4:,.0f}", years=f"{won / 2e4 / 365:.1f}")
        add("silly:coins", "silly", "총자산을 전부 백원 동전(coin, 개당 grams)으로 바꾸면 무게가 tons톤.",
            "총자산을 백원짜리로 바꾸면 {tons}톤. 저금통이 많이 필요해요.",
            "All of it in {coin} coins would weigh {tons} tonnes. You'd need a bigger piggy bank.",
            coin="₩100" if en else "100원", grams="5.42g", tons=f"{won / 100 * 5.42 / 1e6:.1f}")
        if abs(day_pl * krw) >= 1e5:
            up = day_pl > 0
            add(f"silly:today:{'up' if up else 'down'}", "silly",
                f"최근 거래일 손익이 {'이익' if up else '손실'} amount. 치킨(한 마리 price 가정)으로 count마리어치{'를 벌었다' if up else '가 날아갔다'}.",
                "최근 거래일에 {amount} 벌었어요. 치킨 {count}마리어치!" if up
                else "최근 거래일에 치킨 {count}마리({amount})가 날아갔어요. 닭이 원래 좀 날죠.",
                "You made {amount} on the last trading day. That's {count} fried chickens!" if up
                else "{count} fried chickens ({amount}) flew away on the last trading day.",
                amount=m(abs(day_pl)), count=f"{abs(day_pl) * krw / 2e4:,.0f}", price=chicken)
    doublings = math.ceil(math.log2(1e6 / net)) if net < 1e6 else 0
    if doublings > 0:
        add("silly:double", "silly", "총자산이 지금부터 count번 두 배가 되면 result가 되어 백만 달러(million)를 넘는다. 순수 산수이며 예측이 아님.",
            "딱 {count}번만 두 배가 되면 {million}를 넘어요. 말은 쉽죠?",
            "Double your money {count} times and you're past {million}. Easy to say, right?",
            count=str(doublings), result=money(net * 2 ** doublings, "USD"), million="$1,000,000")
        add("silly:compound", "silly", "추가 입금 없이 매년 rate씩 불어난다고 가정하면 백만 달러(million)까지 years년. 가정일 뿐 예측이 아님.",
            "매년 {rate}씩 굴러간다고 치면 {million}까지 {years}년. 복리는 오래 버티는 사람 편이에요.",
            "Pretend it grew {rate} every year: {million} in {years} years. Compounding likes patient people.",
            rate="10%", million="$1,000,000", years=f"{math.log(1e6 / net) / math.log(1.1):.0f}")
    n = round(net)
    if n > 3 and all(n % k for k in range(2, math.isqrt(n) + 1)):
        add(f"silly:prime:{n}", "silly", "달러 총자산 amount가 마침 소수(prime number)다.",
            "지금 총자산 {amount}은 소수예요. 아무도 안 물어봤지만요.",
            "Your total of {amount} is a prime number. Nobody asked, but still.", amount=money(n, "USD"))

    # 기록실
    if len(stock) > 60:
        peak = max(days, key=lambda x: x[1])
        if peak[0] == iso or mv >= peak[1]:
            add("record:peak", "milestone", "주식 평가금액이 기록상 사상 최고치 peak다!", "주식 평가금액 사상 최고, {peak}!",
                "Your stocks are at an all-time high: {peak}!", peak=m(mv))
        else:
            add("record:frompeak", "record", "주식 평가금액의 역대 최고는 peak_date의 peak. 지금 up 오르면 신기록.",
                "역대 최고 기록은 {peak_date}의 {peak}. {up}만 오르면 신기록이에요!",
                "Your record is {peak}, set on {peak_date}. Up {up} and there's a new one!",
                peak=m(peak[1]), peak_date=on(peak[0]), up=pct(peak[1] / mv - 1))
        ya = (today - timedelta(days=365)).isoformat()
        past = [x for x in days if x[0] <= ya]
        if past and past[-1][1] > 0 and mv > past[-1][1] * 1.2:
            add("record:yearago", "record",
                "일 년 전 주식 평가금액은 then, 지금은 now로 times배. 새로 넣은 돈도 포함된 숫자라 수익률이 아님: "
                "일 년 전이라는 것과 입금 포함이라는 것을 문구에 꼭 밝힐 것.",
                "일 년 전 주식은 {then}, 지금은 {now}. 입금 포함 {times}배로 자랐어요.",
                "A year ago your stocks were {then}, now {now}. That's {times}x, deposits included.",
                then=m(past[-1][1]), now=m(mv), times=f"{mv / past[-1][1]:.1f}")
    real = [x for x in trades if x["price"] is not None]
    if len(real) >= 20:
        first = min(real, key=lambda x: x["date"])
        n_days = (today - date.fromisoformat(first["date"][:10])).days + 1
        add("record:days", "record", "기록에 남은 첫 거래는 first_date의 symbol 거래. 그날부터 days일째 투자 중.",
            "첫 거래는 {first_date}의 {symbol}. 투자 {days}일째예요!",
            "It all started with {symbol} on {first_date}. This is day {days}!",
            first_date=on(first["date"][:10]), symbol=first["symbol"], days=f"{n_days:,}")
        by: dict[str, int] = {}
        for x in real:
            by[x["symbol"]] = by.get(x["symbol"], 0) + 1
        fav = max(by, key=by.get)
        held = any(x["symbol"] == fav for x in pos)
        add(f"record:fav:{fav}", "record",
            f"지금까지 거래 total건, symbols개 종목. 가장 많이 거래한 종목은 {fav}로 count건 ({'지금도 보유 중' if held else '지금은 보유하지 않음'}).",
            "지금까지 {total}번 거래했고, 최애는 {count}번 거래한 {symbol}예요.",
            "{total} trades so far, and your favorite is {symbol} with {count} of them.",
            total=f"{len(real):,}", symbols=str(len(by)), symbol=fav, count=str(by[fav]))
        for back in (1, 2):
            try:
                then = today.replace(year=today.year - back).isoformat()
            except ValueError:  # Feb 29
                continue
            same = [x for x in real if x["date"][:10] == then]
            if same:
                top_trade = max(same, key=lambda x: abs(x["qty"] * x["price"]))
                bought = top_trade["qty"] > 0
                years = "a year" if en and back == 1 else f"{back} years" if en else f"{back}년"
                add(f"record:onthisday:{then}", "record",
                    f"years 전 오늘 {top_trade['symbol']}를 price에 {'샀' if bought else '팔았'}다.",
                    "{years} 전 오늘, {symbol}를 {price}에 " + ("샀어요." if bought else "팔았어요."),
                    "{years} ago today you " + ("bought" if bought else "sold") + " {symbol} at {price}.",
                    years=years, symbol=top_trade["symbol"],
                    price=f"${top_trade['price']:,.2f}" if top_trade["currency"] == "USD" else cash(top_trade["price"], "KRW"))
                break
    return out


# ---- wording --------------------------------------------------------------
PH = re.compile(r"\{([^{}]+)\}")
NUMBER = re.compile(r"[0-9０-９%$₩]|[십백천만억]\s?(?:원|달러|배|퍼센트)|(?:세|네|다섯|여섯|일곱|여덟|아홉|열)\s?배")
NUMBER_EN = re.compile(r"[0-9%$₩]|\b(?:(?:million|billion|thousand|hundred)s?|percent|triple[ds]?|quadruple[ds]?|dozens?)\b", re.I)
# everyday words that only look like a number
PLAIN = re.compile(r"만원권|만원짜리|백원짜리|백원 동전|두 배|백만장자")


JOSA = {j: pair for pair in (("이에요", "예요"), ("이면", "면"), ("이라면", "라면"), ("이고", "고"), ("이나", "나"), ("이", "가"),
                             ("을", "를"), ("은", "는"), ("과", "와"), ("으로", "로")) for j in pair}
PH_JOSA = re.compile(r"\{([^{}]+)\}(?:(" + "|".join(sorted(JOSA, key=len, reverse=True)) + r")(?=[\s,.!?~…]|$))?")


def final(value: str) -> int:
    """How the value ends when read aloud: 0 vowel, 1 consonant, 2 ㄹ."""
    c = value[-1:]
    if "$" in value or c == "%":  # …달러, …퍼센트
        return 0
    if "가" <= c <= "힣":
        b = (ord(c) - 0xAC00) % 28
        return 2 if b == 8 else int(b > 0)
    if c in "178LR":  # 일 칠 팔 엘 알
        return 2
    return int(c in "036MN")  # 영 삼 육 엠 엔


def render(text: str, fact: Fact) -> str:
    """Fill in the values and make the particle right after each one fit it (41,027은 → 는 etc.)."""
    def one(x: re.Match) -> str:
        v, j = fact.vars[x.group(1)], x.group(2)
        if not j:
            return v
        f = final(v)
        return v + JOSA[j][0 if f == 1 or (f == 2 and j not in ("으로", "로")) else 1]
    return PH_JOSA.sub(one, text)


def fill(text: str, fact: Fact) -> str:
    """English: just the values, with a capital if one starts the sentence."""
    out = PH.sub(lambda x: fact.vars[x.group(1)], text)
    return out[:1].upper() + out[1:]


def valid(text: str, fact: Fact, lang: str = "ko") -> bool:
    """Only placeholders may carry numbers, and all of them must exist."""
    names = PH.findall(text)
    bare = PLAIN.sub("", PH.sub("□", text))
    number, longest = (NUMBER_EN, 160) if lang == "en" else (NUMBER, 110)
    return (bool(names) and all(x in fact.vars for x in names) and not number.search(bare)
            and "{" not in bare and "}" not in bare and "\n" not in text and 8 <= len(render(text, fact)) <= longest)


PROMPT = """You write the rotating "fun facts" card in the user's personal portfolio app. Think Spotify Wrapped meets a witty
friend meets a game's achievement pop-ups. Surprise and delight; each card should make them smile.

Below are {n} facts computed from the user's real portfolio. Choose the {count} most fun and write ONE card for each chosen fact,
in Korean ("ko") and in English ("en"). Include every fact whose kind is "milestone".

Rules
- The card is a small one-line strip, so keep it tight: after filling in, Korean at most about 60 characters, English at most
  about 100. One sentence, or two very short ones.
- Korean: casual 요체 with personality (a sprinkle of English or 반말 exclamation is fine). English: natural, witty, conversational;
  write it fresh for an English reader with its own joke, not as a translation.
- NEVER type a number, amount, percentage, date or price yourself, in digits or in number words, in either language. Put the variable in
  braces exactly as named, e.g. {{level}}. Values shown are today's and get refreshed live, so do not describe their digits.
  Use only the variables of that fact. Every card needs at least one.
- "vars" shows each value as [Korean, English]. Values already contain their unit or symbol unless "about" shows otherwise; don't
  repeat the unit. Make the Korean particles and English grammar around them fit.
- Say only what "about" says. Don't invent facts, events, comparisons with real-world figures, or reasons for price moves.
- Vary the form wildly: achievement unlocked, "그거 아세요?", sports commentary, a tiny dialogue, a movie trailer voice, a travel ad,
  a nature documentary, a fortune cookie, a mock news headline, a text from future you. Don't reuse an opening.
- No investment advice: never suggest buying, selling or holding, and never predict prices. What-ifs stay clearly "만약에".
- If something is a loss, be warm, not mocking, call it a loss, and don't say or hint that it is temporary or will recover.
- Don't claim what the money can buy or cover unless "about" says so.
- emoji: one emoji that fits the card. Don't put emoji in the text.

Facts (JSON):
{facts}
"""

SCHEMA = {
    "type": "object", "required": ["cards"], "additionalProperties": False,
    "properties": {"cards": {"type": "array", "items": {
        "type": "object", "required": ["id", "emoji", "ko", "en"], "additionalProperties": False,
        "properties": {"id": {"type": "string"}, "emoji": {"type": "string"},
                       "ko": {"type": "string"}, "en": {"type": "string"}},
    }}},
}


async def ask_claude(facts: list[Fact], english: dict[str, Fact]) -> list[dict]:
    from .chat import CHAT_DIR, _claude_path

    claude = _claude_path()
    if not claude:
        raise RuntimeError("claude CLI not found")
    CHAT_DIR.mkdir(parents=True, exist_ok=True)
    facts = facts[:]
    random.shuffle(facts)
    prompt = PROMPT.format(n=len(facts), count=min(COUNT, len(facts)), facts=json.dumps(
        [{"id": f.id, "kind": f.kind, "about": f.about, "vars": {k: [v, english[f.id].vars[k]] for k, v in f.vars.items()}}
         for f in facts], ensure_ascii=False, indent=1))
    env = {k: v for k, v in os.environ.items() if k not in ("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN")}
    env["PATH"] = env.get("PATH", "") + ":/opt/homebrew/bin:/usr/local/bin"
    proc = await asyncio.create_subprocess_exec(
        claude, "-p", "--output-format", "json", "--json-schema", json.dumps(SCHEMA), "--restricted", "--tools", "",
        "--strict-mcp-config", "--no-session-persistence", "--permission-mode", "dontAsk", "--model", "sonnet",
        cwd=CHAT_DIR, env=env, stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE)
    try:
        so, se = await asyncio.wait_for(proc.communicate(prompt.encode()), timeout=240)
    finally:
        if proc.returncode is None:
            proc.kill()
    try:
        r = json.loads(so)
    except ValueError:
        raise RuntimeError(f"claude exit {proc.returncode}: {(se or so).decode(errors='replace')[-300:]}") from None
    if r.get("is_error") or not isinstance(r.get("structured_output"), dict):
        raise RuntimeError(f"claude: {str(r.get('result') or r.get('subtype'))[:300]}")
    return r["structured_output"].get("cards") or []


class FunFacts:
    def __init__(self, engine):
        self.engine, self.store = engine, engine.store
        self.fx: dict[str, float] = {}
        self.fx_hist: dict[str, dict[str, float]] = {}
        self._fx_at = 0.0
        self._fx_try = 0.0
        self._retry_at = 0.0
        self._base: tuple[float, list] | None = None   # daily value series, refreshed every 10 minutes
        self._facts: tuple[float, str, list[Fact], dict[str, Fact]] | None = None  # (when, display currency, ko, en by id)
        self._task: asyncio.Task | None = None
        self.busy = False
        try:
            self.goals: dict = json.loads(self.store.meta_get("goals") or "{}")
            self.cards: dict = json.loads(self.store.meta_get("funfacts") or "{}")
        except ValueError:
            self.goals, self.cards = {}, {}

    def set_goals(self, goals: dict) -> None:
        clean = {c: {"amount": float(g["amount"])} for c, g in goals.items()
                 if c in HOME and isinstance(g, dict) and isinstance(g.get("amount"), (int, float))}
        if clean != self.goals:
            self.goals = clean
            self.store.meta_set("goals", json.dumps(clean))
            self._facts = None

    def facts(self) -> tuple[list[Fact], dict[str, Fact]]:
        """The facts in Korean, and the same ones in English by id."""
        now = time.time()
        shown = self.engine.settings["displayCurrency"]
        if (c := self._facts) and now - c[0] < 20 and c[1] == shown:
            return c[2], c[3]
        eng, demo = self.engine, self.engine.is_demo()
        snaps = eng.broker_snapshots()
        if not snaps or not all(s.legs or s.cash for s in snaps):
            return [], {}  # a broker has no numbers yet: a partial total would celebrate or mourn the wrong things
        p = eng.portfolio()
        if demo:
            stock, trades, closes = [], [], {}
        else:
            if not self._base or now - self._base[0] > 600:
                by_day = {x["t"][:10]: x["valueUSD"] for x in eng.history("ALL")["points"] if x.get("valueUSD")}
                self._base = (now, sorted(by_day.items()))
            stock = self._base[1]
            trades = self.store.trades(limit=100000)
            closes = {x["symbol"]: self.store.closes(x["symbol"]) for x in p["positions"][:3]}
        fx = {**self.fx, "USD": 1.0, **{c: 1 / v for c, v in eng.fx_to_usd().items() if v}}
        args = (p, stock, self.fx_hist, fx, closes, trades, {} if demo else self.goals, datetime.now().date())
        ko, en = build(*args), {f.id: f for f in build(*args, lang="en")}
        self._facts = (now, shown, ko, en)
        return ko, en

    def view(self) -> dict:
        """Cards ready to show: Claude's wording with live numbers, then templates for anything it has not covered."""
        ko, en = self.facts()
        facts = {f.id: f for f in ko}
        items, seen = [], set()
        for c in [] if self.engine.is_demo() else self.cards.get("cards", []):
            f = facts.get(c["id"])
            if f and f.id not in seen and valid(c["text"], f):
                seen.add(f.id)
                items.append(self._item(f, en[f.id], c["text"], c.get("en") or "", c["emoji"], True))
        for f in ko:
            if f.id not in seen and (f.kind == "milestone" or len(items) < 8):
                items.append(self._item(f, en[f.id], f.template, "", KINDS[f.kind][0], False))
        items.sort(key=lambda x: x["kind"] != "milestone")
        return {"items": items, "busy": self.busy, "writtenAt": self.cards.get("at")}

    @staticmethod
    def _item(f: Fact, e: Fact, text: str, english: str, emoji: str, ai: bool) -> dict:
        _, label, label_en = KINDS[f.kind]
        return {"id": f.id, "kind": f.kind, "label": label, "labelEn": label_en, "emoji": emoji, "text": render(text, f),
                "textEn": fill(english if valid(english, e, "en") else e.template, e), "ai": ai}

    async def _refresh_fx(self) -> None:
        now = time.time()
        if now - self._fx_at < 12 * 3600 or now - self._fx_try < 600:
            return
        self._fx_try = now
        first = self.store.daily_since("2000-01-01")
        start = first[0][0] if first else (datetime.now().date() - timedelta(days=30)).isoformat()
        async with httpx.AsyncClient(timeout=30) as http:
            r = await http.get(f"https://api.frankfurter.dev/v1/{start}..", params={"base": "USD"})
            r.raise_for_status()
            self.fx_hist = r.json()["rates"]
        self.fx = self.fx_hist[max(self.fx_hist)]
        self._fx_at, self._facts = now, None

    def start_write(self) -> None:
        """Ask Claude for a fresh set of cards in the background; `busy` stays true until it is done."""
        if not self.busy and not self.engine.is_demo():
            self.busy = True
            self._task = asyncio.create_task(self._write())

    async def _write(self) -> None:
        try:
            facts, english = await asyncio.to_thread(self.facts)
            if not facts:
                raise RuntimeError("no facts yet")
            by_id = {f.id: f for f in facts}
            cards, bad = [], 0
            for c in await ask_claude(facts, english):
                f = by_id.get(c["id"])
                if f and valid(c["ko"], f) and valid(c["en"], english[f.id], "en"):
                    cards.append({"id": f.id, "emoji": c["emoji"].strip()[:8] or KINDS[f.kind][0],
                                  "text": c["ko"].strip(), "en": c["en"].strip()})
                else:
                    bad += 1
            log.info("fun facts: %d cards written, %d rejected", len(cards), bad)
            if len(cards) < 5:
                raise RuntimeError(f"only {len(cards)} usable cards")
            self.cards = {"at": int(time.time()), "cards": cards, "events": (self.cards.get("events", []) + sorted(self._events(facts)))[-60:]}
            self.store.meta_set("funfacts", json.dumps(self.cards, ensure_ascii=False))
        except Exception as e:  # noqa: BLE001
            self._retry_at = time.time() + RETRY
            log.warning("fun facts failed: %s", e)
        finally:
            self.busy = False

    def _events(self, facts: list[Fact]) -> set[str]:
        """Milestones worth fresh wording right away, not yet celebrated."""
        return {f.id for f in facts if f.kind == "milestone" and ":back:" not in f.id} - set(self.cards.get("events", []))

    async def run(self) -> None:
        await asyncio.sleep(45)  # let the brokers connect first
        while True:
            try:
                await self._refresh_fx()
            except Exception as e:  # noqa: BLE001
                log.info("currency history failed: %s", e)
            try:
                facts = [] if self.engine.is_demo() else (await asyncio.to_thread(self.facts))[0]
                if facts:
                    age = time.time() - self.cards.get("at", 0)
                    korean_only = any("en" not in c for c in self.cards.get("cards", []))  # written before 1.3.10
                    if time.time() > self._retry_at and (age > DAILY or korean_only or (age > EVENT_GAP and self._events(facts))):
                        self.start_write()
            except Exception as e:  # noqa: BLE001
                log.warning("fun facts loop: %s", e)
            await asyncio.sleep(60)
