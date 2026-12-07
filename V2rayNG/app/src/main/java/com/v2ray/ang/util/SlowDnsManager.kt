package com.v2ray.ang.util
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.io.File
import kotlin.concurrent.thread

/**
 * Pengelola klien SlowDNS (libdnstt.so = vaydns-client).
 * NISA_NETOPT_V1
 */
object SlowDnsManager {
    const val SLOW_DNS_LOCAL_PORT = 10899
    const val USE_DNSTT_COMPAT = true
    const val NATIVE_CLIENT_ID_SIZE = 2
    private const val DEFAULT_DOH = "https://1.1.1.1/dns-query"
    private const val UDP_TIMEOUT = "2s"
    private const val RECONNECT_MIN = "500ms"
    private const val RECONNECT_MAX = "4s"
    private const val MAX_QNAME = 253
    private const val NATIVE_OVERHEAD = 45
    private const val COMPAT_OVERHEAD = 64
    private const val PUBKEY_FILE = "slowdns_server.pub"
    private const val TIMEOUT_WINDOW_MS = 45_000L
    private const val TIMEOUTS_BEFORE_STEP = 3
    private const val QNAME_STEPDOWN = false
    
    // Langkah 4: Satu koordinator restart. Penanda restartInProgress plus timestamp bersama.
    @Volatile var restartInProgress: Boolean = false
    @Volatile var restartTimestamp: Long = 0L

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
    @Volatile private var process: Process? = null
    private var params: Params? = null
    private var currentQname = 0
    private var fixedQname = false
    private var gen = 0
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
    
    private val learnedQname = HashMap<String, Int>()
    private val rejectedQname = HashMap<String, Int>()

    private fun cleanDomain(domain: String) = domain.trim().trimEnd('.')
    
    fun qnameFloor(domain: String, compat: Boolean, clientIdSize: Int = NATIVE_CLIENT_ID_SIZE): Int {
        val len = cleanDomain(domain).length
        return if (compat) len + COMPAT_OVERHEAD else len + NATIVE_OVERHEAD + clientIdSize
    }
    
    fun qnameSteps(domain: String, compat: Boolean, clientIdSize: Int = NATIVE_CLIENT_ID_SIZE): List<Int> {
        val floor = qnameFloor(domain, compat, clientIdSize)
        if (floor > MAX_QNAME) return listOf(0)
        return listOf(0) + listOf(80, 70).filter { it > floor } + floor
    }
    
    fun nextQname(steps: List<Int>, current: Int, rejected: Int): Int? {
        val cur = if (current == 0) Int.MAX_VALUE else current
        return steps.filter { it != 0 && it < cur && it > rejected }.maxOrNull()
    }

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
            currentQname = learnedQname[key(p)] ?: 0
            autoMode = isAutoType(p.recordType)
            if (autoMode) startAutoLocked(p) else launchLocked(p)
        }
    }

    private fun startAutoLocked(p: Params) {
        autoCandidates = listOf(SlowDnsTypeProbe.PREFERRED_TYPE)
        autoIndex = 0
        currentType = autoCandidates[0]
        launchLocked(p)
    }

    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    private fun stopLocked() {
        gen++
        try { process?.destroy() } catch (_: Exception) { }
        process = null
        params = null
    }

    private const val POOL_MAX = 4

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

    private fun buildProbe(id: Int, domain: String, qtype: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(id shr 8); out.write(id and 0xff)
        out.write(0x01); out.write(0x00)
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
                            if (rp.length >= 12 && gotId == id && (buf[2].toInt() and 0x80) != 0) {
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

    private fun pickHealthyResolvers(p: Params, candidates: List<String>, typed: List<String>): List<String> {
        val cacheKey = key(p) + "|" + candidates.joinToString(", ")
        synchronized(probeCache) { probeCache[cacheKey]?.let { return it } }
        val qtype = probeQtype()
        val results = java.util.Collections.synchronizedList(ArrayList<ProbeResult>())
        val workers = candidates.map { a ->
            thread(isDaemon = true, name = "nisa-slowdns-probe") { results += probeOne(a, p.domain, qtype) }
        }
        val deadline = System.currentTimeMillis() + PROBE_COUNT * (PROBE_TIMEOUT_MS + PROBE_GAP_MS) + 500
        for (w in workers) {
            val left = deadline - System.currentTimeMillis()
            if (left > 0) try { w.join(left) } catch (_: InterruptedException) { }
        }
        val done = synchronized(results) { results.toList() }
        val good = done.filter { it.replies >= PROBE_MIN_OK }.sortedBy { it.medianMs }
        val chosen = if (good.isEmpty()) {
            typed
        } else {
            val best = good.first().medianMs
            good.filter { it.medianMs <= maxOf(best * 3, best + 400) }.map { it.addr }.take(POOL_MAX)
        }
        val summary = candidates.joinToString("  ") { a ->
            val r = done.firstOrNull { it.addr == a }
            if (r == null || r.replies < PROBE_MIN_OK) "${a.removeSuffix(":53")} gagal" else "${a.removeSuffix(":53")} ${r.medianMs}ms"
        }
        TunnelLog.add("SlowDNS: uji resolver: $summary, dipakai ${chosen.size}")
        if (done.size == candidates.size) synchronized(probeCache) { probeCache[cacheKey] = chosen }
        return chosen
    }

    private fun key(p: Params) = p.domain + "|" + networkKey(p.context)
    
    @Volatile private var launchedAt = 0L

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
        when {
            p.doh.isEmpty() -> cmd += listOf("-doh", DEFAULT_DOH)
            p.doh.startsWith("http", ignoreCase = true) -> cmd += listOf("-doh", p.doh)
            p.doh.startsWith("tls://", ignoreCase = true) -> cmd += listOf("-dot", p.doh.substring(6))
            else -> {
                val udp = SlowDnsUdpOptions.parse(p.doh, UDP_TIMEOUT)
                udp.warnings.forEach { TunnelLog.add("SlowDNS: $it") }
                var resolvers = SlowDnsUdpOptions.resolverList(udp.address)
                if (resolvers.size == 1 && udp.pool) {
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
            pb.environment()["SSL_CERT_DIR"] = "/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts"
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

    private val dnsttStreamNoise = Regex("msg=\"stream \\S+ (ready|closed|end|done)\"")
    private val dnsttFields = Regex("level=(\\w+) msg=\"(.*)\"\\s*$")
    private val dnsttUnreachable = Regex("(?i)network is unreachable")
    @Volatile private var lastUnreachableLog = 0L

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

    private fun watch(pr: Process, myGen: Int, p: Params) {
        val startedAt = System.currentTimeMillis()
        var timeouts = 0
        try {
            pr.inputStream.bufferedReader().forEachLine { line ->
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
    }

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

    // Langkah 3 & 4: Gerbang transfer aktif + Koordinator restart tunggal
    fun restartStale(): Boolean {
        synchronized(lock) {
            val p = params ?: return false
            if (!isActive()) return false
            val now = System.currentTimeMillis()
            if (now - launchedAt < 60_000L) return false
            if (now - lastWatchdogRestart < 60_000L) return false

            // Langkah 3: Tolak restart bila ada data mengalir dalam 10 dtk terakhir
            if (now - NisaTraffic.lastTrafficAt < 10_000L) {
                return false
            }

            // Langkah 4: Cek koordinator
            if (restartInProgress) return false
            restartInProgress = true
            restartTimestamp = now

            try {
                TunnelLog.add("SlowDNS: ping gagal berulang, dnstt dimulai ulang (port sumber baru)")
                relaunchLocked(p, currentQname)
                lastWatchdogRestart = now
                return true
            } finally {
                restartInProgress = false
            }
        }
    }

    fun forceRestart(): Boolean {
        synchronized(lock) {
            val p = params ?: return false
            if (!isActive()) return false

            // Langkah 4: Cek koordinator
            if (restartInProgress) return false
            restartInProgress = true
            restartTimestamp = System.currentTimeMillis()

            try {
                TunnelLog.add("SlowDNS: dnstt dimulai ulang setelah mode pesawat")
                relaunchLocked(p, currentQname)
                lastWatchdogRestart = System.currentTimeMillis()
                return true
            } finally {
                restartInProgress = false
            }
        }
    }

    private fun relaunchLocked(p: Params, qname: Int) {
        gen++
        try { process?.destroy() } catch (_: Exception) { }
        process = null
        currentQname = qname
        params = p
        launchLocked(p)
    }
}
