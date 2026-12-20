package com.v2ray.ang.ui.main

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import com.v2ray.ang.R
import kotlin.math.sin

/** Splash hacker hanya sekali per proses (tidak diulang saat layar diputar/aktivitas dibuat ulang). */
internal object NisaSplashState {
    @Volatile
    var shown = false
}

private const val SPLASH_MS = 2800L
private const val RAIN_CHARS = "01ABCDEF2468<>/{}#%&*"
private val NEON_GREEN = Color(0xFF00FF41)
private val NEON_CYAN = Color(0xFF00E5FF)

private val BOOT_LINES = listOf(
    "inisialisasi inti NISA",
    "memuat modul tunnel",
    "kunci AES-256 aktif",
    "memeriksa resolver SlowDNS",
    "akses diberikan",
)

private fun hash(a: Int, b: Int): Int {
    var x = a * 374761393 + b * 668265263
    x = (x xor (x ushr 13)) * 1274126177
    return x xor (x ushr 16)
}

/**
 * Animasi loading bernuansa hacker (hujan kode, logo bergetar, baris boot, progress) di atas layar utama.
 * Layar utama sudah dimuat di belakangnya, jadi animasi tidak menambah waktu tunggu selain durasinya.
 * Ketuk setelah 0,9 detik untuk melewati.
 */
@Composable
internal fun NisaSplash(onFinished: () -> Unit) {
    var elapsed by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        val start = androidx.compose.runtime.withFrameNanos { it }
        while (true) {
            val now = androidx.compose.runtime.withFrameNanos { it }
            val e = (now - start) / 1_000_000L
            if (e - elapsed >= 33L || e >= SPLASH_MS) elapsed = e
            if (e >= SPLASH_MS) break
        }
        onFinished()
    }

    val t = elapsed
    val paint = remember {
        Paint().apply {
            isAntiAlias = true
            typeface = Typeface.MONOSPACE
        }
    }
    val fadeIn = (t / 400f).coerceIn(0f, 1f)
    val fadeOut = ((SPLASH_MS - t) / 350f).coerceIn(0f, 1f)
    val glitch = (t % 700L) < 120L
    val jitterDp = if (glitch) ((hash((t / 40L).toInt(), 7) and 0xFF) % 13 - 6) else 0
    val pulse = 1f + 0.015f * sin(t / 180.0).toFloat()
    val progress = (t / (SPLASH_MS - 300f)).coerceIn(0f, 1f)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .alpha(fadeOut)
            .background(Color.Black)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                if (t > 900L) onFinished()
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val cw = 15.dp.toPx()
            val rh = cw * 1.15f
            val cols = (size.width / cw).toInt() + 1
            val trail = 14
            paint.textSize = 13.dp.toPx()
            val nc = drawContext.canvas.nativeCanvas
            for (c in 0 until cols) {
                val speed = 0.18f + (hash(c, 1) and 0xFF) / 255f * 0.35f
                val span = size.height + trail * rh
                val headY = (t * speed + (hash(c, 2) and 0x3FF) * 3f) % span
                for (k in 0 until trail) {
                    val y = headY - k * rh
                    if (y < 0f || y > size.height) continue
                    val a = (255f * (1f - k / trail.toFloat()) * 0.42f * fadeIn).toInt()
                    val ch = RAIN_CHARS[(hash(c, (y / rh).toInt() + (t / 120L).toInt()) and 0x7FFFFFFF) % RAIN_CHARS.length]
                    paint.color = if (k == 0) {
                        android.graphics.Color.argb(a, 200, 255, 210)
                    } else {
                        android.graphics.Color.argb(a, 0, 255, 65)
                    }
                    nc.drawText(ch.toString(), c * cw, y, paint)
                }
            }
            val bandH = 90.dp.toPx()
            val sy = ((t % 1400L) / 1400f) * (size.height + bandH) - bandH
            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(Color.Transparent, Color(0x2200E5FF), Color.Transparent),
                    startY = sy,
                    endY = sy + bandH,
                ),
                topLeft = Offset(0f, sy),
                size = Size(size.width, bandH),
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 28.dp),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Image(
                painter = painterResource(R.drawable.nisa_splash_logo),
                contentDescription = null,
                modifier = Modifier
                    .size(230.dp)
                    .offset(x = jitterDp.dp)
                    .graphicsLayer {
                        scaleX = pulse
                        scaleY = pulse
                    }
                    .alpha(fadeIn * (if (glitch) 0.78f else 1f)),
            )
            Spacer(Modifier.height(14.dp))
            Text(
                text = "NISA TUNNELING // SECURE ACCESS",
                color = NEON_CYAN,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                letterSpacing = 2.sp,
                modifier = Modifier.alpha(fadeIn),
            )
            Spacer(Modifier.height(14.dp))
            BOOT_LINES.forEachIndexed { i, line ->
                val startAt = 350L + i * 450L
                val typed = (((t - startAt) / 22L).toInt()).coerceIn(0, line.length)
                val done = t - startAt > line.length * 22L + 80L
                Text(
                    text = buildAnnotatedString {
                        if (t < startAt) {
                            append(" ")
                        } else {
                            withStyle(SpanStyle(color = NEON_GREEN)) { append("> ") }
                            withStyle(SpanStyle(color = Color(0xFFB0BEC5))) { append(line.substring(0, typed)) }
                            if (done) withStyle(SpanStyle(color = NEON_GREEN)) { append("  [OK]") }
                        }
                    },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    maxLines = 1,
                    modifier = Modifier.fillMaxWidth(0.82f),
                )
            }
            Spacer(Modifier.height(16.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.7f)
                    .height(3.dp)
                    .background(Color(0x3300FF41)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress)
                        .fillMaxHeight()
                        .background(Brush.horizontalGradient(listOf(NEON_CYAN, NEON_GREEN))),
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = "${(progress * 100).toInt()}%",
                color = NEON_GREEN,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }
    }
}
