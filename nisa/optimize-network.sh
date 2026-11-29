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
PY
