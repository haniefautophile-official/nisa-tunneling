#!/usr/bin/env bash
# Tuning performa NISA NEXUS: kurangi overhead ping, log, dan helper SSH. Idempotent.
# Jalankan dari root repo, SESUDAH optimize-network.sh (mengubah file yang sudah dipatch skrip itu).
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

# ---------- 1) AutoPing: interval adaptif + log ping OK dijarangkan ----------
def ping(s):
    if "NISA_PERF_V1" in s:
        return s
    assert "NISA_PING_KEEP" in s, "jalankan optimize-network.sh dulu"
    # bawaan 1 dtk -> 5 dtk
    s = rep(s, "    private const val DEFAULT_INTERVAL = 1\n",
               "    private const val DEFAULT_INTERVAL = 5 // NISA_PERF_V1 (sebelumnya 1 dtk: HTTP GET lewat tunnel tiap detik)\n",
            "DEFAULT_INTERVAL")
    # interval dari pengguna (null = tidak diatur) dipisah dari bawaan
    s = rep(s,
        "    private fun currentInterval(): Int =\n"
        "        (MmkvManager.decodeSettingsString(KEY_INTERVAL, \"\")?.trim()?.toIntOrNull() ?: DEFAULT_INTERVAL).coerceIn(1, 3600)\n",
        "    private fun userInterval(): Int? =\n"
        "        MmkvManager.decodeSettingsString(KEY_INTERVAL, \"\")?.trim()?.toIntOrNull()?.coerceIn(1, 3600)\n"
        "\n"
        "    // NISA_PERF_V1: tanpa pilihan pengguna, SlowDNS 10 dtk (jalurnya sempit), lainnya 5 dtk.\n"
        "    private fun currentInterval(): Int =\n"
        "        userInterval() ?: if (SlowDnsManager.isActive()) 10 else DEFAULT_INTERVAL\n",
        "currentInterval")
    # setelah ping gagal, ulangi tiap 1 dtk supaya deteksi macet/pemulihan tetap cepat (hanya bila bawaan)
    s = rep(s,
        "            var waited = 0\n            while (waited < interval && gen == generation) {\n",
        "            // NISA_PERF_V1: sehat = interval penuh; sesudah gagal = tiap 1 dtk (bila interval tidak diatur pengguna)\n"
        "            val waitSec = if (fails > 0 && userInterval() == null) 1 else interval\n"
        "            var waited = 0\n            while (waited < waitSec && gen == generation) {\n",
        "wait loop")
    # log ping OK berkala: paling sering sekali per 30 dtk; gagal selalu dicatat
    s = rep(s, "    private val keepLock = Any()\n",
               "    private val keepLock = Any()\n    @Volatile\n    private var lastOkLogAt = 0L // NISA_PERF_V1\n",
            "keepLock")
    s = rep(s,
        "                val ok = codeInt in 200..399\n"
        "                TunnelLog.add(if (ok) \"Ping $code OK (${ms}ms)\" else \"Ping $code (${ms}ms)\")\n",
        "                val ok = codeInt in 200..399\n"
        "                // NISA_PERF_V1: tulis ke berkas log paling sering sekali per 30 dtk bila OK; yang gagal selalu dicatat\n"
        "                val nowMs = System.currentTimeMillis()\n"
        "                if (!ok) lastOkLogAt = 0L\n"
        "                if (!ok || nowMs - lastOkLogAt >= 30_000L || TunnelLog.isDetail()) {\n"
        "                    if (ok) lastOkLogAt = nowMs\n"
        "                    TunnelLog.add(if (ok) \"Ping $code OK (${ms}ms)\" else \"Ping $code (${ms}ms)\")\n"
        "                }\n",
        "pingKeep log")
    return s
patch(f"{java}/util/AutoPing.kt", ping)

# ---------- 2) SshManager: batasi runtime Go helper (CPU/RAM) ----------
def ssh(s):
    if "NISA_PERF_V1" in s:
        return s
    return rep(s,
        "            pb.environment()[\"SSH_PASS\"] = pass // lewat environment, bukan argumen proses\n",
        "            pb.environment()[\"SSH_PASS\"] = pass // lewat environment, bukan argumen proses\n"
        "            // NISA_PERF_V1: satu tunnel SSH tidak butuh semua core; batas memori bersifat lunak (GC lebih rajin dekat batas)\n"
        "            pb.environment()[\"GOMAXPROCS\"] = \"2\"\n"
        "            pb.environment()[\"GOMEMLIMIT\"] = \"128MiB\"\n",
        "SshManager env")
patch(f"{java}/util/SshManager.kt", ssh)
PY
