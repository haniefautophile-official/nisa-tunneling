package com.v2ray.ang.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkRequest
import android.net.NetworkCapabilities
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.io.File
import kotlin.concurrent.thread

/**
 * Pengelola klien SlowDNS (libdnstt.so = vaydns-client).
 *
 * Klien membuka SOCKS/TCP lokal di 127.0.0.1:SLOW_DNS_LOCAL_PORT; Xray dan helper SSH
 * menyambung ke port itu (lihat CoreOutboundBuilder dan SshManager).
 *
 * Mode wire:
 *  - native VayDNS  (USE_DNSTT_COMPAT = false): -clientid-size NATIVE_CLIENT_ID_SIZE, overhead kecil.
 *  - dnstt compat   (USE_DNSTT_COMPAT = true) : -dnstt-compat, overhead lebih besar.
 * Server HARUS memakai mode dan clientid-size yang sama, kalau tidak jabat tangan gagal total.
 */
object SlowDnsManager {
    /** Port lokal tempat klien dnstt mendengarkan. */
    const val SLOW_DNS_LOCAL_PORT = 10899

    /**
     * true = format dnstt klasik (-dnstt-compat), cocok dengan server dnstt-server di produksi
     * (dnstt-server-null di port 5300). false = format native VayDNS (server: tanpa
     * -dnstt-compat, -clientid-size 2); jangan diaktifkan sebelum server diganti.
     */
    const val USE_DNSTT_COMPAT = true

    /** Harus sama dengan -clientid-size di server. */
    const val NATIVE_CLIENT_ID_SIZE = 2

    private const val DEFAULT_DOH = "https://1.1.1.1/dns-query"

    /** Batas tunggu balasan per query UDP (bawaan klien 500ms; balasan yang telat dibuang). */
    private const val UDP_TIMEOUT = "2s"

    /**
     * Jeda ulang pembuatan sesi setelah jabat tangan gagal. Bawaan klien 1s lalu berlipat dua sampai 30s,
     * ditambah 15s tunggu jabat tangan per percobaan: beberapa kegagalan berturut-turut = mati sekitar 2 menit.
     */
    private const val RECONNECT_MIN = "500ms"
    private const val RECONNECT_MAX = "4s"
    private const val MAX_QNAME = 253
    private const val NATIVE_OVERHEAD = 45
    private const val COMPAT_OVERHEAD = 64
    private const val PUBKEY_FILE = "slowdns_server.pub"

    /** Langkah -max-qname-len otomatis (selain default 0 dan lantai domain). */
    private val QNAME_CANDIDATES = listOf(80, 70)

    // Jabat tangan timeout berulang dalam jendela ini memicu turun satu langkah qname.
    private const val TIMEOUT_WINDOW_MS = 45_000L
    private const val TIMEOUTS_BEFORE_STEP = 3
    // NISA: turun qname otomatis dimatikan. Daftar langkahnya [bawaan, lantai], jadi satu kali "timeout" di jalur lambat
    // langsung melempar qname ke lantai (82) dan nilai itu diingat per jaringan: payload per query anjlok dan tetap rendah.
    private const val QNAME_STEPDOWN = false

    private val tooSmall = Regex("(?i)too small \\(minimum")
    private val timeoutWords = Regex("(?i)(handshake|timed? ?out|timeout)")

    private class Params(
        val context: Context,
        val domain: String,
        val pubkey: String,
        val doh: String,
        val recordType: String,
    ) {
        fun sameAs(o: Params) =
            domain == o.domain && pubkey == o.pubkey && doh == o.doh && recordType == o.recordType
    }

    private val lock = Any()

    // NISA_STOP_CEPAT: > 0 selama ada stop() yang menunggu lock; uji resolver yang sedang jalan langsung dibatalkan
    private val pendingStops = java.util.concurrent.atomic.AtomicInteger()
    private fun cancelled() = pendingStops.get() > 0

    /** Batas tunggu tambahan untuk resolver lain setelah resolver sehat pertama ditemukan. */
    private const val PROBE_GRACE_MS = 2_500L
    @Volatile private var process: Process? = null
    private var params: Params? = null
    private var currentQname = 0
    // true kalau pengguna menetapkan qname=... di kolom DNS: tidak ada turun otomatis.
    private var fixedQname = false
    private var gen = 0

    // Type "Otomatis": langsung memakai tipe server Nexus (PREFERRED_TYPE), tanpa probe.
    private var autoMode = false
    private var autoCandidates: List<String> = emptyList()
    private var autoIndex = 0
    private var currentType = ""
    private val learnedType = HashMap<String, String>()
    private const val AUTO_MAX_CANDIDATES = 4
    private const val AUTO_TIMEOUT_WINDOW_MS = 90_000L

    private fun isAutoType(t: String): Boolean {
        val r = t.trim().lowercase()
        return r.isEmpty() || r == "otomatis" || r == "auto"
    }

    // Disimpan di memori per jaringan: qname yang berhasil dan batas yang ditolak klien (MTU terlalu kecil).
    private val learnedQname = HashMap<String, Int>()
    private val rejectedQname = HashMap<String, Int>()

    // ---------------------------------------------------------------- logika qname (murni, bisa di-test)

    private fun cleanDomain(domain: String) = domain.trim().trimEnd('.')

    /**
     * Batas bawah -max-qname-len supaya klien masih punya MTU yang cukup.
     * Native: domain + 45 + clientid (dns.nisavpn.biz.id, clientid 2 -> 65, clientid 1 -> 64).
     * Compat: domain + 64.
     */
    fun qnameFloor(domain: String, compat: Boolean, clientIdSize: Int = NATIVE_CLIENT_ID_SIZE): Int {
        val len = cleanDomain(domain).length
        return if (compat) len + COMPAT_OVERHEAD else len + NATIVE_OVERHEAD + clientIdSize
    }

    /**
     * Urutan nilai -max-qname-len yang dicoba, dari longgar ke ketat. 0 = bawaan klien (tanpa flag).
     * Nilai di bawah lantai dibuang, lantainya sendiri jadi langkah terakhir.
     * Domain yang terlalu panjang (lantai > 253) hanya punya langkah bawaan.
     */
    fun qnameSteps(domain: String, compat: Boolean, clientIdSize: Int = NATIVE_CLIENT_ID_SIZE): List<Int> {
        val floor = qnameFloor(domain, compat, clientIdSize)
        if (floor > MAX_QNAME) return listOf(0)
        return listOf(0) + QNAME_CANDIDATES.filter { it > floor } + floor
    }

    /**
     * Langkah berikutnya yang lebih ketat dari [current] (0 = bawaan) dan masih di atas [rejected]
     * (nilai yang pernah ditolak klien; 0 = belum ada). Null kalau sudah tidak ada langkah lagi.
     */
    fun nextQname(steps: List<Int>, current: Int, rejected: Int): Int? {
        val cur = if (current == 0) Int.MAX_VALUE else current
        return steps.filter { it != 0 && it < cur && it > rejected }.maxOrNull()
    }

    // ---------------------------------------------------------------- siklus proses

    fun isActive(): Boolean = try {
        process?.isAlive == true
    } catch (_: Exception) {
        false
    }

    fun start(context: Context, domain: String, pubkey: String, doh: String = "", recordType: String = "") {
        val p = Params(context.applicationContext, cleanDomain(domain), pubkey.trim(), doh.trim(), recordType.trim())
        synchronized(lock) {
            val old = params
            if (isActive() && old != null && old.sameAs(p)) return
            stopLocked()
            if (p.domain.isEmpty() || p.pubkey.isEmpty()) {
                TunnelLog.add("SlowDNS: domain atau public key kosong")
                return
            }
            params = p
            NisaMetrics.onStart()
            currentQname = learnedQname[key(p)] ?: 0
            autoMode = isAutoType(p.recordType)
            if (autoMode) startAutoLocked(p) else launchLocked(p)
            if (params != null) registerNetCbLocked(p.context)
        }
    }

    /**
     * Type "Otomatis": langsung jalankan klien dengan tipe server Nexus, tanpa probe dan tanpa fallback tipe.
     */
    private fun startAutoLocked(p: Params) {
        // Otomatis = langsung pakai tipe yang dilayani server Nexus, tanpa probe dan tanpa pindah tipe.
        // Probe sebelumnya menambah jeda beberapa detik dan fallback ke tipe lain hanya membuang waktu
        // karena server tidak melayani tipe itu. Log sengaja tidak menyebut nama tipe.
        autoCandidates = listOf(SlowDnsTypeProbe.PREFERRED_TYPE)
        autoIndex = 0
        currentType = autoCandidates[0]
        launchLocked(p)
    }

    fun stop() {
        NisaMetrics.onStop()
        pendingStops.incrementAndGet()
        try {
            synchronized(lock) { stopLocked() }
        } finally {
            pendingStops.decrementAndGet()
        }
    }

    private fun stopLocked() {
        unregisterNetCbLocked()
        autoDns = false
        gen++
        try {
            process?.destroy()
        } catch (_: Exception) {
        }
        process = null
        params = null
    }

    /** Maksimal resolver bergantian (alamat yang diisi + DNS operator). */
    private const val POOL_MAX = 4

    /**
     * DNS operator dari jaringan aktif non-VPN (IPv4 publik saja). Hanya dari satu jaringan supaya
     * DNS WiFi dan seluler tidak tercampur. Kosong kalau tidak terbaca.
     */
    @Suppress("DEPRECATION")
    private fun operatorDns(context: Context): List<String> = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val nets = cm.allNetworks.mapNotNull { n ->
            val caps = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@mapNotNull null
            val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            Triple(n, validated, cm.getLinkProperties(n))
        }
        val best = nets.sortedByDescending { it.second }.firstOrNull { it.third?.dnsServers?.isNotEmpty() == true }
        best?.third?.dnsServers.orEmpty()
            .filterIsInstance<Inet4Address>()
            .filter { !it.isSiteLocalAddress && !it.isLoopbackAddress && !it.isAnyLocalAddress && !it.isLinkLocalAddress }
            .mapNotNull { it.hostAddress }
            .distinct()
    } catch (_: Exception) {
        emptyList()
    }

    private fun networkKey(context: Context): String = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm.activeNetwork?.toString() ?: "none"
    } catch (_: Exception) {
        "unknown"
    }

    // ---------------------------------------------------------------- uji resolver otomatis

    private const val PROBE_COUNT = 6
    private const val PROBE_GAP_MS = 120L
    private const val PROBE_TIMEOUT_MS = 1500
    private const val PROBE_MIN_OK = 4
    private val probeCache = HashMap<String, List<String>>()

    private class ProbeResult(val addr: String, val replies: Int, val medianMs: Long)

    private fun probeQtype(): Int = when (SlowDnsTypeProbe.PREFERRED_TYPE.lowercase()) {
        "aaaa" -> 28
        "txt" -> 16
        else -> 65
    }

    /** Satu paket query DNS ke "<acak>.<domain>" supaya resolver meneruskannya ke server tunnel. */
    private fun buildProbe(id: Int, domain: String, qtype: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(id shr 8); out.write(id and 0xff)
        out.write(0x01); out.write(0x00) // RD
        out.write(0); out.write(1); out.write(0); out.write(0); out.write(0); out.write(0); out.write(0); out.write(0)
        val label = java.lang.Long.toHexString(java.util.Random().nextLong() and 0xffffffffffL)
        for (l in listOf(label) + domain.split('.').filter { it.isNotEmpty() }) {
            val b = l.toByteArray(Charsets.US_ASCII)
            out.write(b.size.coerceAtMost(63)); out.write(b, 0, b.size.coerceAtMost(63))
        }
        out.write(0)
        out.write(qtype shr 8); out.write(qtype and 0xff)
        out.write(0); out.write(1)
        return out.toByteArray()
    }

    private fun probeOne(addr: String, domain: String, qtype: Int): ProbeResult {
        val rtts = ArrayList<Long>()
        try {
            val host = addr.substringBeforeLast(':')
            val port = addr.substringAfterLast(':').toIntOrNull() ?: 53
            DatagramSocket().use { sock ->
                sock.soTimeout = PROBE_TIMEOUT_MS
                sock.connect(InetSocketAddress(host, port))
                val buf = ByteArray(2048)
                for (i in 0 until PROBE_COUNT) {
                    val id = 0x5000 + i
                    val q = buildProbe(id, domain, qtype)
                    val t0 = System.nanoTime()
                    sock.send(DatagramPacket(q, q.size))
                    try {
                        while (true) {
                            val rp = DatagramPacket(buf, buf.size)
                            sock.receive(rp)
                            val gotId = ((buf[0].toInt() and 0xff) shl 8) or (buf[1].toInt() and 0xff)
                            if (rp.length >= 12 && gotId == id && (buf[2].toInt() and 0x80) != 0 &&
                                (buf[3].toInt() and 0x0f).let { it == 0 || it == 3 } /* NISA_DNS_AUTO: SERVFAIL/REFUSED = gagal */) {
                                rtts += (System.nanoTime() - t0) / 1_000_000L
                                break
                            }
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                    }
                    Thread.sleep(PROBE_GAP_MS)
                }
            }
        } catch (_: Exception) {
        }
        rtts.sort()
        return ProbeResult(addr, rtts.size, if (rtts.isEmpty()) Long.MAX_VALUE else rtts[rtts.size / 2])
    }

    /**
     * Uji tiap resolver kandidat (alamat yang diisi + DNS operator) dengan beberapa query ke domain tunnel,
     * lalu pakai hanya yang membalas lengkap dan tidak jauh lebih lambat dari yang tercepat. Resolver yang
     * menjatuhkan paket (misalnya DNS umum yang diblok operator) dibuang otomatis. Hasil disimpan per jaringan,
     * jadi sambung ulang tidak mengulang uji. Kalau tidak ada yang lolos, pakai alamat yang diisi saja.
     */
    private fun pickHealthyResolvers(
        p: Params, candidates: List<String>, typed: List<String>, fresh: Boolean = false,
        emptyIfNone: Boolean = false, earlyGood: Int = 0, // NISA_RESOLVER_V2
    ): List<String> {
        val cacheKey = key(p) + "|" + candidates.joinToString(",")
        if (!fresh) synchronized(probeCache) { probeCache[cacheKey]?.let { return it } }
        val qtype = probeQtype()
        val results = java.util.Collections.synchronizedList(ArrayList<ProbeResult>())
        val workers = candidates.map { a ->
            thread(isDaemon = true, name = "nisa-slowdns-probe") { results += probeOne(a, p.domain, qtype) }
        }
        val deadline = System.currentTimeMillis() + PROBE_COUNT * (PROBE_TIMEOUT_MS + PROBE_GAP_MS) + 500
        // NISA_PROBE_CEPAT: tidak menunggu resolver mati sampai habis; batal seketika kalau pengguna menekan stop
        var firstGoodAt = 0L
        while (System.currentTimeMillis() < deadline) {
            if (cancelled()) return typed
            val snap = synchronized(results) { results.toList() }
            val goodCount = snap.count { it.replies >= PROBE_MIN_OK }
            if (snap.size >= candidates.size) break
            if (earlyGood > 0 && goodCount >= earlyGood) break
            if (goodCount > 0) {
                if (firstGoodAt == 0L) firstGoodAt = System.currentTimeMillis()
                else if (System.currentTimeMillis() - firstGoodAt >= PROBE_GRACE_MS) break
            }
            try { Thread.sleep(100) } catch (_: InterruptedException) { break }
        }
        val done = synchronized(results) { results.toList() }
        val good = done.filter { it.replies >= PROBE_MIN_OK }.sortedBy { it.medianMs }
        val chosen = if (good.isEmpty()) {
            if (emptyIfNone) emptyList() else typed // NISA_RESOLVER_V2
        } else {
            val best = good.first().medianMs
            good.filter { it.medianMs <= maxOf(best * 3, best + 400) }.map { it.addr }.take(POOL_MAX)
        }
        val summary = candidates.joinToString(" ") { a ->
            val r = done.firstOrNull { it.addr == a }
            if (r == null || r.replies < PROBE_MIN_OK) "${a.removeSuffix(":53")} gagal" else "${a.removeSuffix(":53")} ${r.medianMs}ms"
        }
        TunnelLog.add("SlowDNS: uji resolver: $summary, dipakai ${chosen.size}")
        if (good.isNotEmpty() && chosen.isNotEmpty()) synchronized(probeCache) { probeCache[cacheKey] = chosen }
        return chosen
    }

    private fun key(p: Params) = p.domain + "|" + networkKey(p.context)

    /**
     * Klien Go (libdnstt) di Android tidak punya DNS sistem ("lookup ... on [::1]:53: connection refused"),
     * jadi nama host DoT/DoH diterjemahkan di sini lalu diberikan lewat NISA_DIAL_IP.
     * SNI dan verifikasi sertifikat tetap memakai nama host. Null kalau host kosong, sudah berupa IP, atau gagal.
     */
    private fun resolveDialIp(host: String): String? {
        val h = host.trim().trim('[', ']')
        if (h.isEmpty() || h.all { it.isDigit() || it == '.' || it == ':' }) return null
        return try {
            val ip = java.net.InetAddress.getAllByName(h).firstOrNull { it is Inet4Address }?.hostAddress
            TunnelLog.add("SlowDNS: $h -> ${ip ?: "tidak ada IPv4"}")
            ip
        } catch (e: Exception) {
            TunnelLog.add("SlowDNS: gagal menerjemahkan $h: ${e.message}")
            null
        }
    }

    private fun launchLocked(p: Params) {
        launchedAt = System.currentTimeMillis()
        val binary = File(p.context.applicationInfo.nativeLibraryDir, "libdnstt.so")
        if (!binary.exists()) {
            TunnelLog.add("SlowDNS: gagal, libdnstt.so tidak ditemukan")
            params = null
            return
        }

        val pubFile = File(p.context.filesDir, PUBKEY_FILE)
        try {
            val asPath = File(p.pubkey)
            if (p.pubkey.startsWith("/") && asPath.isFile) {
                asPath.copyTo(pubFile, overwrite = true)
            } else {
                pubFile.writeText(p.pubkey + "\n")
            }
        } catch (e: Exception) {
            TunnelLog.add("SlowDNS: gagal menulis public key: ${e.message}")
            params = null
            return
        }

        val cmd = mutableListOf(binary.absolutePath)
        fixedQname = false
        var qnameOverride: Int? = null
        autoDns = false
        var dialIp: String? = null
        when {
            p.doh.startsWith("http", ignoreCase = true) -> {
                cmd += listOf("-doh", p.doh)
                dialIp = resolveDialIp(try { java.net.URI(p.doh).host.orEmpty() } catch (_: Exception) { "" })
            }
            p.doh.startsWith("tls://", ignoreCase = true) -> {
                val dot = p.doh.substring(6)
                cmd += listOf("-dot", dot)
                dialIp = resolveDialIp(dot.substringBeforeLast(':'))
            }
            else -> {
                // Mode UDP: "alamat[:port]" boleh diikuti "|rps=..,workers=..,timeout=..,shared=1" (lihat SlowDnsUdpOptions).
                val udp = SlowDnsUdpOptions.parse(p.doh, UDP_TIMEOUT)
                udp.warnings.forEach { TunnelLog.add("SlowDNS: $it") }
                // NISA_DNS_AUTO: alamat kosong / "auto" = DNS operator otomatis (opsi setelah '|' tetap berlaku)
                val auto = isAutoAddress(udp.address)
                autoDns = auto
                var resolvers = if (auto) autoResolvers(p) else SlowDnsUdpOptions.resolverList(udp.address)
                // Satu alamat saja + pool aktif: tambahkan DNS operator supaya query bergantian antar resolver.
                if (!auto && resolvers.size == 1 && udp.pool) {
                    val extra = operatorDns(p.context).map { "$it:53" }.filter { it !in resolvers }
                    val candidates = (resolvers + extra).take(POOL_MAX)
                    resolvers = if (candidates.size > 1) pickHealthyResolvers(p, candidates, resolvers) else candidates
                }
                if (resolvers.isEmpty()) {
                    TunnelLog.add("SlowDNS: alamat resolver kosong sebelum '|', pakai DoH bawaan")
                    cmd += listOf("-doh", DEFAULT_DOH)
                } else {
                    cmd += listOf("-udp", resolvers.joinToString(","))
                    cmd += udp.flags
                    qnameOverride = udp.qname
                    TunnelLog.add("SlowDNS UDP: ${resolvers.size} resolver bergantian (${resolvers.joinToString(" ")}) ${udp.summary}")
                }
            }
        }
        if (cancelled()) return // stop ditekan saat persiapan: jangan jalankan dnstt
        cmd += listOf("-domain", p.domain, "-pubkey-file", pubFile.absolutePath)
        cmd += listOf("-listen", "127.0.0.1:$SLOW_DNS_LOCAL_PORT")
        cmd += listOf("-reconnect-min", RECONNECT_MIN, "-reconnect-max", RECONNECT_MAX)
        if (USE_DNSTT_COMPAT) cmd += "-dnstt-compat" else cmd += listOf("-clientid-size", NATIVE_CLIENT_ID_SIZE.toString())
        val rt = if (autoMode) currentType else p.recordType.trim().lowercase()
        if (rt.isNotEmpty() && !isAutoType(rt)) cmd += listOf("-record-type", rt)
        val floor = qnameFloor(p.domain, USE_DNSTT_COMPAT, NATIVE_CLIENT_ID_SIZE)
        if (qnameOverride != null) {
            val q = qnameOverride.coerceIn(floor.coerceAtMost(MAX_QNAME), MAX_QNAME)
            if (q != qnameOverride) TunnelLog.add("SlowDNS: qname $qnameOverride di-clamp ke $q (lantai $floor)")
            fixedQname = true
            currentQname = q
        }
        if (currentQname > 0) cmd += listOf("-max-qname-len", currentQname.toString())

        TunnelLog.detail(
            "SlowDNS: ${p.domain} mode=${if (USE_DNSTT_COMPAT) "compat" else "native"} " +
                "qname=${if (currentQname == 0) "default" else currentQname.toString()} lantai=$floor"
        )

        try {
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            dialIp?.let { pb.environment()["NISA_DIAL_IP"] = it }
            // libdnstt dibangun GOOS=linux, jadi Go tidak tahu folder CA Android -> DoH gagal "x509: unknown authority".
            // Tunjukkan folder CA sistem Android (Android 14+ di /apex, versi lama di /system; yang tidak ada diabaikan).
            pb.environment()["SSL_CERT_DIR"] =
                "/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts"
            val pr = pb.start()
            process = pr
            val myGen = gen
            thread(isDaemon = true, name = "nisa-slowdns-out") { watch(pr, myGen, p) }
        } catch (e: Exception) {
            TunnelLog.add("SlowDNS: gagal menjalankan klien: ${e.message}")
            process = null
            params = null
        }
    }

    // Baris dnstt yang hanya bising: tiap stream (tiap koneksi aplikasi) mencetak "stream ... ready/closed".
    private val dnsttStreamNoise = Regex("""msg="stream \S+ (ready|closed|end|done)""")
    private val dnsttFields = Regex("""level=(\w+) msg="(.*)"\s*$""")
    private val dnsttUnreachable = Regex("(?i)network is unreachable")
    @Volatile private var lastUnreachableLog = 0L

    /**
     * Rapikan satu baris keluaran dnstt untuk tab LOG: buang baris stream, buang cap waktu bawaan dnstt
     * (log sudah punya jam sendiri) dan awalan level info; error jaringan yang berulang tiap detik
     * ("network is unreachable") dicatat paling sering sekali per 15 detik. Null = jangan dicatat.
     */
    private fun tidyDnsttLine(line: String): String? {
        if (dnsttStreamNoise.containsMatchIn(line)) return null
        if (dnsttUnreachable.containsMatchIn(line)) {
            val now = System.currentTimeMillis()
            if (now - lastUnreachableLog < 15_000L) return null
            lastUnreachableLog = now
            return "jaringan HP tidak terjangkau (sendto: network is unreachable), menunggu jaringan kembali"
        }
        val m = dnsttFields.find(line) ?: return line
        val level = m.groupValues[1]
        val msg = m.groupValues[2]
        return if (level == "info") msg else "$level: $msg"
    }

    /** Baca keluaran klien: teruskan ke log, kenali penolakan MTU dan timeout jabat tangan berulang. */
    private fun watch(pr: Process, myGen: Int, p: Params) {
        val startedAt = System.currentTimeMillis()
        var timeouts = 0
        try {
            pr.inputStream.bufferedReader().forEachLine { line ->
                NisaMetrics.onClientLine(line)
                tidyDnsttLine(line)?.let { TunnelLog.essential("dnstt: $it") }
                if (tooSmall.containsMatchIn(line)) {
                    onTooSmall(myGen, p)
                } else if (timeoutWords.containsMatchIn(line) &&
                    System.currentTimeMillis() - startedAt < (if (autoMode) AUTO_TIMEOUT_WINDOW_MS else TIMEOUT_WINDOW_MS)
                ) {
                    timeouts++
                    if (timeouts >= TIMEOUTS_BEFORE_STEP) {
                        timeouts = 0
                        stepDown(myGen, p)
                    }
                }
            }
        } catch (_: Exception) {
        }
        // gen tidak berubah = proses mati sendiri, bukan dihentikan aplikasi.
        if (myGen == gen) NisaMetrics.onDrop("proses mati")
    }

    /** Klien menolak qname sekarang (MTU terlalu kecil): ingat batasnya dan kembali ke bawaan. */
    private fun onTooSmall(myGen: Int, p: Params) {
        synchronized(lock) {
            if (myGen != gen) return
            if (fixedQname) {
                TunnelLog.add("SlowDNS: qname $currentQname ditolak klien (MTU terlalu kecil); naikkan qname atau hapus opsinya")
                return
            }
            val k = key(p)
            rejectedQname[k] = currentQname
            learnedQname.remove(k)
            TunnelLog.add("SlowDNS: qname $currentQname ditolak klien (MTU terlalu kecil), kembali ke bawaan")
            relaunchLocked(p, 0)
        }
    }

    private fun stepDown(myGen: Int, p: Params) {
        synchronized(lock) {
            if (myGen != gen) return
            if (autoMode && autoIndex + 1 < autoCandidates.size) {
                // Type Otomatis: tipe ini tidak berhasil jabat tangan, coba tipe berikutnya.
                autoIndex++
                currentType = autoCandidates[autoIndex]
                learnedType[key(p)] = currentType
                TunnelLog.add("SlowDNS Otomatis: jabat tangan gagal, coba lagi")
                relaunchLocked(p, currentQname)
                return
            }
            if (fixedQname || !QNAME_STEPDOWN) return
            val k = key(p)
            val steps = qnameSteps(p.domain, USE_DNSTT_COMPAT, NATIVE_CLIENT_ID_SIZE)
            val next = nextQname(steps, currentQname, rejectedQname[k] ?: 0) ?: run {
                if (autoMode) {
                    learnedType.remove(k)
                    TunnelLog.add("SlowDNS Otomatis: semua percobaan sudah dilakukan, jabat tangan tetap gagal; cek konfigurasi server")
                }
                return
            }
            learnedQname[k] = next
            if (autoMode && autoCandidates.isNotEmpty()) {
                autoIndex = 0
                currentType = autoCandidates[0]
            }
            TunnelLog.add("SlowDNS: jabat tangan timeout berulang, coba -max-qname-len $next")
            relaunchLocked(p, next)
        }
    }

    @Volatile private var lastWatchdogRestart = 0L

    // NISA_RESTART_COORD: satu penanda restart untuk semua jalur (restartStale, forceRestart, stepDown, onTooSmall,
    // AirplaneRecovery). Diisi di relaunchLocked(), jadi tidak ada jalur yang terlewat.
    private const val RESTART_SETTLE_MS = 5_000L

    /** Waktu relaunch dnstt terakhir (0 = belum pernah). */
    @Volatile
    var lastRestartAt: Long = 0L
        private set

    /** True dari relaunch dnstt sampai [RESTART_SETTLE_MS] sesudahnya: dnstt baru belum boleh dibunuh atau ditimpa. */
    val restartInProgress: Boolean
        get() {
            val t = lastRestartAt
            return t != 0L && System.currentTimeMillis() - t < RESTART_SETTLE_MS
        }

    /** dnstt hidup dan masa restart sudah lewat. */
    fun isReady(): Boolean = isActive() && !restartInProgress

    /** Tunggu sampai [isReady] atau [maxMs] habis. False bila waktu habis atau thread diinterupsi. */
    fun awaitReady(maxMs: Long): Boolean {
        val end = System.currentTimeMillis() + maxMs
        while (System.currentTimeMillis() < end) {
            if (isReady()) return true
            try { Thread.sleep(250) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return false }
        }
        return isReady()
    }
    @Volatile private var launchedAt = 0L

    // NISA_DNS_AUTO: kolom DNS kosong / "auto" = DNS operator dideteksi sendiri dari jaringan aktif (bukan IP tetap).
    // IP DNS operator berubah mengikuti SIM, jaringan, dan wilayah, jadi dideteksi ulang di setiap (re)launch dan
    // setiap kali jaringan berubah. DNS publik hanya dipakai kalau DNS operator tidak ada atau tidak membalas.
    private val AUTO_FALLBACK_DNS = listOf("8.8.8.8:53", "1.1.1.1:53")
    // NISA_RESOLVER_V2: daftar cadangan, hanya diuji kalau DNS operator + 8.8.8.8 + 1.1.1.1 tidak ada yang sehat
    // (mis. DNS operator di lokasi itu mati/dibatasi, atau DNS publik diblok). Semuanya diuji paralel ke domain
    // tunnel; yang tidak membalas dibuang, jadi alamat yang tidak berlaku di suatu operator tidak merusak apa pun.
    private val EXTRA_RESOLVERS = listOf(
        // DNS operator (dari contoh di SlowDnsUdpOptions): Telkomsel dan XL
        "112.215.198.254:53", "202.152.254.65:53", "202.152.254.67:53", "202.152.254.89:53", "202.152.254.91:53",
        // DNS publik
        "8.8.4.4:53", "1.0.0.1:53", "9.9.9.9:53", "149.112.112.112:53", "208.67.222.222:53", "208.67.220.220:53",
        "94.140.14.14:53", "185.228.168.9:53", "64.6.64.6:53", "77.88.8.8:53",
    )
    @Volatile private var autoDns = false
    @Volatile private var autoDnsSig = ""
    private var netCb: ConnectivityManager.NetworkCallback? = null
    private var netCbCtx: Context? = null
    @Volatile private var netEventGen = 0

    private fun isAutoAddress(addr: String): Boolean {
        val a = addr.trim().lowercase()
        return a.isEmpty() || a == "auto" || a == "otomatis"
    }

    private fun autoResolvers(p: Params): List<String> {
        val opRaw = operatorDns(p.context)
        autoDnsSig = opRaw.sorted().joinToString(",")
        val op = opRaw.map { "$it:53" }.take(2)
        if (op.isEmpty()) TunnelLog.add("SlowDNS Otomatis: DNS operator tidak ditemukan, memakai DNS publik")
        // Operator + DNS publik diuji bersama; resolver yang lolos dipakai bergantian. Kalau tidak ada yang lolos,
        // semua kandidat dipakai (lebih baik pelan daripada dnstt tanpa resolver).
        val candidates = (op + AUTO_FALLBACK_DNS).distinct().take(POOL_MAX)
        var chosen = pickHealthyResolvers(p, candidates, candidates, fresh = true, emptyIfNone = true) // NISA_RESOLVER_V2
        if (chosen.isEmpty() && !cancelled()) {
            TunnelLog.add("SlowDNS Otomatis: resolver utama tidak membalas, mencoba daftar cadangan")
            val extra = EXTRA_RESOLVERS.filter { it !in candidates }
            chosen = pickHealthyResolvers(p, extra, candidates, fresh = true, earlyGood = 2)
        }
        TunnelLog.add("SlowDNS Otomatis: dipakai ${chosen.joinToString(" ") { it.removeSuffix(":53") }}")
        return chosen
    }

    private fun registerNetCbLocked(ctx: Context) {
        if (netCb != null) return
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { netChanged() }
                override fun onLost(network: Network) { netChanged() }
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) { netChanged() }
            }
            cm.registerNetworkCallback(req, cb)
            netCb = cb
            netCbCtx = ctx
        } catch (e: Exception) {
            TunnelLog.detail("SlowDNS: gagal memantau perubahan jaringan: ${e.message}")
        }
    }

    private fun unregisterNetCbLocked() {
        netEventGen++
        val cb = netCb ?: return
        try {
            val cm = netCbCtx?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
        netCb = null
        netCbCtx = null
    }

    /** Jaringan berubah: tunggu 3 dtk (gabungkan kejadian beruntun), lalu mulai ulang dnstt kalau DNS operator berubah. */
    private fun netChanged() {
        val my = ++netEventGen
        thread(isDaemon = true, name = "nisa-slowdns-net") {
            try { Thread.sleep(3_000) } catch (_: InterruptedException) { return@thread }
            if (my != netEventGen) return@thread
            synchronized(lock) {
                val p = params ?: return@thread
                if (!autoDns || !isActive() || restartInProgress) return@thread
                val sig = operatorDns(p.context).sorted().joinToString(",")
                // Kosong = belum ada jaringan (mis. mode pesawat): tunggu jaringan kembali, jangan restart.
                if (sig.isEmpty() || sig == autoDnsSig) return@thread
                TunnelLog.add("SlowDNS Otomatis: DNS operator berubah (${autoDnsSig.ifEmpty { "-" }} -> $sig), dnstt dimulai ulang")
                lastWatchdogRestart = System.currentTimeMillis()
                relaunchLocked(p, currentQname)
            }
        }
    }

    /**
     * Watchdog: dipanggil AutoPing saat ping gagal berturut-turut. Memulai ulang proses dnstt dengan
     * qname/tipe yang sama; proses baru memakai port sumber UDP baru, jadi pemetaan NAT yang basi terlepas.
     * Jeda minimal 60 detik antar restart supaya tidak berputar-putar.
     */
    fun restartStale(): Boolean {
        synchronized(lock) {
            val p = params ?: return false
            if (!isActive()) return false
            val now = System.currentTimeMillis()
            // Masa tenggang: jabat tangan Noise dan login SSH lewat tunnel DNS butuh belasan detik; ping yang
            // gagal di masa itu belum berarti tunnel macet, jadi jangan dimulai ulang.
            if (now - launchedAt < 60_000L) return false
            if (now - lastWatchdogRestart < 60_000L) return false
            // NISA_TRAFFIC_GATE: ada data mengalir (mis. video): ping gagal di sini karena jalur penuh, bukan karena
            // dnstt mati. Memulai ulang akan memutus transfer itu. Coba lagi di putaran ping berikutnya.
            if (NisaTraffic.recentlyActive()) return false
            // NISA_RESTART_COORD: restart lain baru saja jalan, biarkan dnstt itu naik dulu
            if (restartInProgress) return false
            lastWatchdogRestart = now
            TunnelLog.add("SlowDNS: ping gagal berulang, dnstt dimulai ulang (port sumber baru)")
            relaunchLocked(p, currentQname)
            return true
        }
    }

    /** Mulai ulang dnstt tanpa masa tenggang (dipakai pemulihan mode pesawat: socket UDP lama sudah mati). */
    fun forceRestart(): Boolean {
        synchronized(lock) {
            val p = params ?: return false
            if (!isActive()) return false
            // NISA_RESTART_COORD: dnstt baru saja dimulai ulang jalur lain, jangan ditimpa lagi
            if (restartInProgress) return false
            lastWatchdogRestart = System.currentTimeMillis()
            TunnelLog.add("SlowDNS: dnstt dimulai ulang setelah mode pesawat")
            relaunchLocked(p, currentQname)
            return true
        }
    }

    private fun relaunchLocked(p: Params, qname: Int) {
        lastRestartAt = System.currentTimeMillis() // NISA_RESTART_COORD
        NisaMetrics.onRestart()
        gen++
        try {
            process?.destroy()
        } catch (_: Exception) {
        }
        process = null
        currentQname = qname
        params = p
        launchLocked(p)
    }
}
