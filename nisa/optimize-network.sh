#!/usr/bin/env bash
# Optimasi kestabilan jaringan NISA NEXUS (SSH helper, DNS, wake lock). Idempotent.
# Jalankan dari root repo, sebelum langkah build APK.
set -euo pipefail
JAVA="V2rayNG/app/src/main/java/com/v2ray/ang"

python3 - "$JAVA" <<'PY'
import sys
java = sys.argv[1]

def patch(path, fn):
    s = open(path, encoding="utf-8").read()
    n = fn(s)
    if n != s:
        open(path, "w", encoding="utf-8").write(n)
    print("ok:", path)

def rep(s, old, new, label):
    assert s.count(old) == 1, f"anchor tidak unik/tidak ada: {label}"
    return s.replace(old, new)

# ---------- 1) helper SSH (Go): keepalive ber-timeout + TCP keepalive/user-timeout ----------
def go(s):
    if "NISA_NETOPT_V1" in s:
        return s
    s = rep(s, '\t"sync/atomic"\n', '\t"sync/atomic"\n\t"syscall"\n', "import syscall")
    s = rep(s,
        '\tfHandshake = flag.Int("handshake", 30, "batas waktu jabat tangan + login SSH (detik)")\n',
        '\tfHandshake = flag.Int("handshake", 30, "batas waktu jabat tangan + login SSH (detik)")\n'
        '\tfKaTimeout = flag.Int("ka-timeout", 8, "batas tunggu balasan keepalive SSH (detik)")\n',
        "flag ka-timeout")
    old_ka = s[s.index("func keepAlive(c *ssh.Client) {"):]
    old_ka = old_ka[:old_ka.index("\n}\n") + 3]
    new_ka = '''// NISA_NETOPT_V1: keepalive dengan batas waktu. Sebelumnya SendRequest menunggu tanpa batas, jadi saat
// sinyal macet sesaat tunnel menggantung sampai TCP menyerah (bisa belasan menit). Sekarang dua balasan
// berturut-turut yang tidak datang membuat helper keluar, lalu SshManager menyambung ulang dalam 3 detik.
func keepAlive(c *ssh.Client) {
	wait := time.Duration(*fKaTimeout) * time.Second
	miss := 0
	for {
		time.Sleep(10 * time.Second)
		done := make(chan error, 1)
		go func() {
			_, _, err := c.SendRequest("keepalive@openssh.com", true, nil)
			done <- err
		}()
		select {
		case err := <-done:
			if err != nil {
				log.Printf("keepalive gagal: %v", err)
				c.Close()
				return
			}
			miss = 0
		case <-time.After(wait):
			miss++
			log.Printf("keepalive tidak dibalas (%d/2)", miss)
			if miss >= 2 {
				log.Printf("tunnel macet, menyambung ulang")
				c.Close()
				return
			}
		}
	}
}
'''
    s = s.replace(old_ka, new_ka)
    s = rep(s,
        '// dialAny: coba setiap alamat',
        '''// tuneSocket: TCP_USER_TIMEOUT (opsi 18 di Linux) 30 detik, supaya sambungan yang datanya tidak
// pernah di-ACK diputus cepat, bukan menunggu retransmisi kernel yang sangat lama.
func tuneSocket(network, address string, c syscall.RawConn) error {
	return c.Control(func(fd uintptr) {
		_ = syscall.SetsockoptInt(int(fd), syscall.IPPROTO_TCP, 18, 30000)
	})
}

var tunedDialer = &net.Dialer{Timeout: 8 * time.Second, KeepAlive: 10 * time.Second, Control: tuneSocket}

// dialAny: coba setiap alamat''', "dialAny comment")
    s = rep(s, 'c, err := net.DialTimeout("tcp", a, 8*time.Second)', 'c, err := tunedDialer.Dial("tcp", a)', "dial call")
    return s
patch("sshsocks/main.go", go)

# ---------- 2) SshManager: SlowDNS lambat butuh batas keepalive longgar ----------
def ssh(s):
    if "-ka-timeout" in s:
        return s
    return rep(s,
        '                cmd += listOf("-handshake", "120")\n',
        '                cmd += listOf("-handshake", "120")\n                cmd += listOf("-ka-timeout", "45") // NISA_NETOPT_V1\n',
        "SshManager handshake")
patch(f"{java}/util/SshManager.kt", ssh)

# ---------- 3) DNS: tanpa IPv6, jangan tanya AAAA lewat tunnel ----------
def dns(s):
    if "NISA_DNS_V4" in s:
        return s
    return rep(s,
        '            disableFallbackIfMatch = true,\n            enableParallelQuery',
        '            disableFallbackIfMatch = true,\n'
        '            queryStrategy = if (MmkvManager.decodeSettingsBool(AppConfig.PREF_IPV6_ENABLED) == true) null else "UseIPv4", // NISA_DNS_V4\n'
        '            enableParallelQuery',
        "DnsBean")
patch(f"{java}/core/CoreConfigManager.kt", dns)

# ---------- 4) Wake lock + Wi-Fi lock selama tunnel jalan ----------
def vpn(s):
    if "NISA_KEEP_AWAKE" in s:
        return s
    s = rep(s, "import android.net.VpnService\n",
            "import android.net.VpnService\nimport android.net.wifi.WifiManager\n", "imp wifi")
    s = rep(s, "import android.os.ParcelFileDescriptor\n",
            "import android.os.ParcelFileDescriptor\nimport android.os.PowerManager\n", "imp power")
    s = rep(s, "        RootLanSharing.startClientSharing(this)\n    }\n",
            "        RootLanSharing.startClientSharing(this)\n        nisaAcquireLocks()\n    }\n", "start")
    s = rep(s, "        RootLanSharing.stopClientSharing(this)\n",
            "        RootLanSharing.stopClientSharing(this)\n        nisaReleaseLocks()\n", "stop")
    s = rep(s,
        '        super.onDestroy()\n        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service destroyed")\n',
        '        super.onDestroy()\n        nisaReleaseLocks()\n        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service destroyed")\n', "destroy")
    block = '''    // NISA_KEEP_AWAKE: tanpa ini CPU/Wi-Fi tidur saat layar mati, keepalive SSH telat dan tunnel menggantung.
    private var nisaWakeLock: PowerManager.WakeLock? = null
    private var nisaWifiLock: WifiManager.WifiLock? = null

    @Suppress("DEPRECATION")
    @SuppressLint("WakelockTimeout")
    private fun nisaAcquireLocks() {
        try {
            if (!MmkvManager.decodeSettingsBool("pref_nisa_keep_awake", true)) return
            if (nisaWakeLock?.isHeld != true) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nisa:tunnel")
                wl.setReferenceCounted(false)
                wl.acquire()
                nisaWakeLock = wl
            }
            if (nisaWifiLock?.isHeld != true) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                val fl = wm.createWifiLock(mode, "nisa:tunnel")
                fl.setReferenceCounted(false)
                fl.acquire()
                nisaWifiLock = fl
            }
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "StartCore-VPN: gagal mengambil wake lock", e)
        }
    }

    private fun nisaReleaseLocks() {
        try { if (nisaWakeLock?.isHeld == true) nisaWakeLock?.release() } catch (_: Exception) { }
        try { if (nisaWifiLock?.isHeld == true) nisaWifiLock?.release() } catch (_: Exception) { }
        nisaWakeLock = null
        nisaWifiLock = null
    }

'''
    return rep(s, "    override fun getService(): Service = this\n", block + "    override fun getService(): Service = this\n", "getService")
patch(f"{java}/service/CoreVpnService.kt", vpn)

# ---------- 5) Manifest: izin WAKE_LOCK ----------
def mf(s):
    if "android.permission.WAKE_LOCK" in s:
        return s
    return rep(s, '    <uses-permission android:name="android.permission.INTERNET" />\n',
        '    <uses-permission android:name="android.permission.INTERNET" />\n'
        '    <uses-permission android:name="android.permission.WAKE_LOCK" />\n', "manifest")
patch("V2rayNG/app/src/main/AndroidManifest.xml", mf)

# ---------- 6) Ping log: pakai satu koneksi yang dipertahankan (keep-alive), bukan koneksi baru tiap ping ----------
def ping(s):
    if "NISA_PING_KEEP" in s:
        return s
    # loop ping berkala memakai koneksi tetap; verify()/testOnce() tetap satu kali jalan
    s = rep(s, "            if (ping(url)) {\n                fails = 0\n                dnsRestarted = false",
               "            if (pingKeep(url)) { // NISA_PING_KEEP\n                fails = 0\n                dnsRestarted = false", "loop ping")
    s = rep(s, "        verifyGen++\n        generation++\n",
               "        verifyGen++\n        generation++\n        closeKeep()\n", "stop")
    block = r'''    // NISA_PING_KEEP: ping berkala memakai satu koneksi SOCKS/HTTP yang tetap terbuka lewat tunnel.
    // Sebelumnya tiap ping membuka koneksi baru (SOCKS + TCP + buka kanal SSH) jadi angkanya 2-3x lipat RTT sebenarnya.
    // Sekarang hanya ping pertama (atau sesudah koneksi putus) yang menyertakan waktu membuka koneksi.
    private val keepLock = Any()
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
        val readTimeout = if (slow) 40_000 else 10_000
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
                TunnelLog.add(if (ok) "Ping $code OK (${ms}ms)" else "Ping $code (${ms}ms)")
                return@synchronized ok
            } catch (e: Exception) {
                closeKeep()
                // Koneksi lama biasanya ditutup server saat diam: ulangi sekali dengan koneksi baru, belum dihitung gagal
                if (!fresh && attempt < 2) continue
                TunnelLog.add("Ping gagal (${shortReason(e)})")
                return@synchronized false
            }
        }
        false
    }

'''
    block = block.replace("TunnelLog.add(", "plog(")  # NISA_PLOG: log ping dibatasi saat interval < 1 detik
    return rep(s, "    /** Menyalin baris [Warning]/[Error] dari log core (tag GoLog) ke tab LOG. */\n",
               block + "    /** Menyalin baris [Warning]/[Error] dari log core (tag GoLog) ke tab LOG. */\n", "anchor mirror")
patch(f"{java}/util/AutoPing.kt", ping)
PY
