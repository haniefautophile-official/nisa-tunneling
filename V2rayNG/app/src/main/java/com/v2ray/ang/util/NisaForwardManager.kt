package com.v2ray.ang.util

import android.content.Context
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.enums.NetworkType
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import kotlin.concurrent.thread

/**
 * NISA_FWD_V1: penerus TCP lokal untuk profil VLESS/VMess/Trojan yang memakai Payload dan/atau TLS (SNI),
 * dengan atau tanpa SlowDNS. Memakai helper libsshsocks.so dalam mode "-forward" (tanpa SSH).
 *
 * Rantai sambungan, dari Xray ke server:
 *   Xray -> 127.0.0.1:FORWARD_LOCAL_PORT -> [SlowDNS 127.0.0.1:10899 | proxy HTTP | langsung] -> [TLS+SNI] -> [payload]
 *
 * Penerus membuat satu sambungan baru ke server untuk tiap sambungan Xray, jadi Mux sangat dianjurkan
 * lewat SlowDNS (jabat tangan TLS dan payload dilakukan sekali per sambungan).
 */
object NisaForwardManager {
    /** Port SOCKS Xray 10808, SSH 10898, SlowDNS 10899, jadi penerus memakai 10897. */
    const val FORWARD_LOCAL_PORT = 10897

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    private const val RETRY_MIN_MS = 2_000L
    private const val RETRY_MAX_MS = 10_000L

    private var process: Process? = null
    @Volatile private var stopping = true
    @Volatile private var generation = 0

    private val dnsCache = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    /** True jika profil ini butuh penerus: VLESS/VMess/Trojan dengan payload kustom atau TLS (SNI) dari kolom NISA. */
    fun needed(p: ProfileItem?): Boolean {
        if (p == null) return false
        if (p.configType != EConfigType.VLESS && p.configType != EConfigType.VMESS && p.configType != EConfigType.TROJAN) return false
        return p.sshTls || !p.sshPayload.isNullOrBlank()
    }

    /** True jika lapisan TLS dipegang penerus, sehingga Xray tidak boleh memakai security TLS/REALITY sendiri. */
    fun tlsByForwarder(p: ProfileItem?): Boolean = needed(p) && p!!.sshTls

    /**
     * True jika payload yang menyelesaikan upgrade HTTP (balasan 101 dibaca penerus). Transport HTTPUpgrade Xray
     * harus diganti TCP mentah supaya handshake tidak dikirim dua kali.
     */
    fun payloadDoesUpgrade(p: ProfileItem?): Boolean =
        needed(p) && !p!!.sshPayload.isNullOrBlank() && p.network.equals(NetworkType.HTTP_UPGRADE.type, ignoreCase = true)

    private fun active(gen: Int) = !stopping && gen == generation

    private fun hostPort(host: String, port: String) =
        if (host.contains(":")) "[$host]:$port" else "$host:$port"

    private fun hostPortList(ips: List<String>, port: String) =
        ips.joinToString(",") { hostPort(it, port) }

    /** Semua IP hasil DNS (IPv4 dulu, maksimal 6). Binary Go di Android tidak punya DNS sendiri. */
    private fun resolveAll(host: String): List<String> {
        if (host.contains(":") || host.matches(Regex("\\d{1,3}(\\.\\d{1,3}){3}"))) return listOf(host)
        return try {
            val all = InetAddress.getAllByName(host).toList()
            val ordered = all.filter { it is Inet4Address } + all.filter { it !is Inet4Address }
            val ips = ordered.mapNotNull { it.hostAddress }.take(6)
            if (ips.isNotEmpty()) dnsCache[host] = ips
            ips
        } catch (e: Exception) {
            dnsCache[host] ?: throw e
        }
    }

    fun start(context: Context, profile: ProfileItem) {
        val app = context.applicationContext
        TunnelLog.init(app)
        var gen = 0
        synchronized(this) {
            stopLocked()
            stopping = false
            generation++
            gen = generation
        }
        thread(isDaemon = true, name = "nisa-forward") { superviseLoop(app, profile, gen) }
    }

    fun stop() {
        synchronized(this) { stopLocked() }
    }

    private fun stopLocked() {
        stopping = true
        generation++
        process?.let {
            try { it.destroy() } catch (_: Exception) { }
        }
        process = null
    }

    private fun superviseLoop(ctx: Context, profile: ProfileItem, gen: Int) {
        var delay = RETRY_MIN_MS
        while (active(gen)) {
            val started = System.currentTimeMillis()
            val p = launch(ctx, profile, gen)
            if (p != null) {
                try {
                    p.inputStream.bufferedReader().forEachLine { line ->
                        if (active(gen)) TunnelLog.essential("Payload/TLS: " + line.removePrefix("[sshsocks] "))
                    }
                } catch (_: Exception) {
                }
                try { p.waitFor() } catch (_: Exception) { }
            }
            if (!active(gen)) return
            // Penerus yang sempat hidup lama dianggap sehat: jeda ulang mulai dari awal
            if (System.currentTimeMillis() - started > 30_000L) delay = RETRY_MIN_MS
            TunnelLog.add("Payload/TLS: penerus berhenti, mencoba lagi ${delay / 1000} dtk")
            var waited = 0L
            while (waited < delay && active(gen)) {
                try { Thread.sleep(250) } catch (_: InterruptedException) { return }
                waited += 250
            }
            delay = minOf(delay * 2, RETRY_MAX_MS)
        }
    }

    private fun launch(context: Context, profile: ProfileItem, gen: Int): Process? {
        val host = profile.server.orEmpty().trim()
        val port = profile.serverPort.orEmpty().trim()
        if (host.isEmpty() || port.isEmpty()) {
            TunnelLog.add("Payload/TLS: alamat atau port server kosong")
            return null
        }
        val binary = File(context.applicationInfo.nativeLibraryDir, "libsshsocks.so")
        if (!binary.exists()) {
            TunnelLog.add("Payload/TLS: libsshsocks.so tidak ada di APK (cek folder jniLibs)")
            return null
        }

        val cmd = mutableListOf(
            binary.absolutePath,
            "-forward", "127.0.0.1:$FORWARD_LOCAL_PORT",
            "-host", hostPort(host, port)
        )
        try {
            if (profile.slowDnsEnabled) {
                cmd += listOf("-connect", "127.0.0.1:${SlowDnsManager.SLOW_DNS_LOCAL_PORT}")
                // TLS dan payload lewat DNS lambat: beri waktu jauh lebih panjang dari 30 detik per tahap
                cmd += listOf("-handshake", "120")
            } else if (!profile.sshProxy.isNullOrBlank()) {
                // Format [user:pass@]host:port. Semua IP host proxy dicoba berurutan oleh helper.
                val raw = profile.sshProxy.orEmpty().trim()
                val hp = raw.substring(raw.lastIndexOf('@') + 1)
                val c = hp.lastIndexOf(':')
                val pHost = if (c > 0) hp.substring(0, c) else hp
                val pPort = if (c > 0) hp.substring(c + 1) else "80"
                cmd += listOf("-proxy", raw)
                cmd += listOf("-connect", hostPortList(resolveAll(pHost), pPort))
                cmd += listOf("-handshake", "30")
            } else {
                cmd += listOf("-connect", hostPortList(resolveAll(host), port))
                cmd += listOf("-handshake", "30")
            }
        } catch (e: Exception) {
            TunnelLog.add("Payload/TLS: gagal resolve domain: ${e.message}")
            return null
        }

        if (profile.sshTls) {
            cmd += "-tls"
            if (!profile.sshSni.isNullOrBlank()) cmd += listOf("-sni", profile.sshSni.orEmpty().trim())
            if (profile.sshTlsVer == "1.2" || profile.sshTlsVer == "1.3") cmd += listOf("-tls-ver", profile.sshTlsVer.orEmpty())
            if (profile.sshInsecure == false) cmd += "-verify"
        }
        val payload = profile.sshPayload.orEmpty().trim()
        if (payload.isNotEmpty()) {
            try {
                // Baris baru sungguhan dianggap [crlf]; [ua] dan [method] diganti di sini, placeholder lain oleh helper.
                val normalized = payload.replace("\r\n", "\n").replace("\n", "[crlf]")
                    .replace("[ua]", USER_AGENT, ignoreCase = true)
                    .replace("[method]", "GET", ignoreCase = true)
                val payloadFile = File(context.filesDir, "fwd_payload.txt")
                payloadFile.writeText(normalized)
                cmd += listOf("-payload-file", payloadFile.absolutePath)
            } catch (e: Exception) {
                TunnelLog.add("Payload/TLS: gagal menulis payload: ${e.message}")
                return null
            }
        }

        TunnelLog.detail(
            "Payload/TLS cfg: ${hostPort(host, port)} tls=${profile.sshTls} sni=${profile.sshSni.orEmpty()} " +
                "payload=${payload.length}c proxy=${!profile.sshProxy.isNullOrBlank()} slowdns=${profile.slowDnsEnabled}"
        )
        return try {
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            pb.environment()["GOMAXPROCS"] = "2"
            pb.environment()["GOMEMLIMIT"] = "128MiB"
            val p = pb.start()
            val accepted = synchronized(this) {
                if (active(gen)) {
                    process = p
                    true
                } else {
                    false
                }
            }
            if (!accepted) {
                p.destroy()
                null
            } else {
                p
            }
        } catch (e: Exception) {
            TunnelLog.add("Payload/TLS: gagal menjalankan helper: ${e.message}")
            null
        }
    }
}
