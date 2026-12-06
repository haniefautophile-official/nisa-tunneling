package com.v2ray.ang.util

import android.content.Context
import android.util.Log
import com.v2ray.ang.handler.MmkvManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Log tunnel (SSH / SlowDNS / ping) untuk tab LOG di layar utama.
 * Service VPN berjalan di proses ":daemon" sedangkan UI di proses utama, jadi log disimpan
 * di berkas (filesDir/tunnel.log) yang dibaca UI secara berkala, bukan di memori.
 */
object TunnelLog {
    private const val MAX_LINES = 300
    private const val MAX_BYTES = 64 * 1024

    const val KEY_DETAIL = "pref_nisa_log_detail"
    private val problemWords = Regex("(?i)(gagal|fail|error|ditolak|terputus|timeout|refused|denied|berubah)")

    @Volatile
    private var file: File? = null

    // NISA_PERF_V1: formatter dipakai ulang (hanya dipanggil di dalam add() yang @Synchronized) dan ukuran
    // berkas dihitung sendiri, jadi tiap baris log tidak lagi membuat objek baru + stat berkas.
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private var approxBytes = -1L

    /** Penanda perubahan berkas log (waktu ubah, ukuran), supaya UI tidak membaca ulang isi yang sama. */
    fun stamp(): Pair<Long, Long> = try {
        val f = file
        if (f != null) Pair(f.lastModified(), f.length()) else Pair(0L, 0L)
    } catch (_: Exception) {
        Pair(0L, 0L)
    }

    /** True jika pengguna menyalakan "Log detail" (debug). Bawaan: mati, log singkat. */
    fun isDetail(): Boolean = try {
        MmkvManager.decodeSettingsBool(KEY_DETAIL, false)
    } catch (_: Exception) {
        false
    }

    /** Hanya tampil jika Log detail menyala. */
    fun detail(message: String) {
        if (isDetail()) add(message)
    }

    /** Baris dari proses lain (helper SSH, dnstt): tampil bila Log detail menyala atau barisnya menandakan masalah. */
    fun essential(message: String) {
        if (isDetail() || problemWords.containsMatchIn(message)) add(message)
    }

    fun init(context: Context) {
        if (file == null) file = File(context.applicationContext.filesDir, "tunnel.log")
    }

    @Synchronized
    fun add(message: String) {
        Log.i("NisaLog", message)
        val f = file ?: return
        try {
            if (approxBytes < 0) approxBytes = f.length()
            if (approxBytes > MAX_BYTES) {
                // Proses lain ikut menulis berkas ini: pastikan dengan ukuran asli sebelum memangkas
                approxBytes = f.length()
                if (approxBytes > MAX_BYTES) {
                    val tail = readLines().takeLast(100)
                    f.writeText(tail.joinToString("\n") + "\n")
                    approxBytes = f.length()
                }
            }
            val line = "[${timeFmt.format(Date())}] ${message.replace('\n', ' ')}\n"
            f.appendText(line)
            approxBytes += line.length
        } catch (_: Exception) {
        }
    }

    fun readLines(): List<String> = try {
        val f = file
        if (f != null && f.exists()) f.readLines().takeLast(MAX_LINES) else emptyList()
    } catch (_: Exception) {
        emptyList()
    }

    @Synchronized
    fun clear() {
        try {
            file?.writeText("")
            approxBytes = 0L
        } catch (_: Exception) {
        }
    }
}
