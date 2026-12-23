package com.v2ray.ang.util

import android.os.SystemClock

/**
 * Pengukur baseline SlowDNS. Murni berbasis kejadian: tanpa timer, polling, atau wake lock.
 * Semua hasil masuk Log dengan awalan "METRIK".
 */
object NisaMetrics {
    private val mtuRe = Regex("""effective MTU (\d+)""")
    private var startedAt = 0L
    private var tunnelReadyMs = -1L
    private var socksReadyMs = -1L
    private var mtu = -1
    private var drops = 0
    private var failedAttempts = 0
    private var restarts = 0

    private fun elapsed() = SystemClock.elapsedRealtime() - startedAt

    @Synchronized
    fun onStart() {
        startedAt = SystemClock.elapsedRealtime()
        tunnelReadyMs = -1L
        socksReadyMs = -1L
        mtu = -1
        drops = 0
        failedAttempts = 0
        restarts = 0
    }

    /** Baris mentah keluaran klien vaydns. */
    @Synchronized
    fun onClientLine(line: String) {
        if (startedAt == 0L) return
        mtuRe.find(line)?.let {
            val v = it.groupValues[1].toInt()
            if (v != mtu) {
                mtu = v
                TunnelLog.add("METRIK mtu=$v")
            }
        }
        if (tunnelReadyMs < 0 && line.contains("session ") && line.contains(" ready")) {
            tunnelReadyMs = elapsed()
            TunnelLog.add("METRIK tunnel_siap_ms=$tunnelReadyMs")
        }
        if (line.contains("closed, reconnecting")) onDrop("sesi putus")
        if (line.contains("session creation failed")) failedAttempts++
    }

    /** SOCKS5 lokal helper SSH sudah siap dipakai. */
    @Synchronized
    fun onSocksReady() {
        if (startedAt == 0L || socksReadyMs >= 0) return
        socksReadyMs = elapsed()
        TunnelLog.add("METRIK socks_siap_ms=$socksReadyMs")
    }

    @Synchronized
    fun onDrop(reason: String) {
        if (startedAt == 0L) return
        drops++
        TunnelLog.add("METRIK putus ($reason) " + summaryLocked())
    }

    @Synchronized
    fun onRestart() {
        if (startedAt != 0L) restarts++
    }

    @Synchronized
    fun onStop() {
        if (startedAt == 0L) return
        TunnelLog.add("METRIK akhir " + summaryLocked())
        startedAt = 0L
    }

    private fun summaryLocked(): String {
        val ms = elapsed().coerceAtLeast(1L)
        val per10 = String.format(java.util.Locale.US, "%.2f", drops * 600_000.0 / ms)
        return "durasi_s=${ms / 1000} putus=$drops putus_per_10mnt=$per10 gagal_sambung=$failedAttempts " +
            "restart=$restarts mtu=$mtu tunnel_siap_ms=$tunnelReadyMs socks_siap_ms=$socksReadyMs"
    }
}
