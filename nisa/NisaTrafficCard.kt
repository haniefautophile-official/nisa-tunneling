package com.v2ray.ang.ui.main

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Scaffold
import androidx.compose.ui.res.stringResource
import com.v2ray.ang.R
import com.v2ray.ang.ui.compose.AppTopBar
import com.v2ray.ang.ui.compose.NavigationBarsSpacer
import com.v2ray.ang.util.NisaTraffic
import com.v2ray.ang.util.TunnelLog
import java.util.Locale

private val CyberCyan = Color(0xFFFF1F2D) // aksen utama (merah)
private val CyberPink = Color(0xFFC9CED6) // aksen kedua (perak)
private val CyberGreen = Color(0xFF39FF88)
private val CyberMuted = Color(0xFFA89B9D)
private const val MAX_POINTS = 40

private fun formatSpeed(bytesPerSecond: Double): String = when {
    bytesPerSecond >= 1_048_576.0 -> String.format(Locale.US, "%.1f MB/s", bytesPerSecond / 1_048_576.0)
    bytesPerSecond >= 1024.0 -> String.format(Locale.US, "%.1f KB/s", bytesPerSecond / 1024.0)
    else -> String.format(Locale.US, "%.0f B/s", bytesPerSecond)
}

private fun Modifier.neonCard(): Modifier {
    val shape = RoundedCornerShape(18.dp)
    return this
        .shadow(14.dp, shape, ambientColor = CyberCyan, spotColor = CyberCyan)
        .clip(shape)
        .background(Brush.verticalGradient(listOf(Color(0xE61A0708), Color(0xE6050101))))
        .border(1.dp, Brush.linearGradient(listOf(CyberCyan.copy(alpha = 0.85f), CyberCyan.copy(alpha = 0.35f))), shape)
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        color = CyberCyan,
        fontSize = 13.sp,
        fontWeight = FontWeight.Bold,
        fontFamily = FontFamily.Monospace,
        letterSpacing = 3.sp
    )
}

@Composable
private fun StatusChip(isRunning: Boolean) {
    val chipColor = if (isRunning) CyberGreen else CyberMuted
    Text(
        text = if (isRunning) "AKTIF" else "TIDAK AKTIF",
        color = chipColor,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        fontFamily = FontFamily.Monospace,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(chipColor.copy(alpha = 0.15f))
            .border(1.dp, chipColor.copy(alpha = 0.6f), RoundedCornerShape(50))
            .padding(horizontal = 10.dp, vertical = 3.dp)
    )
}

/**
 * Layar penuh "Trafik & Log": kartu kecepatan + grafik di atas, kotak log memanjang di bawah.
 * Data kecepatan masuk lewat broadcast dari NotificationManager (tiap ~3 detik saat VPN aktif);
 * status AKTIF ditentukan dari ada/tidaknya broadcast terbaru.
 */
@Composable
fun NisaTrafficScreen(onBackClick: () -> Unit) {
    val context = LocalContext.current
    var up by remember { mutableStateOf(0.0) }
    var down by remember { mutableStateOf(0.0) }
    var peakUp by remember { mutableStateOf(0.0) }
    var peakDown by remember { mutableStateOf(0.0) }
    var lastSeen by remember { mutableStateOf(0L) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    val upHistory = remember { mutableStateListOf<Float>() }
    val downHistory = remember { mutableStateListOf<Float>() }

    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }
    // NISA_PERF_V1: detak tiap detik hanya mengubah `now`; layar recompose hanya saat status AKTIF/TIDAK AKTIF berganti
    val isRunning by remember { derivedStateOf { lastSeen != 0L && now - lastSeen < 8000L } }

    LaunchedEffect(isRunning) {
        if (!isRunning) {
            up = 0.0
            down = 0.0
            peakUp = 0.0
            peakDown = 0.0
            upHistory.clear()
            downHistory.clear()
        }
    }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                if (intent == null) return
                val u = intent.getDoubleExtra(NisaTraffic.EXTRA_UP, 0.0)
                val d = intent.getDoubleExtra(NisaTraffic.EXTRA_DOWN, 0.0)
                lastSeen = System.currentTimeMillis()
                now = lastSeen
                up = u
                down = d
                if (u > peakUp) peakUp = u
                if (d > peakDown) peakDown = d
                upHistory.add(u.toFloat())
                downHistory.add(d.toFloat())
                while (upHistory.size > MAX_POINTS) upHistory.removeAt(0)
                while (downHistory.size > MAX_POINTS) downHistory.removeAt(0)
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(NisaTraffic.ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        onDispose {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.title_nisa_traffic),
                onBackClick = onBackClick
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(12.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .neonCard()
                    .padding(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SectionLabel("TRAFIK")
                    StatusChip(isRunning)
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    TrafficStat("↓ UNDUH", formatSpeed(down), formatSpeed(peakDown), CyberCyan, false)
                    TrafficStat("UNGGAH ↑", formatSpeed(up), formatSpeed(peakUp), CyberPink, true)
                }
                Spacer(Modifier.height(10.dp))
                TrafficGraph(
                    down = downHistory.toList(),
                    up = upHistory.toList(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(96.dp)
                )
            }

            Spacer(Modifier.height(12.dp))

            NisaLogPanel(Modifier.fillMaxWidth().weight(1f))
            NavigationBarsSpacer()
        }
    }
}

// ---------- Bingkai neon 3D (merah menyala, sudut potong, glow berlapis) ----------
private fun neonChamferPath(l: Float, t: Float, r: Float, b: Float, c: Float, k: Float): Path {
    val cx = (l + r) / 2f
    val w = (r - l) * 0.16f
    return Path().apply {
        moveTo(l + c, t)
        if (k > 0f) {
            lineTo(cx - w, t); lineTo(cx - w + k, t - k); lineTo(cx + w - k, t - k); lineTo(cx + w, t)
        }
        lineTo(r - c, t); lineTo(r, t + c); lineTo(r, b - c); lineTo(r - c, b)
        if (k > 0f) {
            lineTo(cx + w, b); lineTo(cx + w - k, b + k); lineTo(cx - w + k, b + k); lineTo(cx - w, b)
        }
        lineTo(l + c, b); lineTo(l, b - c); lineTo(l, t + c)
        close()
    }
}

private fun neonShapePath(l: Float, t: Float, r: Float, b: Float, c: Float, k: Float, pill: Boolean): Path =
    if (pill) Path().apply { addRoundRect(RoundRect(l, t, r, b, CornerRadius((b - t) / 2f, (b - t) / 2f))) }
    else neonChamferPath(l, t, r, b, c, k)

/**
 * Bingkai neon 3D: glow merah berlapis, rim metalik bergradasi, garis highlight dan garis
 * bayangan di dalam. pill = true untuk bentuk kapsul (bilah bawah, tab), bump = true untuk
 * tonjolan trapesium di tengah sisi atas/bawah (seperti bingkai tab di desain).
 */
fun Modifier.nisaNeonFrame(
    cut: Dp = 14.dp,
    pill: Boolean = false,
    bump: Boolean = false,
    fill: Boolean = true,
    inset: Dp = 6.dp
): Modifier = this.drawBehind {
    val g = inset.toPx()
    val l = g
    val t = g
    val r = size.width - g
    val b = size.height - g
    if (r - l < 40f || b - t < 20f) return@drawBehind
    val c = minOf(cut.toPx(), (b - t) / 2f, (r - l) / 2f)
    val k = if (bump) minOf(4.dp.toPx(), g) else 0f
    val path = neonShapePath(l, t, r, b, c, k, pill)
    val red = Color(0xFFFF1F2D)

    if (fill) {
        drawPath(path, Brush.verticalGradient(listOf(Color(0xCC1C0507), Color(0xE6030001))))
    }
    // glow berlapis (luar ke dalam, makin terang)
    for (i in 5 downTo 1) {
        drawPath(
            path,
            red.copy(alpha = 0.20f / i),
            style = Stroke(width = (2.dp + (2.6f * i).dp).toPx(), join = StrokeJoin.Round)
        )
    }
    // rim utama (gradasi atas terang ke bawah gelap = kesan 3D)
    drawPath(
        path,
        Brush.verticalGradient(listOf(Color(0xFFFF6B6B), Color(0xFFFF1F2D), Color(0xFFA00010)), startY = t, endY = b),
        style = Stroke(width = 2.4.dp.toPx(), join = StrokeJoin.Round)
    )
    // garis highlight tipis tepat di dalam rim
    val i1 = 2.2.dp.toPx()
    val hl = neonShapePath(l + i1, t + i1, r - i1, b - i1, maxOf(c - i1, 0f), 0f, pill)
    drawPath(
        hl,
        Brush.verticalGradient(listOf(Color(0xCCFFC2C2), Color(0x00FFC2C2)), startY = t, endY = (t + b) / 2f),
        style = Stroke(width = 0.9.dp.toPx(), join = StrokeJoin.Round)
    )
    // garis bayangan gelap di dalam (kedalaman)
    val i2 = 4.dp.toPx()
    if (r - l > 2 * i2 + 20f && b - t > 2 * i2 + 10f) {
        val sh = neonShapePath(l + i2, t + i2, r - i2, b - i2, maxOf(c - i2, 0f), 0f, pill)
        drawPath(sh, Color(0x99000000), style = Stroke(width = 1.4.dp.toPx(), join = StrokeJoin.Round))
    }
    // aksen terang di tengah sisi atas dan bawah
    if (!pill) {
        val cx = (l + r) / 2f
        val half = (r - l) * 0.12f
        for (y in listOf(t, b)) {
            drawLine(red.copy(alpha = 0.35f), Offset(cx - half, y), Offset(cx + half, y), strokeWidth = 7.dp.toPx(), cap = StrokeCap.Round)
            drawLine(Color(0xFFFF8A8A), Offset(cx - half, y), Offset(cx + half, y), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        }
    }
}

/** Tab segmented "Main | Log" di layar utama (gaya dashboard). */
@Composable
fun NisaMainTabs(selected: Int, onSelect: (Int) -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp, vertical = 2.dp)
            .nisaNeonFrame(cut = 18.dp, bump = true)
            .padding(horizontal = 22.dp, vertical = 16.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(50))
                .background(Color(0xFF0A0405))
                .nisaNeonFrame(pill = true, fill = false, inset = 1.dp)
                .padding(4.dp)
        ) {
            listOf("MAIN", "LOG").forEachIndexed { i, label ->
                val on = i == selected
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .then(if (on) Modifier.shadow(8.dp, RoundedCornerShape(50), ambientColor = CyberCyan, spotColor = CyberCyan) else Modifier)
                        .clip(RoundedCornerShape(50))
                        .background(if (on) Brush.verticalGradient(listOf(Color(0xFFFF4A4A), Color(0xFFC40012), Color(0xFF7A000B))) else Brush.verticalGradient(listOf(Color.Transparent, Color.Transparent)))
                        .then(if (on) Modifier.border(1.dp, Color(0xFFFF9A9A).copy(alpha = 0.7f), RoundedCornerShape(50)) else Modifier)
                        .clickable { onSelect(i) }
                        .padding(vertical = 9.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        color = if (on) Color.White else CyberMuted,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }
            }
        }
    }
}

/** Kartu LOG: banner server SSH (kalau ada) + log tunnel, tombol HAPUS LOG. */
@Composable
fun NisaLogPanel(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .neonCard()
            .padding(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            SectionLabel("LOG")
            Text(
                text = "HAPUS LOG",
                color = CyberMuted,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.clickable { TunnelLog.clear() }
            )
        }
        Spacer(Modifier.height(8.dp))
        NisaLogView(Modifier.weight(1f).fillMaxWidth())
    }
}

/** Log tunnel SSH/SlowDNS dengan timestamp; otomatis menggulir ke baris terbaru. */
@Composable
private fun NisaLogView(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var lines by remember { mutableStateOf(emptyList<String>()) }
    var banner by remember { mutableStateOf("") }
    val scroll = rememberScrollState()
    LaunchedEffect(Unit) {
        TunnelLog.init(context)
        // NISA_PERF_V1: baca isi hanya bila berkas log/banner berubah (sebelumnya dibaca ulang tiap detik)
        var lastStamp: Triple<Pair<Long, Long>, Long, Boolean>? = null
        while (true) {
            val stamp = withContext(Dispatchers.IO) {
                val bf = java.io.File(context.filesDir, "ssh_banner.txt")
                Triple(TunnelLog.stamp(), bf.lastModified(), bf.exists())
            }
            if (stamp != lastStamp) {
                lastStamp = stamp
                lines = withContext(Dispatchers.IO) { TunnelLog.readLines() }
                banner = withContext(Dispatchers.IO) {
                    try {
                        val f = java.io.File(context.filesDir, "ssh_banner.txt")
                        if (f.exists()) f.readText().trim() else ""
                    } catch (_: Exception) {
                        ""
                    }
                }
            }
            delay(1000)
        }
    }
    LaunchedEffect(lines.size) { scroll.animateScrollTo(scroll.maxValue) }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF050102))
            .verticalScroll(scroll)
            .padding(10.dp)
    ) {
        Column {
            if (banner.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(CyberPink.copy(alpha = 0.10f))
                        .border(1.dp, CyberPink.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                        .padding(10.dp)
                ) {
                    Text(
                        text = "BANNER SERVER",
                        color = CyberPink,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 2.sp
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = banner,
                        color = Color.White,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
                Spacer(Modifier.height(10.dp))
            }
            Text(
                text = if (lines.isEmpty()) "Belum ada log. Sambungkan profil." else lines.joinToString("\n"),
                color = Color(0xFFE6E6E6),
                fontSize = 11.sp,
                lineHeight = 14.sp,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}

@Composable
private fun TrafficStat(label: String, value: String, peak: String, color: Color, alignEnd: Boolean) {
    Column(horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start) {
        Text(
            text = label,
            color = color.copy(alpha = 0.9f),
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            letterSpacing = 2.sp
        )
        Text(
            text = value,
            color = Color.White,
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
        Text(
            text = "Puncak $peak",
            color = CyberMuted,
            fontSize = 11.sp
        )
    }
}

@Composable
private fun TrafficGraph(down: List<Float>, up: List<Float>, modifier: Modifier) {
    Canvas(modifier = modifier) {
        var maxValue = 1f
        for (v in down) if (v > maxValue) maxValue = v
        for (v in up) if (v > maxValue) maxValue = v

        for (i in 1..3) {
            val y = size.height * i / 4f
            drawLine(
                color = CyberCyan.copy(alpha = 0.12f),
                start = Offset(0f, y),
                end = Offset(size.width, y),
                strokeWidth = 1.dp.toPx()
            )
        }
        drawSeries(down, maxValue, CyberCyan)
        drawSeries(up, maxValue, CyberPink)
    }
}

private fun DrawScope.drawSeries(data: List<Float>, maxValue: Float, color: Color) {
    if (data.size < 2) return
    val stepX = size.width / (MAX_POINTS - 1)
    val startX = size.width - stepX * (data.size - 1)
    val usableHeight = size.height * 0.9f

    fun pointAt(i: Int): Offset =
        Offset(startX + stepX * i, size.height - (data[i] / maxValue) * usableHeight - 2f)

    val line = Path()
    val area = Path()
    val first = pointAt(0)
    line.moveTo(first.x, first.y)
    area.moveTo(first.x, size.height)
    area.lineTo(first.x, first.y)
    var prev = first
    for (i in 1 until data.size) {
        val p = pointAt(i)
        val midX = (prev.x + p.x) / 2f
        line.cubicTo(midX, prev.y, midX, p.y, p.x, p.y)
        area.cubicTo(midX, prev.y, midX, p.y, p.x, p.y)
        prev = p
    }
    area.lineTo(prev.x, size.height)
    area.close()

    drawPath(
        path = area,
        brush = Brush.verticalGradient(listOf(color.copy(alpha = 0.30f), Color.Transparent))
    )
    // lapisan cahaya (glow) di belakang garis utama
    drawPath(
        path = line,
        color = color.copy(alpha = 0.22f),
        style = Stroke(width = 8.dp.toPx(), cap = StrokeCap.Round)
    )
    drawPath(
        path = line,
        color = color,
        style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round)
    )
}
