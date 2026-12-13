#!/usr/bin/env bash
# Layar Trafik & Log (tanpa menu di drawer; dipakai tab LOG). Idempotent. Jalankan setelah branding.sh.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
APP="V2rayNG/app/src/main"
JAVA="$APP/java/com/v2ray/ang"

cp "$HERE/NisaTrafficActivity.kt" "$JAVA/ui/NisaTrafficActivity.kt"

python3 - "$APP" "$JAVA" <<'PY'
import sys
app, java = sys.argv[1], sys.argv[2]
def patch(path, fn):
    s = open(path, encoding="utf-8").read(); n = fn(s)
    open(path, "w", encoding="utf-8").write(n)
    print("ok:", path)

def strings(s):
    if "title_nisa_traffic" in s: return s
    add = '    <string name="title_nisa_traffic" translatable="false">Trafik &amp; Log</string>\n'
    return s.replace("</resources>", add + "</resources>")
patch(f"{app}/res/values/strings.xml", strings)

def manifest(s):
    if "NisaTrafficActivity" in s: return s
    a = '        <activity\n            android:name=".ui.NisaContactActivity"'
    assert s.count(a) == 1, "NisaContactActivity tidak ada di manifest (jalankan branding.sh dulu)"
    return s.replace(a, '        <activity\n            android:name=".ui.NisaTrafficActivity"\n            android:exported="false" />\n' + a)
patch(f"{app}/AndroidManifest.xml", manifest)

# NISA: menu "Trafik & Log" tidak lagi ada di drawer; kartu trafik + log kini di tab LOG layar utama (lihat log-tab.sh)
PY
echo "traffic-screen selesai"
