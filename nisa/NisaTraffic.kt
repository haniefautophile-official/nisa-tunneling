package com.v2ray.ang.util

import android.content.Context
import android.content.Intent

/**
 * Jembatan data kecepatan trafik: service (NotificationManager) -> layar utama.
 * Pakai broadcast eksplisit ke paket sendiri, jadi aman walau service dan UI
 * berjalan di proses berbeda.
 */
object NisaTraffic {
    const val ACTION = "com.v2ray.ang.NISA_SPEED"
    const val EXTRA_UP = "nisa_up"
    const val EXTRA_DOWN = "nisa_down"

    /** Statistik trafik Xray selalu menyala (dulu mengikuti pengaturan "kecepatan"). */
    val SPEED_ON: Boolean? = true

    /**
     * NISA_TRAFFIC_GATE: ambang trafik "sedang ada transfer" (byte/dtk, naik + turun). Harus di atas trafik ping
     * sendiri (ping 100 ms kira-kira beberapa KB/dtk) supaya ping tidak dianggap transfer. Perlu diukur di perangkat.
     */
    const val ACTIVE_BYTES_PER_SEC = 8192.0
    const val ACTIVE_WINDOW_MS = 10_000L

    /** Waktu terakhir trafik di atas ambang tercatat (0 = belum pernah). Ditulis publish(), dibaca watchdog. */
    @Volatile
    var lastTrafficAt: Long = 0L
        private set

    /** True bila ada data mengalir dalam [ACTIVE_WINDOW_MS] terakhir. */
    fun recentlyActive(): Boolean {
        val t = lastTrafficAt
        return t != 0L && System.currentTimeMillis() - t < ACTIVE_WINDOW_MS
    }

    /** Kecepatan dalam byte per detik. */
    fun publish(context: Context?, up: Double, down: Double) {
        if (up + down >= ACTIVE_BYTES_PER_SEC) lastTrafficAt = System.currentTimeMillis()
        val c = context ?: return
        try {
            c.sendBroadcast(
                Intent(ACTION)
                    .setPackage(c.packageName)
                    .putExtra(EXTRA_UP, up)
                    .putExtra(EXTRA_DOWN, down)
            )
        } catch (_: Exception) {
            // grafik hanya pelengkap, jangan sampai mengganggu service
        }
    }
}
