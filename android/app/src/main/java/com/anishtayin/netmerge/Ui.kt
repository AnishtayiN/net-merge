package com.anishtayin.netmerge

import android.app.Application
import android.content.Intent
import android.net.VpnService
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CallMerge
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.SignalCellularAlt
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import java.util.Locale

// ---------------- ViewModel ----------------

class MainViewModel(app: Application) : AndroidViewModel(app) {

    init {
        MergeEngine.init(app)
    }

    val running = MergeEngine.running
    val links = MergeEngine.links.links
    val speeds = MergeEngine.speeds
    val history = MergeEngine.totalHistory
    val strategy = MergeEngine.strategy
    val error = MergeEngine.lastError

    var consentRequester: ((Intent) -> Unit)? = null

    fun toggle() {
        val ctx = getApplication<Application>()
        if (running.value) {
            ctx.startService(
                Intent(ctx, MergeVpnService::class.java)
                    .setAction(MergeVpnService.ACTION_STOP)
            )
            return
        }
        val prepare = VpnService.prepare(ctx)
        if (prepare != null) {
            consentRequester?.invoke(prepare)
        } else {
            startService()
        }
    }

    fun onConsentResult(granted: Boolean) {
        if (granted) startService()
    }

    private fun startService() {
        val ctx = getApplication<Application>()
        ContextCompat.startForegroundService(
            ctx,
            Intent(ctx, MergeVpnService::class.java)
                .setAction(MergeVpnService.ACTION_START)
        )
    }

    fun setStrategy(s: Strategy) {
        MergeEngine.strategy.value = s
        runCatching { MergeEngine.balancer.strategy = s }
    }

    fun stat(type: LinkType): LinkStats = MergeEngine.balancer.stat(type)
}

// ---------------- Theme ----------------

private val Accent = Color(0xFF0891B2)
private val AccentDeep = Color(0xFF155E75)
private val Paper = Color(0xFFFAFAF8)
private val Ink = Color(0xFF1C2321)
private val Muted = Color(0xFF6B7280)
private val Hairline = Color(0xFFE7E5E0)
private val GoodGreen = Color(0xFF16A34A)
private val BadRed = Color(0xFFDC2626)

private val NetMergeColors = lightColorScheme(
    primary = Accent,
    background = Paper,
    surface = Color.White,
    onBackground = Ink,
    onSurface = Ink
)

// ---------------- UI ----------------

@Composable
fun NetMergeApp(vm: MainViewModel) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        MaterialTheme(colorScheme = NetMergeColors) {
            val running by vm.running.collectAsState()
            val links by vm.links.collectAsState()
            val speeds by vm.speeds.collectAsState()
            val history by vm.history.collectAsState()
            val strategy by vm.strategy.collectAsState()
            val error by vm.error.collectAsState()

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Paper)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 18.dp)
            ) {
                // header
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(46.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                Brush.linearGradient(listOf(Accent, AccentDeep))
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Filled.CallMerge, null,
                            tint = Color.White, modifier = Modifier.size(26.dp)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            "نت‌مرج", fontSize = 22.sp, fontWeight = FontWeight.Bold,
                            color = Ink
                        )
                        Text(
                            "ادغام وای‌فای و دیتای موبایل",
                            fontSize = 12.5.sp, color = Muted
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    StatusPill(running)
                }

                if (error != null) {
                    Spacer(Modifier.height(14.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFFFDECEC))
                            .padding(12.dp)
                    ) {
                        Text(error ?: "", color = BadRed, fontSize = 13.sp)
                    }
                }

                Spacer(Modifier.height(26.dp))

                // power button
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(104.dp)
                            .clip(CircleShape)
                            .background(
                                if (running) {
                                    Brush.linearGradient(listOf(Accent, AccentDeep))
                                } else {
                                    Brush.linearGradient(
                                        listOf(Color(0xFFE5E7EB), Color(0xFFD1D5DB))
                                    )
                                }
                            )
                            .clickable { vm.toggle() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Filled.PowerSettingsNew, null,
                            tint = Color.White, modifier = Modifier.size(46.dp)
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        if (running) "در حال ادغام — برای توقف بزن"
                        else "برای شروع ادغام بزن",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (running) AccentDeep else Muted
                    )
                }

                Spacer(Modifier.height(22.dp))

                // total speed + chart
                val totalDown = speeds.values.sumOf { it.first }
                val totalUp = speeds.values.sumOf { it.second }
                Card {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        SpeedBlock("↓ دانلود", formatSpeed(totalDown))
                        SpeedBlock("↑ آپلود", formatSpeed(totalUp))
                        val activeTotal = LinkType.values()
                            .sumOf { vm.stat(it).active.get() }
                        SpeedBlock("اتصال فعال", activeTotal.toString())
                    }
                    Spacer(Modifier.height(12.dp))
                    Sparkline(history)
                }

                Spacer(Modifier.height(16.dp))

                // link cards
                LinkCard(
                    title = "وای‌فای",
                    icon = { Icon(Icons.Filled.Wifi, null, tint = Accent, modifier = Modifier.size(24.dp)) },
                    info = links[LinkType.WIFI],
                    speed = speeds[LinkType.WIFI],
                    stat = vm.stat(LinkType.WIFI)
                )
                Spacer(Modifier.height(12.dp))
                LinkCard(
                    title = "دیتای موبایل",
                    icon = {
                        Icon(
                            Icons.Filled.SignalCellularAlt, null,
                            tint = Accent, modifier = Modifier.size(24.dp)
                        )
                    },
                    info = links[LinkType.CELLULAR],
                    speed = speeds[LinkType.CELLULAR],
                    stat = vm.stat(LinkType.CELLULAR)
                )

                Spacer(Modifier.height(20.dp))

                // strategy
                Text(
                    "روش توزیع اتصال‌ها",
                    fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Ink
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    strategyDescription(strategy),
                    fontSize = 12.5.sp, color = Muted
                )
                Spacer(Modifier.height(10.dp))
                StrategyChips(strategy) { vm.setStrategy(it) }

                Spacer(Modifier.height(20.dp))

                // honest note
                Card(containerColor = Color(0xFFF3F4F1)) {
                    Text(
                        "چطور کار می‌کند؟ هر اتصال جدید روی یکی از دو لینک می‌رود؛ " +
                            "پس دانلودهای موازی، مرور چندسایته و آپدیت‌ها از هر دو اینترنت با هم استفاده می‌کنند — " +
                            "دقیقاً مثل نسخه دسکتاپ نت‌مرج. سقف سرعت یک اتصال تکی، سریع‌ترین لینک توست؛ " +
                            "بدون سرور واسط، تجمیع تک‌اتصال روی اندروید ممکن نیست و هیچ برنامه‌ای نمی‌تواند.",
                        fontSize = 12.5.sp, color = Muted, lineHeight = 20.sp
                    )
                }

                Spacer(Modifier.height(16.dp))
                Text(
                    "NetMerge for Android — بر پایه پروژه متن‌باز net-merge",
                    fontSize = 11.sp, color = Muted,
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                )
            }
        }
    }
}

@Composable
private fun StatusPill(running: Boolean) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (running) Color(0xFFE6F7EE) else Color(0xFFF1F1EF))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (running) GoodGreen else Muted)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            if (running) "متصل" else "قطع",
            fontSize = 12.sp,
            color = if (running) GoodGreen else Muted,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun Card(
    containerColor: Color = Color.White,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(containerColor)
            .border(1.dp, Hairline, RoundedCornerShape(16.dp))
            .padding(16.dp)
    ) { content() }
}

@Composable
private fun SpeedBlock(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            value, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Ink
        )
        Text(label, fontSize = 11.5.sp, color = Muted)
    }
}

@Composable
private fun Sparkline(history: List<Long>) {
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp)
    ) {
        if (history.size < 2) {
            drawLine(
                Muted.copy(alpha = 0.3f),
                Offset(0f, size.height / 2),
                Offset(size.width, size.height / 2),
                strokeWidth = 2f
            )
            return@Canvas
        }
        val maxV = (history.maxOrNull() ?: 1L).coerceAtLeast(1L)
        val stepX = size.width / (history.size - 1)
        val path = Path()
        history.forEachIndexed { i, v ->
            val x = i * stepX
            val y = size.height - (v.toFloat() / maxV) * (size.height - 6f) - 3f
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        val fill = Path()
        fill.addPath(path)
        fill.lineTo(size.width, size.height)
        fill.lineTo(0f, size.height)
        fill.close()
        drawPath(fill, Accent.copy(alpha = 0.12f))
        drawPath(path, Accent, style = Stroke(width = 2.5f))
    }
}

@Composable
private fun LinkCard(
    title: String,
    icon: @Composable () -> Unit,
    info: LinkInfo?,
    speed: Pair<Long, Long>?,
    stat: LinkStats
) {
    val connected = info?.network != null
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            icon()
            Spacer(Modifier.width(10.dp))
            Text(
                title, fontSize = 15.5.sp, fontWeight = FontWeight.Bold, color = Ink
            )
            Spacer(Modifier.weight(1f))
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(if (connected) GoodGreen else BadRed)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                if (connected) "متصل" else "قطع",
                fontSize = 12.5.sp,
                color = if (connected) GoodGreen else BadRed
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            MiniStat("IP", info?.ip ?: "—")
            MiniStat(
                "پینگ",
                if (connected && (info?.latencyMs ?: -1) >= 0) {
                    "${info?.latencyMs} ms"
                } else {
                    "—"
                }
            )
            MiniStat("↓ سرعت", formatSpeed(speed?.first ?: 0))
            MiniStat("↑ سرعت", formatSpeed(speed?.second ?: 0))
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            MiniStat(
                "مصرف این نشست",
                formatBytes(stat.downBytes.get() + stat.upBytes.get())
            )
            MiniStat("اتصال فعال", stat.active.get().toString())
            MiniStat("کل نشست‌ها", stat.totalSessions.get().toString())
        }
    }
}

@Composable
private fun MiniStat(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            value, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = Ink
        )
        Text(label, fontSize = 10.5.sp, color = Muted)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StrategyChips(current: Strategy, onPick: (Strategy) -> Unit) {
    val items = listOf(
        Strategy.BALANCED to "متوازن",
        Strategy.FASTEST to "سریع‌ترین لینک",
        Strategy.WIFI_ONLY to "فقط وای‌فای",
        Strategy.MOBILE_ONLY to "فقط موبایل",
        Strategy.FAILOVER to "پشتیبان"
    )
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items.forEach { (strategy, label) ->
            val selected = strategy == current
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (selected) Accent else Color.White)
                    .border(
                        1.dp,
                        if (selected) Accent else Hairline,
                        RoundedCornerShape(50)
                    )
                    .clickable { onPick(strategy) }
                    .padding(horizontal = 14.dp, vertical = 8.dp)
            ) {
                Text(
                    label, fontSize = 13.sp,
                    color = if (selected) Color.White else Ink,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                )
            }
        }
    }
}

private fun strategyDescription(s: Strategy): String = when (s) {
    Strategy.BALANCED -> "اتصال‌های جدید یکی‌درمیان بین هر دو لینک پخش می‌شوند."
    Strategy.FASTEST -> "هر اتصال روی لینکی می‌رود که پینگش کمتر است."
    Strategy.WIFI_ONLY -> "همه‌چیز فقط از وای‌فای می‌رود (لینک دوم آماده‌باش است)."
    Strategy.MOBILE_ONLY -> "همه‌چیز فقط از دیتای موبایل می‌رود."
    Strategy.FAILOVER -> "وای‌فای لینک اصلی است؛ اگر قطع شود، موبایل جایش را می‌گیرد."
}

// ---------------- formatting ----------------

fun formatSpeed(bytesPerSec: Long): String {
    val bits = bytesPerSec * 8
    return when {
        bits >= 1_000_000 -> String.format(Locale.US, "%.1f Mbps", bits / 1_000_000.0)
        bits >= 1_000 -> String.format(Locale.US, "%.0f Kbps", bits / 1_000.0)
        else -> "$bits bps"
    }
}

fun formatBytes(bytes: Long): String {
    return when {
        bytes >= 1_000_000_000 -> String.format(Locale.US, "%.2f GB", bytes / 1e9)
        bytes >= 1_000_000 -> String.format(Locale.US, "%.1f MB", bytes / 1e6)
        bytes >= 1_000 -> String.format(Locale.US, "%.1f KB", bytes / 1e3)
        else -> "$bytes B"
    }
}
