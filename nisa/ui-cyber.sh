#!/usr/bin/env bash
# Tampilan NISA: tema Cyber Red 3D Neon (merah-hitam, gelap), judul "NISA VPN", kartu trafik + grafik
# upload/download di layar utama. Idempotent. Jalankan dari root repo, setelah branding.sh.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
JAVA="V2rayNG/app/src/main/java/com/v2ray/ang"

cp "$HERE/NisaTraffic.kt"     "$JAVA/util/NisaTraffic.kt"
cp "$HERE/NisaTrafficCard.kt" "$JAVA/ui/main/NisaTrafficCard.kt"

python3 - "$JAVA" <<'PY'
import sys, re
java = sys.argv[1]

def patch(path, fn):
    s = open(path, encoding="utf-8").read()
    n = fn(s)
    open(path, "w", encoding="utf-8").write(n)
    print("ok:", path)

def need(s, anchor, label):
    assert s.count(anchor) == 1, f"anchor '{label}' tidak ditemukan/tidak unik"

# ---------- 1) Warna tema: cyber neon, selalu gelap ----------
def theme(s):
    if "NISA_CYBER" in s:
        return s
    cyber = '''// NISA_CYBER
private val NisaCyberColor = darkColorScheme(
    primary = Color(0xFFFF2B2B),
    onPrimary = Color(0xFF1A0000),
    primaryContainer = Color(0xFF5A0A0A),
    onPrimaryContainer = Color(0xFFFFD9D6),
    secondary = Color(0xFFC9CBD4),
    onSecondary = Color(0xFF111114),
    secondaryContainer = Color(0xFF2A2A30),
    onSecondaryContainer = Color(0xFFE6E6EC),
    tertiary = Color(0xFF39FF88),
    onTertiary = Color(0xFF00391A),
    tertiaryContainer = Color(0xFF0B4A29),
    onTertiaryContainer = Color(0xFFB8FFD3),
    error = Color(0xFFFFB4AB),
    errorContainer = Color(0xFF93000A),
    onError = Color(0xFF690005),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF000000),
    onBackground = Color(0xFFF2F2F5),
    surface = Color(0xFF050505),
    onSurface = Color(0xFFF2F2F5),
    surfaceVariant = Color(0xFF1A1111),
    onSurfaceVariant = Color(0xFFB8B0B0),
    outline = Color(0xFF7A2A2A),
    outlineVariant = Color(0xFF3A1414),
    inverseSurface = Color(0xFFF2F2F5),
    inverseOnSurface = Color(0xFF050505),
    inversePrimary = Color(0xFF8E0A0A),
    scrim = Color(0xFF000000),
    surfaceTint = Color(0xFFFF2B2B),
    surfaceContainerLowest = Color(0xFF000000),
    surfaceContainerLow = Color(0xFF080606),
    surfaceContainer = Color(0xFF0F0A0A),
    surfaceContainerHigh = Color(0xFF1A0F0F),
    surfaceContainerHighest = Color(0xFF241414),
)

'''
    marker = "// Semantic Colors\n"
    need(s, marker, "Semantic Colors")
    s = s.replace(marker, cyber + marker)

    for old, new in [
        ("val colorConfigType = Color(0xFFf97910) // Orange", "val colorConfigType = Color(0xFFFF2B2B) // Neon red"),
        ("val colorFabActive = Color(0xFFf97910) // Orange", "val colorFabActive = Color(0xFFE01010) // Neon red"),
        ("val colorFabInactiveDark = Color(0xFF646464) // Dark Gray", "val colorFabInactiveDark = Color(0xFF2A0F0F) // Dark red"),
        ("val dividerColorDark = Color(0xFF424242) // Dark Gray", "val dividerColorDark = Color(0xFF3A1414) // Dark red line"),
    ]:
        need(s, old, old)
        s = s.replace(old, new)

    # Selalu pakai palet cyber (tanpa warna dinamis / mode terang)
    m = re.search(r"    val colorScheme = when \{.*?        else -> LightColor\n    \}\n", s, re.S)
    assert m, "blok colorScheme tidak ditemukan"
    s = s.replace(m.group(0), "    val colorScheme = NisaCyberColor\n")

    head = "    content: @Composable () -> Unit\n) {\n"
    need(s, head, "AppTheme header")
    s = s.replace(head, head + "    @Suppress(\"NAME_SHADOWING\")\n    val darkTheme = true\n")
    return s
patch(f"{java}/ui/compose/Theme.kt", theme)

# ---------- 2) Judul layar utama ----------
def topbar(s):
    a = "        title = stringResource(R.string.title_server),\n"
    if a not in s:
        assert "NISA VPN" in s, "judul tidak ditemukan"
        return s
    return s.replace(a, '        title = "NISA VPN",\n')
patch(f"{java}/ui/main/MainTopBar.kt", topbar)

def brandtitle(s):
    if "NisaBrandTitle" in s:
        return s
    a = "                    Text(text = title)\n"
    need(s, a, "Text(text = title) di AppTopBar")
    imp = "import com.v2ray.ang.R\n"
    need(s, imp, "import R di Components")
    s = s.replace(a, '                    if (title == "NISA VPN") NisaBrandTitle() else Text(text = title) // NISA_CYBER\n')
    return s.replace(imp, imp + "import com.v2ray.ang.ui.main.NisaBrandTitle\n")
patch(f"{java}/ui/compose/Components.kt", brandtitle)

# ---------- 2b) Logo di header drawer: jangan dicat putih polos (logo kini berwarna) ----------
def drawerlogo(s):
    if "NISA_CYBER" in s:
        return s
    a = (
        "                        colorFilter = if (isDarkTheme) {\n"
        "                            ColorFilter.tint(Color.White, BlendMode.SrcIn)\n"
        "                        } else {\n"
        "                            null\n"
        "                        }\n"
    )
    need(s, a, "colorFilter logo drawer")
    return s.replace(a, "                        colorFilter = if (isDarkTheme) null else null, // NISA_CYBER: logo berwarna, tanpa tint\n")
patch(f"{java}/ui/main/MainDrawer.kt", drawerlogo)

# ---------- 3) (dinonaktifkan) Kartu trafik di layar utama ----------
def screen(s):
    if "NisaTrafficCard" in s:
        return s
    a = "                ) {\n                    if (groups.size > 1) {\n"
    need(s, a, "Column daftar server")
    return s.replace(a, "                ) {\n                    NisaTrafficCard(isRunning = isRunning)\n                    if (groups.size > 1) {\n")
# NISA: kartu trafik tidak lagi ditempel di layar utama (pindah ke NisaTrafficActivity, lihat traffic-screen.sh)
# patch(f"{java}/ui/main/MainScreen.kt", screen)

# ---------- 4) Bilah koneksi bawah: tepi neon + glow ----------
def bottom(s):
    if "NISA_CYBER" in s:
        return s
    imp = "import androidx.compose.foundation.background\n"
    need(s, imp, "import background")
    s = s.replace(imp, imp + "import androidx.compose.foundation.border\n")
    sh = "                        .shadow(elevation = 3.dp, shape = CircleShape)\n"
    need(s, sh, "shadow bar")
    s = s.replace(sh, "                        .shadow(elevation = 10.dp, shape = CircleShape, ambientColor = Color(0xFFFF1F1F), spotColor = Color(0xFFFF1F1F)) // NISA_CYBER\n")
    bg = "                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)\n"
    need(s, bg, "background bar")
    s = s.replace(bg, bg + "                        .border(1.5.dp, Color(0xFFFF2B2B).copy(alpha = 0.85f), CircleShape)\n")
    ta = "                            textAlign = TextAlign.Start,\n"
    need(s, ta, "textAlign status")
    s = s.replace(ta, "                            color = Color(0xFFF2F2F5),\n" + ta)

    # ikon sinyal merah di kiri teks status (komponen NisaSignalIcon ada di NisaTrafficCard.kt, paket sama)
    clp = "                CompositionLocalProvider(LocalLayoutDirection provides textLayoutDirection) {\n"
    need(s, clp, "provider arah teks")
    s = s.replace(clp, "                NisaSignalIcon(isRunning, Modifier.align(Alignment.CenterStart).padding(start = 20.dp))\n" + clp)
    pad = "absolutePadding(left = 20.dp, right = KNOB_SIZE"
    need(s, pad, "padding teks status")
    s = s.replace(pad, "absolutePadding(left = 54.dp, right = KNOB_SIZE")

    # cincin neon di tombol konek
    ks = "                        .size(KNOB_SIZE),\n"
    need(s, ks, "ukuran tombol")
    return s.replace(ks, "                        .size(KNOB_SIZE)\n                        .border(2.dp, Color(0xFFFF6A6A).copy(alpha = 0.9f), CircleShape),\n")
patch(f"{java}/ui/main/MainBottomBar.kt", bottom)

# ---------- 6) Statistik Xray selalu menyala (penyebab grafik 0 B/s) ----------
def coremgr(s):
    if "NisaTraffic.SPEED_ON" in s:
        return s
    key = "MmkvManager.decodeSettingsBool(AppConfig.PREF_SPEED_ENABLED)"
    assert s.count(key) == 2, f"PREF_SPEED_ENABLED di CoreConfigManager: harapan 2, ketemu {s.count(key)}"
    s = s.replace(key, "NisaTraffic.SPEED_ON")
    imp = "import com.v2ray.ang.util.PackageUidResolver\n"
    need(s, imp, "import PackageUidResolver")
    return s.replace(imp, imp + "import com.v2ray.ang.util.NisaTraffic\n")
patch(f"{java}/core/CoreConfigManager.kt", coremgr)

# ---------- 5) Sumber data kecepatan: NotificationManager ----------
def notif(s):
    if "NisaTraffic" in s:
        return s
    gate = "        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_SPEED_ENABLED) != true) return\n"
    need(s, gate, "gate speed")
    s = s.replace(gate, "        // NISA: pemantau kecepatan selalu aktif supaya grafik di layar utama jalan\n")
    imp = "import com.v2ray.ang.util.LogUtil\n"
    need(s, imp, "import LogUtil")
    s = s.replace(imp, imp + "import com.v2ray.ang.util.NisaTraffic\n")
    z = "        val zeroSpeed = proxyTotal + directTotal == 0L\n"
    need(s, z, "zeroSpeed")
    return s.replace(z, z + "        NisaTraffic.publish(getService(), proxyUplink / sinceLastQueryInSeconds, proxyDownlink / sinceLastQueryInSeconds)\n")
patch(f"{java}/handler/NotificationManager.kt", notif)
PY
echo "ui-cyber selesai"
