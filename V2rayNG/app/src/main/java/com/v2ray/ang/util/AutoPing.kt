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
    private const val DEFAULT_INTERVAL = 1
    // NISA_PERF_V2: ping berkala bawaan 2 dtk (dulu 0,1 dtk = 10 permintaan/dtk, membuat CPU dan radio terus aktif).
    // Begitu ada ping gagal/lambat, ping dipercepat sementara (BURST_MS) supaya pemulihan tetap cepat.
    private const val DEFAULT_INTERVAL_MS = 2_000
    private const val SLOW_PING_MS = 1_500L
    private const val BURST_MS = 500
    private const val BURST_COUNT = 6
    // SlowDNS: bila ping gagal terus selama ini, mode pesawat tetap dijalankan walau tahap restart dnstt
    // tidak pernah sempat jalan (dnstt yang terus relaunch membuat masa tenggang 60 detik tak pernah habis).
    private const val SLOWDNS_STUCK_MS = 75_000L
    // NISA_FAST_FAIL: batas tunggu satu ping lewat SlowDNS (dulu 40 dtk, ditambah coba ulang jadi bisa 80 dtk)
    private const val SLOWDNS_READ_TIMEOUT = 8_000
    // NISA_FAST_FAIL: SlowDNS dipulihkan setelah 2 kali gagal berturut-turut, protokol lain tetap 3
    private fun failLimit(): Int = if (SlowDnsManager.isActive()) 2 else 3
    // NISA_RESTART_GRACE: setelah dnstt dimulai ulang, ping gagal tidak dihitung selama ini supaya dnstt baru
    // sempat jabat tangan dan login, tidak langsung dilanjutkan ke mode pesawat
    private const val RESTART_GRACE_MS = 30_000L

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
                if (pingKeep(currentUrl())) { // NISA_SINGLE_FLIGHT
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
        closeKeep()
        try { logcatProcess?.destroy() } catch (_: Exception) { }
        logcatProcess = null
    }

    /** Satu kali ping lewat SOCKS lokal Xray (dipakai ServerProbe), hasil masuk ke tab LOG. */
    fun testOnce(url: String): Boolean = pingKeep(url) // NISA_SINGLE_FLIGHT: satu ping saja di seluruh aplikasi (keepLock)

    /** URL tujuan ping yang dipilih pengguna (kosong = bawaan). */
    fun currentUrl(): String =
        MmkvManager.decodeSettingsString(KEY_URL, DEFAULT_URL)?.trim().orEmpty().ifEmpty { DEFAULT_URL }
            .let { if (it.contains("gstatic", true)) DEFAULT_URL else it }

    // NISA_PERF_V1: hasil dalam milidetik. Kolom pengguna dalam detik, boleh desimal ("0.5" atau "0,5");
    // kosong/tidak valid = 2 dtk (NISA_PERF_V2), semua protokol. Rentang 0,1..3600 dtk.
    private fun currentInterval(): Int =
        MmkvManager.decodeSettingsString(KEY_INTERVAL, "")?.trim()?.replace(',', '.')?.toDoubleOrNull()
            ?.takeIf { !it.isNaN() }?.coerceIn(0.1, 3600.0)?.let { (it * 1000).toInt() } ?: DEFAULT_INTERVAL_MS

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
        var failStart = 0L
        var graceUntil = 0L
        var wasEnabled = false
        var lastUrl = ""
        var lastInterval = -1
        var burst = 0 // NISA_PERF_V2
        if (!pause(2000)) return
        while (gen == generation) {
            if (!MmkvManager.decodeSettingsBool(KEY_ENABLED, false)) {
                wasEnabled = false
                if (!pause(3000)) return
                continue
            }
            val url = currentUrl()
            val interval = currentInterval()
            if (!wasEnabled || url != lastUrl || interval != lastInterval) {
                TunnelLog.detail("Ping ke ${hostOf(url)} tiap ${interval} ms")
                wasEnabled = true
                lastUrl = url
                lastInterval = interval
                fails = 0
                failStart = 0L
            }
            if (pingKeep(url)) { // NISA_PING_KEEP
                burst = if (lastPingMs >= SLOW_PING_MS) BURST_COUNT else maxOf(0, burst - 1) // NISA_PERF_V2
                fails = 0
                dnsRestarted = false
                failStart = 0L
                AirplaneRecovery.onHealthy()
            } else if (System.currentTimeMillis() < graceUntil) {
                // NISA_RESTART_GRACE: dnstt baru dimulai ulang, gagal di masa ini belum dihitung
            } else {
                burst = BURST_COUNT // NISA_PERF_V2
                fails++
                if (failStart == 0L) failStart = System.currentTimeMillis()
            }
            val limit = failLimit()
            if (fails == limit) TunnelLog.add("Ping gagal $limit kali berturut-turut, koneksi mungkin terputus")
            // Selama pemulihan mode pesawat berjalan, restart dnstt diatur oleh AirplaneRecovery
            if (fails >= limit && !AirplaneRecovery.isBusy()) {
                if (SlowDnsManager.restartStale()) {
                    // Tahap 1 (SlowDNS): dnstt sudah dimulai ulang, beri kesempatan sebelum mode pesawat
                    fails = 0
                    dnsRestarted = true
                    graceUntil = System.currentTimeMillis() + RESTART_GRACE_MS
                } else if (AirplaneRecovery.isEnabled() && !AirplaneRecovery.isBusyOrGivenUp() &&
                    !NisaTraffic.recentlyActive() && !SlowDnsManager.restartInProgress && // NISA_TRAFFIC_GATE: restart ditolak karena transfer aktif / restart berjalan; jangan naik ke mode pesawat
                    (!SlowDnsManager.isActive() || dnsRestarted ||
                        System.currentTimeMillis() - failStart >= SLOWDNS_STUCK_MS)
                ) {
                    // Tahap 2: Trojan langsung ke sini; SlowDNS setelah dnstt dimulai ulang tapi masih macet
                    appContext?.let { AirplaneRecovery.start(it) { testOnce(currentUrl()) } }
                    fails = 0
                }
            }
            // Tunggu per detik supaya perubahan tujuan/interval di pengaturan langsung berlaku
            // NISA_PERF_V1: interval dalam milidetik, dicek tiap 100 ms
            var waited = 0
            val waitMs = if (burst > 0) minOf(interval, BURST_MS) else interval // NISA_PERF_V2
            while (waited < waitMs && gen == generation) {
                val step = minOf(100, waitMs - waited)
                if (!pause(step.toLong())) return
                waited += step
                if (!MmkvManager.decodeSettingsBool(KEY_ENABLED, false) || currentUrl() != url) break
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
        val readTimeout = if (slow) SLOWDNS_READ_TIMEOUT else 10_000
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

    // NISA_PING_KEEP: ping berkala memakai satu koneksi SOCKS/HTTP yang tetap terbuka lewat tunnel.
    // Sebelumnya tiap ping membuka koneksi baru (SOCKS + TCP + buka kanal SSH) jadi angkanya 2-3x lipat RTT sebenarnya.
    // Sekarang hanya ping pertama (atau sesudah koneksi putus) yang menyertakan waktu membuka koneksi.
    private val keepLock = Any()
    @Volatile
    private var lastOkLogAt = 0L // NISA_PERF_V1
    @Volatile
    private var lastPingMs = 0L // NISA_PERF_V2: lama ping sukses terakhir (ms)
    @Volatile
    private var keepSock: Socket? = null
    @Volatile
    private var keepKey = ""

    private fun closeKeep() {
        try { keepSock?.close() } catch (_: Exception) { }
        keepSock = null
        keepKey = ""
    }

    private fun openConn(host: String, port: Int, https: Boolean, readTimeout: Int): Socket {
        val s = Socket()
        try {
            s.tcpNoDelay = true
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
            output.write(byteArrayOf(5, 1, 0, 3, hb.size.toByte()) + hb + byteArrayOf((port shr 8).toByte(), port.toByte()))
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
            if (https) {
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(s, host, port, true) as SSLSocket
                ssl.soTimeout = readTimeout
                ssl.startHandshake()
                return ssl
            }
            return s
        } catch (e: Exception) {
            try { s.close() } catch (_: Exception) { }
            throw e
        }
    }

    private fun readHeaders(input: InputStream): String {
        val sb = StringBuilder()
        while (sb.length < 8192) {
            val b = input.read()
            if (b < 0) throw java.io.EOFException("koneksi ditutup")
            sb.append(b.toChar())
            if (sb.length >= 4 && sb.endsWith("\r\n\r\n")) return sb.toString()
        }
        throw java.io.IOException("header terlalu panjang")
    }

    /** Ping lewat koneksi yang dipertahankan. Jika koneksi lama sudah mati, otomatis coba sekali lagi dengan koneksi baru. */
    private fun pingKeep(rawUrl: String): Boolean = synchronized(keepLock) {
        val slow = SlowDnsManager.isActive()
        val urlStr = if (slow && rawUrl.startsWith("https://", ignoreCase = true)) "http://" + rawUrl.substring(8) else rawUrl
        val readTimeout = if (slow) SLOWDNS_READ_TIMEOUT else 10_000
        val u = try { URL(urlStr) } catch (e: Exception) {
            TunnelLog.add("Ping gagal (${shortReason(e)})")
            return@synchronized false
        }
        val host = u.host
        val https = u.protocol.equals("https", ignoreCase = true)
        val port = if (u.port > 0) u.port else if (https) 443 else 80
        val path = if (u.file.isNullOrEmpty()) "/" else u.file
        val key = "$host:$port:$https"
        var attempt = 0
        while (attempt < 2) {
            attempt++
            var fresh = true
            try {
                val t0 = System.nanoTime()
                var conn = keepSock
                if (conn != null && keepKey == key && !conn.isClosed) {
                    fresh = false
                } else {
                    closeKeep()
                    conn = openConn(host, port, https, readTimeout)
                    keepSock = conn
                    keepKey = key
                }
                conn.soTimeout = readTimeout
                val out = conn.getOutputStream()
                out.write("GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: NISA-ping\r\nConnection: keep-alive\r\n\r\n".toByteArray())
                out.flush()
                val input = conn.getInputStream()
                val hdr = readHeaders(input)
                val ms = (System.nanoTime() - t0) / 1_000_000
                val status = hdr.substringBefore("\r\n")
                if (!status.startsWith("HTTP/")) {
                    TunnelLog.add("Ping gagal (tunnel tidak membalas)")
                    closeKeep()
                    return@synchronized false
                }
                val code = status.split(" ").getOrNull(1) ?: "?"
                val lower = hdr.lowercase()
                // Habiskan isi balasan supaya koneksi bisa dipakai lagi; kalau tidak bisa, tutup saja
                var reusable = !lower.contains("connection: close")
                val codeInt = code.toIntOrNull() ?: 0
                if (codeInt != 204 && codeInt != 304) {
                    val cl = Regex("content-length:\\s*(\\d+)").find(lower)?.groupValues?.get(1)?.toLongOrNull()
                    if (cl != null && cl <= 65536) {
                        var left = cl
                        val buf = ByteArray(1024)
                        while (left > 0) {
                            val r = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                            if (r < 0) { reusable = false; break }
                            left -= r
                        }
                    } else {
                        reusable = false
                    }
                }
                if (!reusable) closeKeep()
                val ok = codeInt in 200..399
                lastPingMs = ms
                // NISA_PERF_V1: tulis ke berkas log paling sering sekali per 1 dtk bila OK; yang gagal selalu dicatat
                val nowMs = System.currentTimeMillis()
                if (!ok) lastOkLogAt = 0L
                if (!ok || ms >= SLOW_PING_MS || nowMs - lastOkLogAt >= 1_000L || TunnelLog.isDetail()) {
                    if (ok) lastOkLogAt = nowMs
                    TunnelLog.add(if (ok) "Ping $code OK (${ms}ms)" else "Ping $code (${ms}ms)")
                }
                return@synchronized ok
            } catch (e: Exception) {
                closeKeep()
                // Koneksi lama biasanya ditutup server saat diam: ulangi sekali dengan koneksi baru, belum dihitung gagal.
                // NISA_FAST_FAIL: timeout berarti jalur macet, bukan koneksi basi, jadi langsung dihitung gagal.
                if (!fresh && attempt < 2 && e !is java.net.SocketTimeoutException) continue
                TunnelLog.add("Ping gagal (${shortReason(e)})")
                return@synchronized false
            }
        }
        false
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
