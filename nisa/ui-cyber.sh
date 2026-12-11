#!/usr/bin/env bash
# Tampilan NISA: tema cyber merah (neon, gelap), judul "NISA VPN", kartu trafik + grafik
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
    primary = Color(0xFFFF1F2D),
    onPrimary = Color(0xFF2B0003),
    primaryContainer = Color(0xFF5A0A10),
    onPrimaryContainer = Color(0xFFFFD9DB),
    secondary = Color(0xFFC9CED6),
    onSecondary = Color(0xFF1B1E22),
    secondaryContainer = Color(0xFF3A3F46),
    onSecondaryContainer = Color(0xFFEEF1F4),
    tertiary = Color(0xFFFF6A3D),
    onTertiary = Color(0xFF3A0E00),
    tertiaryContainer = Color(0xFF5A1D0A),
    onTertiaryContainer = Color(0xFFFFDACE),
    error = Color(0xFFFF8A80),
    errorContainer = Color(0xFF6B1410),
    onError = Color(0xFF3B0A06),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF000000),
    onBackground = Color(0xFFF2F2F2),
    surface = Color(0xFF050101),
    onSurface = Color(0xFFF2F2F2),
    surfaceVariant = Color(0xFF1C1012),
    onSurfaceVariant = Color(0xFFBDB3B5),
    outline = Color(0xFF8A2A30),
    outlineVariant = Color(0xFF3A1519),
    inverseSurface = Color(0xFFF2F2F2),
    inverseOnSurface = Color(0xFF050101),
    inversePrimary = Color(0xFFB3000F),
    scrim = Color(0xFF000000),
    surfaceTint = Color(0xFFFF1F2D),
    surfaceContainerLowest = Color(0xFF000000),
    surfaceContainerLow = Color(0xFF080203),
    surfaceContainer = Color(0xFF0E0305),
    surfaceContainerHigh = Color(0xFF14070A),
    surfaceContainerHighest = Color(0xFF1C0B0E),
)

'''
    marker = "// Semantic Colors\n"
    need(s, marker, "Semantic Colors")
    s = s.replace(marker, cyber + marker)

    for old, new in [
        ("val colorConfigType = Color(0xFFf97910) // Orange", "val colorConfigType = Color(0xFFFF2B2B) // Merah"),
        ("val colorFabActive = Color(0xFFf97910) // Orange", "val colorFabActive = Color(0xFFE5121F) // Merah tombol"),
        ("val colorFabInactiveDark = Color(0xFF646464) // Dark Gray", "val colorFabInactiveDark = Color(0xFF2A1316) // Merah gelap"),
        ("val dividerColorDark = Color(0xFF424242) // Dark Gray", "val dividerColorDark = Color(0xFF3A1519) // Garis merah gelap"),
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
    s = s.replace(sh, "                        .shadow(elevation = 10.dp, shape = CircleShape, ambientColor = Color(0xFFFF1F2D), spotColor = Color(0xFFFF1F2D)) // NISA_CYBER\n")
    bg = "                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)\n"
    need(s, bg, "background bar")
    s = s.replace(bg, bg + "                        .border(2.dp, Color(0xFFFF1F2D).copy(alpha = 0.9f), CircleShape)\n")
    ta = "                            textAlign = TextAlign.Start,\n"
    need(s, ta, "textAlign status")
    return s.replace(ta, "                            color = Color(0xFFF2F2F2),\n" + ta)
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

# ---------- 7) Judul "NISA VPN" bergaya logo: NISA perak miring + VPN merah ----------
def appbar(s):
    if "NISA_TITLE" in s:
        return s
    a = "                    Text(text = title)\n"
    need(s, a, "Text(text = title)")
    new = (
        "                    if (title == \"NISA VPN\") { // NISA_TITLE\n"
        "                        Text(\n"
        "                            text = androidx.compose.ui.text.buildAnnotatedString {\n"
        "                                pushStyle(androidx.compose.ui.text.SpanStyle(color = androidx.compose.ui.graphics.Color(0xFFD9DDE3)))\n"
        "                                append(\"NISA \")\n"
        "                                pop()\n"
        "                                pushStyle(androidx.compose.ui.text.SpanStyle(color = androidx.compose.ui.graphics.Color(0xFFFF1F2D)))\n"
        "                                append(\"VPN\")\n"
        "                                pop()\n"
        "                            },\n"
        "                            fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,\n"
        "                            fontWeight = androidx.compose.ui.text.font.FontWeight.ExtraBold\n"
        "                        )\n"
        "                    } else {\n"
        "                        Text(text = title)\n"
        "                    }\n"
    )
    return s.replace(a, new)
patch(f"{java}/ui/compose/Components.kt", appbar)

# ---------- 8) Kartu server: bingkai merah neon tipis ----------
def serverrow(s):
    if "NISA_ROWCARD" in s:
        return s
    a = "            .height(IntrinsicSize.Min)\n            .semantics {\n                if (selectedStateDescription != null) {\n"
    need(s, a, "Row ServerListItem")
    s = s.replace(a, "            .height(IntrinsicSize.Min)\n            .border(1.5.dp, Color(0xFFFF1F2D).copy(alpha = 0.75f), RoundedCornerShape(12.dp)) // NISA_ROWCARD\n            .semantics {\n                if (selectedStateDescription != null) {\n")
    imp = "import androidx.compose.foundation.background\n"
    need(s, imp, "import background")
    s = s.replace(imp, imp + "import androidx.compose.foundation.border\n", 1)
    imp2 = "import androidx.compose.foundation.shape.CircleShape\n"
    need(s, imp2, "import CircleShape")
    return s.replace(imp2, imp2 + "import androidx.compose.foundation.shape.RoundedCornerShape\n", 1)
patch(f"{java}/ui/main/MainServerPager.kt", serverrow)
PY
echo "ui-cyber selesai"
