package com.dobinkim.money

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val num = TextStyle(fontFeatureSettings = "tnum")
private val RANGES = listOf("1D", "1W", "1M", "3M", "YTD", "1Y", "ALL")

@Composable
fun Root(vm: AppViewModel) {
    if (vm.session == null && !vm.demo) SignInScreen(vm) else MainScreen(vm)
}

// ---------------------------------------------------------------------------------------------
// Sign-in

@Composable
private fun SignInScreen(vm: AppViewModel) {
    val ctx = LocalContext.current
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding().navigationBarsPadding()) {
        Column(
            Modifier.align(Alignment.Center).padding(32.dp).widthIn(max = 420.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Image(painterResource(R.drawable.ic_launcher_fg), null,
                Modifier.size(96.dp).clip(RoundedCornerShape(24.dp)))
            Spacer(Modifier.height(24.dp))
            Text("money", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Text(
                "Mac mini가 모으는 토스·IBKR 포트폴리오를\n폰에서 볼 수 있어요.",
                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            Spacer(Modifier.height(32.dp))
            Button(
                onClick = { vm.signIn(ctx) }, enabled = !vm.signingIn,
                modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp),
            ) {
                if (vm.signingIn) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                    Spacer(Modifier.width(10.dp))
                    Text("브라우저에서 로그인 중…")
                } else Text("Google로 로그인", fontWeight = FontWeight.SemiBold)
            }
            if (vm.signingIn) {
                androidx.compose.material3.TextButton(onClick = { vm.cancelSignIn() }) { Text("취소") }
            } else Spacer(Modifier.height(12.dp))
            Text(
                "Mac에서 쓰는 것과 같은 Google 계정으로 로그인하세요.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            vm.error?.let {
                Spacer(Modifier.height(16.dp))
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Shell

private enum class Tab(val label: String) { Home("포트폴리오"), Watch("관심 종목"), Settings("설정") }

private data class ChartTarget(val symbol: String, val title: String, val currency: String, val price: Double?,
                               val changePct: Double?, val position: Position?)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreen(vm: AppViewModel) {
    var tab by rememberSaveable { mutableStateOf(Tab.Home) }
    var target by remember { mutableStateOf<ChartTarget?>(null) }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t, onClick = { tab = t }, label = { Text(t.label) },
                        icon = {
                            Icon(when (t) {
                                Tab.Home -> Icons.Outlined.AccountBalanceWallet
                                Tab.Watch -> Icons.Outlined.StarOutline
                                Tab.Settings -> Icons.Outlined.Settings
                            }, null)
                        },
                    )
                }
            }
        },
    ) { pad ->
        val scope = rememberCoroutineScope()
        // Only a pull shows the spinner; the 30 s background refresh must not move the page.
        var pulled by remember { mutableStateOf(false) }
        PullToRefreshBox(
            isRefreshing = pulled,
            onRefresh = { scope.launch { pulled = true; try { vm.refresh(force = true) } finally { pulled = false } } },
            modifier = Modifier.fillMaxSize().padding(pad),
        ) {
            when (tab) {
                Tab.Home -> HomeScreen(vm) { target = it }
                Tab.Watch -> WatchScreen(vm) { target = it }
                Tab.Settings -> SettingsScreen(vm)
            }
        }
    }
    target?.let { t ->
        ModalBottomSheet(
            onDismissRequest = { target = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ) { ChartSheet(vm, t) }
    }
}

@Composable
private fun Card(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(
        modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainer,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) { content() }
}

@Composable
private fun SectionTitle(text: String, trailing: String? = null, top: androidx.compose.ui.unit.Dp = 20.dp) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = top, bottom = 8.dp), verticalAlignment = Alignment.Bottom) {
        Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        trailing?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
private fun Placeholder(vm: AppViewModel) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        if (vm.error != null) Text(vm.error!!, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        else CircularProgressIndicator()
    }
}

// ---------------------------------------------------------------------------------------------
// 포트폴리오

@Composable
private fun HomeScreen(vm: AppViewModel, open: (ChartTarget) -> Unit) {
    val p = vm.portfolio ?: return Placeholder(vm)
    val m = vm.money!!
    val c = vm.colors
    val t = p.totals
    val sub = MaterialTheme.colorScheme.onSurfaceVariant
    LazyColumn(contentPadding = PaddingValues(16.dp), modifier = Modifier.fillMaxSize()) {
        item {
            Column(Modifier.padding(horizontal = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("총자산", color = sub, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    CurrencyChips(vm, p)
                }
                Text(m.full(t.netWorthUSD), style = MaterialTheme.typography.displaySmall.merge(num),
                    fontWeight = FontWeight.SemiBold, maxLines = 1)
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("오늘 ", color = sub, style = MaterialTheme.typography.bodyMedium)
                    Text("${m.full(t.dayPLUSD, signed = true)} (${Fmt.pct(t.dayPLPct)})",
                        color = c.of(t.dayPLUSD, sub), style = MaterialTheme.typography.bodyMedium.merge(num),
                        fontWeight = FontWeight.Medium)
                }
                vm.error?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item { Spacer(Modifier.height(8.dp)); HistoryCard(vm, m) }
        item {
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Kpi("총 손익", m.full(t.unrealizedPLUSD, signed = true), Fmt.pct(t.unrealizedPLPct), c.of(t.unrealizedPLUSD, sub), Modifier.weight(1f))
                Kpi("현금", m.full(t.cashUSD), "${(t.cashUSD / maxOf(1.0, t.netWorthUSD) * 100).toInt()}% 비중", MaterialTheme.colorScheme.onSurface, Modifier.weight(1f))
            }
        }
        if (p.brokers.isNotEmpty()) {
            item { SectionTitle("증권사") }
            item {
                Card {
                    Column {
                        p.brokers.forEachIndexed { i, b ->
                            if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            BrokerRow(b, m, c)
                        }
                    }
                }
            }
        }
        item { SectionTitle("보유 종목", "${p.positions.size}개") }
        item {
            Card {
                Column {
                    p.positions.forEachIndexed { i, pos ->
                        if (i > 0) HorizontalDivider(Modifier.padding(start = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
                        PositionRow(pos, m, c) {
                            open(ChartTarget(pos.symbol, pos.name.ifEmpty { pos.symbol }, pos.currency, pos.lastPrice, pos.dayChangePct, pos))
                        }
                    }
                }
            }
        }
        item {
            Text(
                "Mac mini 기준 ${Fmt.relative(vm.updated)} 업데이트" + if (vm.demo) " · 예시 데이터" else "",
                style = MaterialTheme.typography.bodySmall, color = sub,
                modifier = Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 8.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
    }
}

@Composable
private fun CurrencyChips(vm: AppViewModel, p: Portfolio) {
    val cur = vm.currencyOverride.ifEmpty { p.displayCurrency }
    Row(Modifier.clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(2.dp)) {
        listOf("KRW", "USD", "SGD").forEach { code ->
            val on = cur == code
            Text(
                Fmt.symbol(code).trim(), fontSize = 13.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                color = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.clip(RoundedCornerShape(8.dp))
                    .background(if (on) MaterialTheme.colorScheme.surfaceContainer else Color.Transparent)
                    .clickable { vm.setCurrency(if (code == p.displayCurrency) "" else code) }
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun Kpi(title: String, value: String, sub: String, color: Color, modifier: Modifier) {
    Card(modifier) {
        Column(Modifier.padding(14.dp)) {
            Text(title, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(4.dp))
            Text(value, color = color, style = MaterialTheme.typography.titleMedium.merge(num), fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, color = if (color == MaterialTheme.colorScheme.onSurface) MaterialTheme.colorScheme.onSurfaceVariant else color,
                style = MaterialTheme.typography.bodySmall.merge(num))
        }
    }
}

@Composable
private fun BrokerRow(b: Broker, m: Money, c: PLColors) {
    val sub = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(BrokerStyle.color(b.id)))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(b.name.ifEmpty { BrokerStyle.short(b.id) }, fontWeight = FontWeight.Medium)
            Text(
                (if (b.isLive) "연결됨" else if (b.cached) "마지막 데이터 · ${Fmt.relative(b.asOf)}" else b.message ?: b.status) +
                    " · ${b.positions}종목",
                style = MaterialTheme.typography.bodySmall, color = sub, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(m.full(b.marketValueUSD + b.cashUSD), style = num, fontWeight = FontWeight.Medium)
            Text(m.full(b.dayPLUSD, signed = true), style = MaterialTheme.typography.bodySmall.merge(num), color = c.of(b.dayPLUSD, sub))
        }
    }
}

@Composable
private fun PositionRow(p: Position, m: Money, c: PLColors, onClick: () -> Unit) {
    val sub = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(p.name.ifEmpty { p.symbol }, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "${p.symbol} · ${Fmt.qty(p.quantity)}주 · " + p.legs.joinToString("/") { BrokerStyle.short(it.broker) },
                style = MaterialTheme.typography.bodySmall, color = sub, maxLines = 1,
            )
        }
        Spacer(Modifier.width(8.dp))
        Column(horizontalAlignment = Alignment.End) {
            Text(p.marketValueUSD?.let { m.full(it) } ?: "—", style = num, fontWeight = FontWeight.Medium)
            Row {
                Text(Fmt.price(p.lastPrice, p.currency) + " ", style = MaterialTheme.typography.bodySmall.merge(num), color = sub)
                Text(Fmt.arrowPct(p.dayChangePct), style = MaterialTheme.typography.bodySmall.merge(num), color = c.of(p.dayChangePct, sub))
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// History chart

@Composable
private fun HistoryCard(vm: AppViewModel, m: Money) {
    val h = vm.history[vm.historyRange]
    val pts = h?.points?.filter { it.valueUSD != null }.orEmpty()
    var scrub by remember(vm.historyRange) { mutableStateOf<Int?>(null) }
    val sub = MaterialTheme.colorScheme.onSurfaceVariant
    Card {
        Column(Modifier.padding(vertical = 14.dp)) {
            val first = pts.firstOrNull()?.valueUSD
            val shown = scrub?.let { pts.getOrNull(it) } ?: pts.lastOrNull()
            val change = if (first != null && shown?.valueUSD != null) shown.valueUSD - first else null
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        shown?.let { (if (scrub != null) dateLabel(it.t, h!!.intraday) else "${vm.historyRange} 변동") } ?: "기록",
                        style = MaterialTheme.typography.bodySmall, color = sub,
                    )
                    if (change != null && first != null) {
                        Text(
                            (if (scrub != null) m.full(shown!!.valueUSD!!) + "  " else "") +
                                "${m.full(change, signed = true)} (${Fmt.pct(change / first)})",
                            style = MaterialTheme.typography.bodyMedium.merge(num), fontWeight = FontWeight.Medium,
                            color = if (scrub != null) MaterialTheme.colorScheme.onSurface else vm.colors.of(change, sub),
                        )
                    } else Text("—", color = sub)
                }
            }
            Spacer(Modifier.height(10.dp))
            val color = vm.colors.of(change, MaterialTheme.colorScheme.primary)
            if (pts.size >= 2) {
                LineChart(pts.map { it.valueUSD!! }, color, Modifier.fillMaxWidth().height(170.dp).padding(horizontal = 8.dp),
                    baseline = null, onScrub = { scrub = it })
            } else {
                Box(Modifier.fillMaxWidth().height(170.dp), contentAlignment = Alignment.Center) {
                    Text(if (vm.history.isEmpty()) "기록을 불러오는 중…" else "이 기간의 기록이 없어요", color = sub,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            Spacer(Modifier.height(10.dp))
            RangePicker(RANGES, vm.historyRange) { vm.setRange(it) }
        }
    }
}

@Composable
private fun RangePicker(ranges: List<String>, selected: String, onSelect: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        ranges.forEach { r ->
            val on = r == selected
            Text(
                r, fontSize = 13.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                color = if (on) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.clip(RoundedCornerShape(8.dp))
                    .background(if (on) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                    .clickable { onSelect(r) }.padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
    }
}

private fun dateLabel(t: Instant, intraday: Boolean): String =
    DateTimeFormatter.ofPattern(if (intraday) "M/d HH:mm" else "yyyy. M. d.").withZone(ZoneId.systemDefault()).format(t)

/** Line + soft fill; drag sideways or press and hold to scrub (reports the index under the finger, null on
 *  release). Vertical drags are left alone so the page scrolls even when the finger starts on the chart. */
@Composable
private fun LineChart(values: List<Double>, color: Color, modifier: Modifier, baseline: Double?,
                      onScrub: (Int?) -> Unit = {}) {
    var idx by remember(values) { mutableStateOf<Int?>(null) }
    val guide = MaterialTheme.colorScheme.outlineVariant
    val dot = MaterialTheme.colorScheme.surfaceContainer
    Canvas(
        modifier.pointerInput(values) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                fun at(x: Float) = ((x / size.width) * (values.size - 1)).toInt().coerceIn(0, values.size - 1)
                val startX = try {
                    withTimeout(viewConfiguration.longPressTimeoutMillis) {
                        awaitHorizontalTouchSlopOrCancellation(down.id) { ch, _ -> ch.consume() }
                    }?.position?.x ?: return@awaitEachGesture  // lifted, or the page took it as a scroll
                } catch (_: PointerEventTimeoutCancellationException) {
                    down.position.x  // held still
                }
                try {
                    idx = at(startX); onScrub(idx)
                    while (true) {
                        val ch = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!ch.pressed) break
                        idx = at(ch.position.x); onScrub(idx)
                        ch.consume()
                    }
                } finally {
                    idx = null; onScrub(null)
                }
            }
        },
    ) {
        val lo = minOf(values.min(), baseline ?: values.min())
        val hi = maxOf(values.max(), baseline ?: values.max())
        val span = (hi - lo).takeIf { it > 0 } ?: 1.0
        val padY = 6.dp.toPx()
        fun x(i: Int) = size.width * i / (values.size - 1)
        fun y(v: Double) = (padY + (size.height - 2 * padY) * (1 - (v - lo) / span)).toFloat()
        baseline?.let {
            drawLine(guide, Offset(0f, y(it)), Offset(size.width, y(it)), 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)))
        }
        val line = Path().apply {
            values.forEachIndexed { i, v -> if (i == 0) moveTo(x(i), y(v)) else lineTo(x(i), y(v)) }
        }
        val fill = Path().apply {
            addPath(line); lineTo(size.width, size.height); lineTo(0f, size.height); close()
        }
        drawPath(fill, Brush.verticalGradient(listOf(color.copy(alpha = 0.22f), color.copy(alpha = 0f))))
        drawPath(line, color, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        idx?.let { i ->
            drawLine(guide, Offset(x(i), 0f), Offset(x(i), size.height), 1.dp.toPx())
            drawCircle(color, 5.dp.toPx(), Offset(x(i), y(values[i])))
            drawCircle(dot, 2.5.dp.toPx(), Offset(x(i), y(values[i])))
        }
    }
}

// ---------------------------------------------------------------------------------------------
// 관심 종목

@Composable
private fun WatchScreen(vm: AppViewModel, open: (ChartTarget) -> Unit) {
    if (vm.portfolio == null) return Placeholder(vm)
    val c = vm.colors
    val sub = MaterialTheme.colorScheme.onSurfaceVariant
    val items = vm.watchlist.sortedByDescending { it.starred }
    LazyColumn(contentPadding = PaddingValues(16.dp), modifier = Modifier.fillMaxSize()) {
        item { SectionTitle("관심 종목", "${items.size}개", top = 0.dp) }
        if (items.isEmpty()) item {
            Card { Text("관심 종목이 없어요. Mac에서 추가하면 여기에 보여요.", color = sub, modifier = Modifier.padding(20.dp)) }
        } else item {
            Card {
                Column {
                    items.forEachIndexed { i, w ->
                        if (i > 0) HorizontalDivider(Modifier.padding(start = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
                        Row(
                            Modifier.clickable {
                                open(ChartTarget(w.symbol, w.displayName, w.ccy, w.price, w.changePct,
                                    vm.portfolio?.positions?.firstOrNull { it.symbol == w.symbol }))
                            }.padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(w.symbol, fontWeight = FontWeight.SemiBold)
                                    if (w.starred) {
                                        Spacer(Modifier.width(4.dp))
                                        Icon(Icons.Filled.Star, null, Modifier.size(14.dp), tint = Color(0xFFF5B82E))
                                    }
                                    if (w.heldQty != null) {
                                        Spacer(Modifier.width(6.dp))
                                        Text("보유", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            modifier = Modifier.clip(RoundedCornerShape(5.dp))
                                                .background(MaterialTheme.colorScheme.secondaryContainer).padding(horizontal = 5.dp, vertical = 1.dp))
                                    }
                                }
                                Text(w.displayName, style = MaterialTheme.typography.bodySmall, color = sub, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis)
                            }
                            if (w.spark.size >= 2) {
                                LineChart(w.spark, c.of(w.changePct, sub), Modifier.width(64.dp).height(28.dp), null)
                                Spacer(Modifier.width(12.dp))
                            }
                            Column(horizontalAlignment = Alignment.End, modifier = Modifier.widthIn(min = 84.dp)) {
                                Text(Fmt.price(w.price, w.ccy), style = num, fontWeight = FontWeight.Medium)
                                Text(Fmt.pct(w.changePct), style = MaterialTheme.typography.bodySmall.merge(num), color = c.of(w.changePct, sub))
                            }
                        }
                    }
                }
            }
        }
        item {
            Text("종목 추가·삭제는 Mac 앱에서 할 수 있어요.", style = MaterialTheme.typography.bodySmall, color = sub,
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Price chart sheet (asks the Mac mini through Firestore)

@Composable
private fun ChartSheet(vm: AppViewModel, t: ChartTarget) {
    var range by rememberSaveable { mutableStateOf("1M") }
    var chart by remember { mutableStateOf<PriceChart?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    var scrub by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(t.symbol, range) {
        err = null
        chart = null
        try { chart = vm.chart(t.symbol, range) } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { err = e.message }
    }
    val c = vm.colors
    val sub = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp).navigationBarsPadding()) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            Text("${t.symbol}", style = MaterialTheme.typography.bodyMedium, color = sub)
            Text(t.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(6.dp))
            val pts = chart?.points.orEmpty()
            val s = scrub?.let { pts.getOrNull(it) }
            Row(verticalAlignment = Alignment.Bottom) {
                Text(Fmt.price(s?.price ?: t.price, t.currency), style = MaterialTheme.typography.headlineSmall.merge(num),
                    fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.width(8.dp))
                if (s != null) Text(dateLabel(s.t, chart!!.intraday), color = sub, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(bottom = 4.dp))
                else Text(Fmt.arrowPct(t.changePct) + " 오늘", color = c.of(t.changePct, sub),
                    style = MaterialTheme.typography.bodyMedium.merge(num), modifier = Modifier.padding(bottom = 3.dp))
            }
        }
        Spacer(Modifier.height(12.dp))
        Box(Modifier.fillMaxWidth().height(200.dp), contentAlignment = Alignment.Center) {
            val ch = chart
            when {
                ch != null && ch.points.size >= 2 -> {
                    val vals = ch.points.map { it.price }
                    val base = if (ch.intraday) ch.prevClose else vals.first()
                    val color = c.of(vals.last() - (base ?: vals.first()), MaterialTheme.colorScheme.primary)
                    LineChart(vals, color, Modifier.fillMaxSize().padding(horizontal = 12.dp),
                        baseline = if (ch.intraday) ch.prevClose else null, onScrub = { scrub = it })
                }
                err != null -> Text(err!!, color = sub, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(24.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                ch != null -> Text("차트 데이터가 없어요", color = sub, style = MaterialTheme.typography.bodySmall)
                else -> CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.5.dp)
            }
        }
        Spacer(Modifier.height(10.dp))
        RangePicker(listOf("1D", "1W", "1M", "3M", "1Y", "5Y"), range) { range = it }
        t.position?.let { p ->
            val m = vm.money!!
            Spacer(Modifier.height(16.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                Stat("보유", "${Fmt.qty(p.quantity)}주")
                Stat("평단가", Fmt.price(p.avgCost, p.currency))
                Stat("평가금액", p.marketValueUSD?.let { m.full(it) } ?: "—")
                Stat("평가손익", p.unrealizedPL?.let { Fmt.amount(it, p.currency, signed = true) + " (${Fmt.pct(p.unrealizedPLPct)})" } ?: "—",
                    c.of(p.unrealizedPL, sub))
                Stat("오늘 손익", p.dayPL?.let { Fmt.amount(it, p.currency, signed = true) } ?: "—", c.of(p.dayPL, sub))
                Stat("비중", Fmt.pct(p.weight).removePrefix("+"))
            }
        }
    }
}

@Composable
private fun Stat(label: String, value: String, color: Color = MaterialTheme.colorScheme.onSurface) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, color = color, style = num, fontWeight = FontWeight.Medium)
    }
}

// ---------------------------------------------------------------------------------------------
// 설정

@Composable
private fun SettingsScreen(vm: AppViewModel) {
    val sub = MaterialTheme.colorScheme.onSurfaceVariant
    LazyColumn(contentPadding = PaddingValues(16.dp), modifier = Modifier.fillMaxSize()) {
        item { SectionTitle("계정", top = 0.dp) }
        item {
            Card {
                Column(Modifier.padding(16.dp)) {
                    Text(if (vm.demo) "예시 데이터" else vm.session?.email ?: "로그인됨", fontWeight = FontWeight.Medium)
                    Text("Mac mini ${Fmt.relative(vm.updated)} 업데이트", style = MaterialTheme.typography.bodySmall, color = sub)
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(onClick = { vm.signOut() }, shape = RoundedCornerShape(12.dp)) { Text("로그아웃") }
                }
            }
        }
        item { SectionTitle("표시 통화") }
        item {
            Card {
                Column {
                    val mac = vm.portfolio?.displayCurrency
                    listOf("" to "Mac 설정 따르기" + (mac?.let { " ($it)" } ?: ""), "KRW" to "원 (₩)", "USD" to "달러 ($)", "SGD" to "싱가포르 달러 (S$)")
                        .forEachIndexed { i, (code, label) ->
                            if (i > 0) HorizontalDivider(Modifier.padding(start = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
                            Row(
                                Modifier.fillMaxWidth().clickable { vm.setCurrency(code) }.padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(label, modifier = Modifier.weight(1f))
                                if (vm.currencyOverride == code) Text("✓", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                            }
                        }
                }
            }
        }
        item {
            Text(
                "이 앱은 보기 전용이에요. 데이터는 Mac mini의 money 앱이 30초마다 올려요.\n버전 ${BuildConfig.VERSION_NAME}",
                style = MaterialTheme.typography.bodySmall, color = sub,
                modifier = Modifier.fillMaxWidth().padding(top = 20.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
    }
}
