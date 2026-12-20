package com.v2ray.ang.ui.main

import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.widget.TextView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.text.HtmlCompat
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.NisaNote

private val NOTE_PANEL = Color(0xFF0B0F14)
private val NOTE_COLORS = listOf(
    "FF5252", "FFAB40", "FFEB3B", "69F0AE", "18FFFF", "448AFF", "E040FB", "FFFFFF",
)

/** Teks HTML (tanpa script/gambar) lewat TextView; mendukung b, i, u, font color, span style, h1-h6, a href, ul/li. */
@Composable
private fun NisaHtmlText(html: String, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            TextView(ctx).apply {
                movementMethod = LinkMovementMethod.getInstance()
                setTextColor(0xFFE6EDF3.toInt())
                setLinkTextColor(0xFF4FC3F7.toInt())
                textSize = 15f
            }
        },
        update = { tv ->
            tv.text = HtmlCompat.fromHtml(NisaNote.render(html), HtmlCompat.FROM_HTML_MODE_COMPACT)
            tv.maxLines = maxLines
            tv.ellipsize = if (maxLines == Int.MAX_VALUE) null else TextUtils.TruncateAt.END
        },
    )
}

@Composable
private fun ToolButton(
    label: String,
    fontStyle: FontStyle? = null,
    decoration: TextDecoration? = null,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF263238))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp,
            fontStyle = fontStyle,
            textDecoration = decoration,
        )
    }
}

/**
 * Dialog catatan saat "Bagikan file". Catatan boleh HTML; tombol di atas membungkus teks yang dipilih
 * dengan tag (tebal, miring, garis bawah, judul, warna). Kosong / "Tanpa catatan" = file tanpa catatan.
 */
@Composable
internal fun NisaNoteEditorDialog(
    initial: String = "",
    onSave: (String) -> Unit,
    onSkip: () -> Unit,
    onDismiss: () -> Unit,
) {
    var tfv by remember { mutableStateOf(TextFieldValue(initial.take(NisaNote.MAX_LEN))) }
    var preview by remember { mutableStateOf(false) }

    fun wrap(open: String, close: String) {
        val t = tfv.text
        val s = tfv.selection.min
        val e = tfv.selection.max
        val nt = t.substring(0, s) + open + t.substring(s, e) + close + t.substring(e)
        if (nt.length > NisaNote.MAX_LEN) return
        val cursor = if (s == e) s + open.length else e + open.length + close.length
        tfv = TextFieldValue(nt, TextRange(cursor))
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Catatan di file (opsional)") },
        text = {
            Column {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ToolButton("B") { wrap("<b>", "</b>") }
                    ToolButton("I", fontStyle = FontStyle.Italic) { wrap("<i>", "</i>") }
                    ToolButton("U", decoration = TextDecoration.Underline) { wrap("<u>", "</u>") }
                    ToolButton("H") { wrap("<h2>", "</h2>") }
                    ToolButton("↵") { wrap("<br>", "") }
                    NOTE_COLORS.forEach { hex ->
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(Color(("FF$hex").toLong(16)))
                                .clickable { wrap("<font color=\"#$hex\">", "</font>") },
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                if (preview) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 140.dp, max = 220.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(NOTE_PANEL)
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp),
                    ) { NisaHtmlText(tfv.text) }
                } else {
                    OutlinedTextField(
                        value = tfv,
                        onValueChange = { if (it.text.length <= NisaNote.MAX_LEN) tfv = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 140.dp, max = 220.dp),
                        placeholder = { Text("Tulis catatan. Boleh HTML.") },
                        supportingText = {
                            Text("${tfv.text.length}/${NisaNote.MAX_LEN}  •  b, i, u, font color, h1-h6, br, a href")
                        },
                    )
                }
                TextButton(onClick = { preview = !preview }) {
                    Text(if (preview) "Kembali menulis" else "Pratinjau")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { if (tfv.text.isBlank()) onSkip() else onSave(tfv.text) }) { Text("Simpan file") }
        },
        dismissButton = { TextButton(onClick = onSkip) { Text("Tanpa catatan") } },
    )
}

/**
 * Catatan di halaman depan (seperti Note di HTTP Custom): tampil selama akun yang dipilih punya catatan
 * dari file .nisa. Ketuk untuk membuka/menutup; tertutup menampilkan 4 baris pertama.
 */
@Composable
internal fun NisaProfileNote(guid: String?) {
    val note = remember(guid) { guid?.let { MmkvManager.decodeServerConfig(it)?.note }?.takeIf { it.isNotBlank() } }
    if (note == null) return
    var expanded by remember(guid) { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(NOTE_PANEL.copy(alpha = 0.92f))
            .clickable { expanded = !expanded }
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("CATATAN", color = Color(0xFF00E5FF), fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp)
            Text(if (expanded) "tutup ▴" else "buka ▾", color = Color(0xFF78909C), fontSize = 11.sp)
        }
        Spacer(Modifier.height(4.dp))
        if (expanded) {
            Box(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState())) { NisaHtmlText(note) }
        } else {
            NisaHtmlText(note, maxLines = 4)
        }
    }
}
