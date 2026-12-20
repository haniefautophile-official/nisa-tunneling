package com.v2ray.ang.handler

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Catatan HTML pada file .nisa (NISA_NOTE_V1). Dibuat saat "Bagikan file", tidak ikut pada link/QR.
 * Setelah impor berhasil, catatan ditaruh di [pending] dan ditampilkan sekali oleh MainActivity.
 */
object NisaNote {
    const val MAX_LEN = 4000

    /** Catatan dari impor terakhir yang belum ditampilkan; null = tidak ada. */
    val pending = MutableStateFlow<String?>(null)

    private val BLOCK = Regex(
        "<\\s*(script|style|iframe|object|embed)\\b[^>]*>.*?<\\s*/\\s*\\1\\s*>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val SINGLE = Regex(
        "<\\s*/?\\s*(script|style|iframe|object|embed|img|link|meta)\\b[^>]*>",
        RegexOption.IGNORE_CASE,
    )
    private val BAD_HREF = Regex(
        "href\\s*=\\s*([\"'])\\s*(?!https?:|mailto:|tel:)[^\"']*\\1",
        RegexOption.IGNORE_CASE,
    )

    /** Rapikan catatan sebelum disimpan ke file. */
    fun clean(note: String?): String = note.orEmpty().trim().take(MAX_LEN)

    /** HTML aman untuk ditampilkan: tanpa script/style/gambar/frame, tautan hanya http(s), mailto, tel. Baris baru jadi <br>. */
    fun render(html: String): String = html.take(MAX_LEN * 2)
        .replace(BLOCK, "")
        .replace(SINGLE, "")
        .replace(BAD_HREF, "href=\"#\"")
        .replace("\r\n", "\n")
        .replace("\n", "<br>")
}
