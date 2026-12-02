package com.v2ray.ang.util

import android.content.Context
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

/**
 * Auto ping global (semua protokol): selama core jalan, ping berkala lewat SOCKS5 lokal Xray,
 * jadi yang diukur adalah protokol/profil yang sedang aktif. Hasil masuk ke tab LOG.
 * Juga menyalin peringatan/error dari log core (Xray) ke tab LOG.
 * Pengaturan: Pengaturan > Advanced Settings > Auto ping.
 */
object AutoPing {
    const val KEY_ENABLED = "pref_nisa_ping_enabled"
    const val KEY_URL = "pref_nisa_ping_url"
    const val KEY_INTERVAL = "pref_nisa_ping_interval"
    // Bawaan seperti HTTP Custom: www.google.com, balasan 204. Tujuan lain (mis. dns.google) membalas 200.
    private const val DEFAULT_URL = "http://www.google.com/generate_204"
    // Interval dalam milidetik. Pengaturan diisi dalam detik dan boleh desimal (0.1 = 100 ms, minimal 0.1).
    private const val DEFAULT_INTERVAL_MS = 1000L
    private const val MIN_INTERVAL_MS = 100L
    private const val MAX_INTERVAL_MS = 3_600_000L
    // Interval bila hanya mode pesawat otomatis yang aktif (Auto ping mati), supaya tidak boros data
    private const val RECOVERY_ONLY_INTERVAL_MS = 5000L
    // SlowDNS: tiap permintaan butuh beberapa detik, ping rapat hanya membebani tunnel
    private const val SLOWDNS_MIN_INTERVAL_MS = 1000L
    // Ping gagal berturut-turut dihitung per waktu (sekitar 3 detik), bukan per jumlah, supaya interval rapat
    // tidak memicu restart dnstt / mode pesawat dalam sepersekian detik
    private const val FAIL_WINDOW_MS = 3000L

    @Volatile
    private var generation = 0
    @Volatile
    private var appContext: Context? = null
    private var logcatProcess: Process? = null

    // NISA_CORE_ERR_V1: penyebab asli kegagalan dari log core, untuk toast tes koneksi
    @Volatile
    private var lastCoreError: String = ""
    @Volatile
    private var lastCoreErrorAt: Long = 0L

    /** Baris [Error] terakhir dari core (maks 30 detik lalu). Null jika tidak ada / log core disembunyikan. */
    fun recentCoreError(): String? =
        if (lastCoreError.isNotEmpty() && System.currentTimeMillis() - lastCoreErrorAt < 30_000) lastCoreError else null

    @Synchronized
    fun start(context: Context, hideCoreLog: Boolean = false) {
        TunnelLog.init(context)
        appContext = context.applicationContext
        generation++
        val gen = generation
        // Akun terkunci: log core bisa memuat alamat server, jadi tidak disalin ke tab LOG
        if (hideCoreLog) {
            try { logcatProcess?.destroy() } catch (_: Exception) { }
            logcatProcess = null
        } else {
            startMirror()
        }
        thread(isDaemon = true, name = "auto-ping") { loop(gen) }
    }

    @Volatile
    private var verifyGen = 0

    // Log detail menyala: baris [Info] core yang menyangkut kegagalan juga disalin ke tab LOG
    private val infoWords = Regex("(?i)(fail|error|closed|reject|refus|reset|timeout|eof|handshake|certificate|websocket|bad status|invalid|context)")

    /**
     * Verifikasi koneksi: "Tersambung" hanya dicatat kalau ping lewat tunnel benar-benar berhasil.
     * Kalau gagal semua percobaan, log menyatakan terhubung ke server tapi internet tidak lewat.
     * Berjalan walau Auto ping dimatikan; tidak ikut generasi start/stop supaya aman dipanggil dari SSH.
     */
    fun verify() {
        val g = ++verifyGen
        thread(isDaemon = true, name = "nisa-verify") {
            if (!pause(1500)) return@thread
            // Tunnel SlowDNS lambat (tiap permintaan butuh beberapa detik): beri percobaan dan jeda lebih longgar
            val tries = if (SlowDnsManager.isActive()) 6 else 4
            val gap = if (SlowDnsManager.isActive()) 6000L else 3000L
            repeat(tries) { i ->
                if (g != verifyGen) return@thread
                if (ping(currentUrl())) {
                    TunnelLog.add("Tersambung")
                    return@thread
                }
                if (i < tries - 1 && !pause(gap)) return@thread
            }
            if (g == verifyGen) {
                TunnelLog.add("Terhubung ke server, tapi internet tidak lewat tunnel (tes gagal $tries kali)")
            }
        }
    }

    @Synchronized
    fun stop() {
        verifyGen++
        generation++
        try { logcatProcess?.destroy() } catch (_: Exception) { }
        logcatProcess = null
    }

    /** Satu kali ping lewat SOCKS lokal Xray (dipakai ServerProbe), hasil masuk ke tab LOG. */
    fun testOnce(url: String): Boolean = ping(url)

    /** URL tujuan ping yang dipilih pengguna (kosong = bawaan). */
    fun currentUrl(): String =
        MmkvManager.decodeSettingsString(KEY_URL, DEFAULT_URL)?.trim().orEmpty().ifEmpty { DEFAULT_URL }
            .let { if (it.contains("gstatic", true)) DEFAULT_URL else it }

    /** Interval ping dalam milidetik dari pengaturan (detik, boleh desimal; koma dibaca sebagai titik). */
    private fun currentIntervalMs(): Long {
        val sec = MmkvManager.decodeSettingsString(KEY_INTERVAL, "")?.trim()?.replace(',', '.')?.toDoubleOrNull()
        val ms = if (sec != null && sec > 0.0) Math.round(sec * 1000.0) else DEFAULT_INTERVAL_MS
        return ms.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
    }

    private fun failLimit(intervalMs: Long): Int =
        maxOf(3, ((FAIL_WINDOW_MS + intervalMs - 1) / intervalMs).toInt())

    // Log ping dibatasi 1 baris per detik bila interval di bawah 1 detik, supaya tab LOG dan berkas log tidak banjir
    @Volatile
    private var plogAt = 0L

    private fun plog(msg: String) {
        if (currentIntervalMs() >= 1000L) {
            TunnelLog.add(msg)
            return
        }
        val now = System.currentTimeMillis()
        if (now - plogAt >= 1000L) {
            plogAt = now
            TunnelLog.add(msg)
        }
    }

    private fun hostOf(url: String): String = try { URL(url).host } catch (_: Exception) { url }

    private fun shortReason(e: Exception): String = when (e) {
        is java.net.SocketTimeoutException -> "timeout"
        is javax.net.ssl.SSLException -> "TLS gagal" + (e.message?.let { ": " + it.take(60) } ?: "")
        else -> (e.message ?: e.javaClass.simpleName).take(80)
    }

    private fun pause(ms: Long): Boolean =
        try { Thread.sleep(ms); true } catch (_: InterruptedException) { false }

    private fun loop(gen: Int) {
        var fails = 0
        var dnsRestarted = false
        var wasEnabled = false
        var lastUrl = ""
        var lastInterval = -1L
        if (!pause(2000)) return
        while (gen == generation) {
            // Mode pesawat otomatis butuh ping walau Auto ping dimatikan (log ping ikut tampil)
            val pingOn = MmkvManager.decodeSettingsBool(KEY_ENABLED, false)
            if (!pingOn && !AirplaneRecovery.isEnabled()) {
                wasEnabled = false
                if (!pause(3000)) return
                continue
            }
            val url = currentUrl()
            var interval = if (pingOn) currentIntervalMs() else maxOf(currentIntervalMs(), RECOVERY_ONLY_INTERVAL_MS)
            if (SlowDnsManager.isActive()) interval = maxOf(interval, SLOWDNS_MIN_INTERVAL_MS)
            val limit = failLimit(interval)
            if (!wasEnabled || url != lastUrl || interval != lastInterval) {
                TunnelLog.detail("Ping ke ${hostOf(url)} tiap ${interval}ms")
                wasEnabled = true
                lastUrl = url
                lastInterval = interval
                fails = 0
            }
            if (ping(url)) {
                fails = 0
                dnsRestarted = false
                AirplaneRecovery.onHealthy()
            } else {
                fails++
            }
            if (fails == limit) TunnelLog.add("Ping gagal $limit kali berturut-turut, koneksi mungkin terputus")
            // Selama pemulihan mode pesawat berjalan, restart dnstt diatur oleh AirplaneRecovery
            if (fails >= limit && !AirplaneRecovery.isBusy()) {
                if (SlowDnsManager.restartStale()) {
                    // Tahap 1 (SlowDNS): dnstt sudah dimulai ulang, beri kesempatan sebelum mode pesawat
                    fails = 0
                    dnsRestarted = true
                } else if (AirplaneRecovery.isEnabled() && !AirplaneRecovery.isBusyOrGivenUp() &&
                    (!SlowDnsManager.isActive() || dnsRestarted)
                ) {
                    // Tahap 2: Trojan langsung ke sini; SlowDNS setelah dnstt dimulai ulang tapi masih macet
                    appContext?.let { AirplaneRecovery.start(it) { testOnce(currentUrl()) } }
                    fails = 0
                }
            }
            // Tunggu per 100 ms (maks) supaya perubahan tujuan/interval di pengaturan langsung berlaku
            val started = System.currentTimeMillis()
            while (System.currentTimeMillis() - started < interval && gen == generation) {
                val left = interval - (System.currentTimeMillis() - started)
                if (!pause(minOf(100L, maxOf(left, 1L)))) return
                if (MmkvManager.decodeSettingsBool(KEY_ENABLED, false) != pingOn || currentUrl() != url) break
            }
        }
    }

    private fun readN(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) throw java.io.EOFException("koneksi ditutup")
            off += r
        }
        return buf
    }

    /** GET lewat SOCKS5 lokal Xray (mendukung tanpa auth dan user/pass). */
    private fun ping(rawUrl: String): Boolean {
        var socks: Socket? = null
        // Lewat SlowDNS: TLS butuh banyak bolak-balik (tiap kali beberapa detik), jadi ping memakai HTTP biasa
        // dan batas baca diperpanjang. Balasan 301/302 dari http://dns.google tetap dihitung berhasil.
        val slow = SlowDnsManager.isActive()
        val urlStr = if (slow && rawUrl.startsWith("https://", ignoreCase = true)) "http://" + rawUrl.substring(8) else rawUrl
        val readTimeout = if (slow) 40_000 else 10_000
        return try {
            val u = URL(urlStr)
            val host = u.host
            val https = u.protocol.equals("https", ignoreCase = true)
            val port = if (u.port > 0) u.port else if (https) 443 else 80
            val path = if (u.file.isNullOrEmpty()) "/" else u.file

            val t0 = System.nanoTime()
            val s = Socket()
            socks = s
            s.connect(InetSocketAddress("127.0.0.1", SettingsManager.getSocksPort()), 5000)
            s.soTimeout = readTimeout
            val input = s.getInputStream()
            val output = s.getOutputStream()

            val user = SettingsManager.getSocksUsername()
            val pass = SettingsManager.getSocksPassword()
            val useAuth = user != null && pass != null
            output.write(if (useAuth) byteArrayOf(5, 2, 0, 2) else byteArrayOf(5, 1, 0))
            output.flush()
            val greeting = readN(input, 2)
            if (greeting[0].toInt() != 5) error("balasan SOCKS tidak valid")
            when (greeting[1].toInt()) {
                0 -> {}
                2 -> {
                    if (!useAuth) error("SOCKS minta autentikasi")
                    val ub = user!!.toByteArray()
                    val pb = pass!!.toByteArray()
                    output.write(byteArrayOf(1, ub.size.toByte()) + ub + byteArrayOf(pb.size.toByte()) + pb)
                    output.flush()
                    if (readN(input, 2)[1].toInt() != 0) error("autentikasi SOCKS ditolak")
                }
                else -> error("metode SOCKS tidak didukung")
            }

            val hb = host.toByteArray()
            output.write(
                byteArrayOf(5, 1, 0, 3, hb.size.toByte()) + hb +
                    byteArrayOf((port shr 8).toByte(), port.toByte())
            )
            output.flush()
            val head = readN(input, 4)
            if (head[1].toInt() != 0) error("CONNECT ditolak (kode ${head[1].toInt()})")
            val skip = when (head[3].toInt()) {
                1 -> 6
                4 -> 18
                3 -> (readN(input, 1)[0].toInt() and 0xFF) + 2
                else -> 6
            }
            readN(input, skip)

            var conn: Socket = s
            if (https) {
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(s, host, port, true) as SSLSocket
                ssl.soTimeout = readTimeout
                ssl.startHandshake()
                conn = ssl
            }
            conn.getOutputStream().write(
                "GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: NISA-ping\r\nConnection: close\r\n\r\n".toByteArray()
            )
            conn.getOutputStream().flush()
            val status = conn.getInputStream().bufferedReader().readLine().orEmpty()
            if (!status.startsWith("HTTP/")) {
                TunnelLog.add("Ping gagal (tunnel tidak membalas)")
                return false
            }
            val ms = (System.nanoTime() - t0) / 1_000_000
            val code = status.split(" ").getOrNull(1) ?: "?"
            val ok = (code.toIntOrNull() ?: 0) in 200..399
            // Format seperti HTTP Custom: "Ping 204 OK (55ms)"
            TunnelLog.add(if (ok) "Ping $code OK (${ms}ms)" else "Ping $code (${ms}ms)")
            ok
        } catch (e: Exception) {
            TunnelLog.add("Ping gagal (${shortReason(e)})")
            false
        } finally {
            try { socks?.close() } catch (_: Exception) { }
        }
    }

    /** Menyalin baris [Warning]/[Error] dari log core (tag GoLog) ke tab LOG. */
    private fun startMirror() {
        try { logcatProcess?.destroy() } catch (_: Exception) { }
        try {
            val p = ProcessBuilder("logcat", "-v", "brief", "-T", "1", "GoLog:I", "*:S")
                .redirectErrorStream(true).start()
            logcatProcess = p
            thread(isDaemon = true, name = "core-log-mirror") {
                var last = ""
                var lastAt = 0L
                var lastDnsAt = 0L
                try {
                    p.inputStream.bufferedReader().forEachLine { raw ->
                        val w = raw.indexOf("[Warning]")
                        val e = raw.indexOf("[Error]")
                        val inf = if (TunnelLog.isDetail()) raw.indexOf("[Info]") else -1
                        val infoHit = inf >= 0 && infoWords.containsMatchIn(raw)
                        val i = if (w >= 0) w else if (e >= 0) e else if (infoHit) inf else -1
                        if (i >= 0) {
                            val msg = raw.substring(i).take(220)
                            val now = System.currentTimeMillis()
                            // Kegagalan DNS lewat tunnel muncul puluhan kali per detik: ringkas jadi satu baris per menit
                            if (!TunnelLog.isDetail() && msg.contains("app/dns")) {
                                if (now - lastDnsAt > 60_000) {
                                    lastDnsAt = now
                                    TunnelLog.add("DNS: gagal lewat tunnel (aktifkan Log detail untuk rincian)")
                                }
                                return@forEachLine
                            }
                            if (e >= 0) {
                                lastCoreError = msg.substringAfterLast(" > ").take(160)
                                lastCoreErrorAt = now
                            }
                            if (msg != last || now - lastAt > 5000) {
                                last = msg
                                lastAt = now
                                TunnelLog.add("Core $msg")
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            TunnelLog.add("Core: gagal membaca log core: ${e.message}")
        }
    }
}
