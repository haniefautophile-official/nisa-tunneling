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

# ---------- 1) AutoPing: bawaan 0,1 dtk (ikut kolom pengguna) + log ping OK dijarangkan ----------
def ping(s):
    if "NISA_PERF_V1" in s:
        return s
    assert "NISA_PING_KEEP" in s, "jalankan optimize-network.sh dulu"
    # interval dihitung dalam milidetik: kolom pengguna (detik, bulat) dipakai apa adanya, kosong = 100 ms
    s = rep(s,
        "    private fun currentInterval(): Int =\n"
        "        (MmkvManager.decodeSettingsString(KEY_INTERVAL, \"\")?.trim()?.toIntOrNull() ?: DEFAULT_INTERVAL).coerceIn(1, 3600)\n",
        "    // NISA_PERF_V1: hasil dalam milidetik. Kolom pengguna (detik) dipakai apa adanya; kosong = 100 ms (0,1 dtk), semua protokol.\n"
        "    private fun currentInterval(): Int =\n"
        "        (MmkvManager.decodeSettingsString(KEY_INTERVAL, \"\")?.trim()?.toIntOrNull()?.coerceIn(1, 3600)?.times(1000)) ?: 100\n",
        "currentInterval")
    # tunggu per 100 ms (interval dalam ms); perubahan tujuan/pengaturan tetap langsung berlaku
    s = rep(s,
        "            var waited = 0\n            while (waited < interval && gen == generation) {\n                if (!pause(1000)) return\n                waited++\n",
        "            // NISA_PERF_V1: interval dalam milidetik, dicek tiap 100 ms\n"
        "            var waited = 0\n            while (waited < interval && gen == generation) {\n"
        "                val step = minOf(100, interval - waited)\n"
        "                if (!pause(step.toLong())) return\n                waited += step\n",
        "wait loop")
    s = rep(s, 'TunnelLog.detail("Ping ke ${hostOf(url)} tiap ${interval}s")',
               'TunnelLog.detail("Ping ke ${hostOf(url)} tiap ${interval} ms")', "log interval")
    # log ping OK berkala: paling sering sekali per 1 dtk (bukan tiap 100 ms, supaya berkas log tidak banjir); gagal selalu dicatat
    s = rep(s, "    private val keepLock = Any()\n",
               "    private val keepLock = Any()\n    @Volatile\n    private var lastOkLogAt = 0L // NISA_PERF_V1\n",
            "keepLock")
    s = rep(s,
        "                val ok = codeInt in 200..399\n"
        "                TunnelLog.add(if (ok) \"Ping $code OK (${ms}ms)\" else \"Ping $code (${ms}ms)\")\n",
        "                val ok = codeInt in 200..399\n"
        "                // NISA_PERF_V1: tulis ke berkas log paling sering sekali per 1 dtk bila OK; yang gagal selalu dicatat\n"
        "                val nowMs = System.currentTimeMillis()\n"
        "                if (!ok) lastOkLogAt = 0L\n"
        "                if (!ok || nowMs - lastOkLogAt >= 1_000L || TunnelLog.isDetail()) {\n"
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
# ---------- 3) Pengaturan: label interval ping ----------
def settings(s):
    if "kosong = 0,1" in s or "kosong = 2" in s:
        return s
    return rep(s, "Interval auto ping, detik (kosong = 1, minimal 1)",
                  "Interval auto ping, detik (kosong = 0,1 dtk, minimal 1)", "label interval")
patch(f"{java}/ui/settings/SettingsActivity.kt", settings)
PY
