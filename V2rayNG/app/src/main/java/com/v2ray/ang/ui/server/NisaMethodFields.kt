package com.v2ray.ang.ui.server

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.ui.compose.FormDropdownField
import com.v2ray.ang.ui.compose.FormTextField

/** Pilihan versi TLS penerus. "Default" = ikut negosiasi (TLS 1.2/1.3). */
private val TLS_VERSION_OPTIONS = listOf("Default", "TLS 1.2", "TLS 1.3")

private fun tlsVersionLabel(v: String?) = when (v) {
    "1.2" -> "TLS 1.2"
    "1.3" -> "TLS 1.3"
    else -> "Default"
}

private fun tlsVersionValue(label: String) = when (label) {
    "TLS 1.2" -> "1.2"
    "TLS 1.3" -> "1.3"
    else -> null
}

/**
 * Status blok "Metode" untuk profil VLESS/VMess/Trojan: Payload, TLS, dan SlowDNS bisa dipilih sekaligus.
 * Payload dan TLS dijalankan penerus lokal (lihat NisaForwardManager); SlowDNS memakai dnstt seperti sebelumnya.
 */
class NisaMethodState(
    val slowDns: SlowDnsFormState,
    val payloadOn: MutableState<Boolean>,
    val payload: MutableState<String>,
    val proxy: MutableState<String>,
    val tlsOn: MutableState<Boolean>,
    val sni: MutableState<String>,
    val tlsVersion: MutableState<String>,
    val insecure: MutableState<Boolean>,
) {
    /** Pesan galat untuk toast, atau null jika isian lengkap. */
    fun validate(): String? = when {
        !slowDns.isValid() -> "NS Domain dan Public Key SlowDNS wajib diisi"
        payloadOn.value && payload.value.isBlank() -> "Payload kustom wajib diisi (atau matikan metode Payload)"
        else -> null
    }

    /** Tulis isi form ke profil sebelum disimpan. Metode yang mati membersihkan kolomnya. */
    fun applyTo(c: ProfileItem) {
        slowDns.applyTo(c)
        c.sshPayload = if (payloadOn.value) payload.value.trim().ifEmpty { null } else null
        // Proxy jarak jauh hanya bisa dipakai tanpa SlowDNS (sambungan SlowDNS keluar lewat server DNS, bukan proxy)
        c.sshProxy = if (payloadOn.value && !slowDns.enabled) proxy.value.trim().ifEmpty { null } else null
        c.sshTls = tlsOn.value
        c.sshSni = if (tlsOn.value) sni.value.trim().ifEmpty { null } else null
        c.sshTlsVer = if (tlsOn.value) tlsVersionValue(tlsVersion.value) else null
        c.sshInsecure = if (tlsOn.value && !insecure.value) false else null
    }
}

@Composable
fun rememberNisaMethodState(initial: ProfileItem): NisaMethodState {
    val slowDns = rememberSlowDnsFormState(initial)
    val payloadOn = rememberSaveable { mutableStateOf(!initial.sshPayload.isNullOrBlank()) }
    val payload = rememberSaveable { mutableStateOf(initial.sshPayload ?: "") }
    val proxy = rememberSaveable { mutableStateOf(initial.sshProxy ?: "") }
    val tlsOn = rememberSaveable { mutableStateOf(initial.sshTls) }
    val sni = rememberSaveable { mutableStateOf(initial.sshSni ?: "") }
    val tlsVersion = rememberSaveable { mutableStateOf(tlsVersionLabel(initial.sshTlsVer)) }
    val insecure = rememberSaveable { mutableStateOf(initial.sshInsecure != false) }
    return NisaMethodState(slowDns, payloadOn, payload, proxy, tlsOn, sni, tlsVersion, insecure)
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
    )
}

/** Blok Metode (chip Payload / TLS / SlowDNS) beserta isian tiap metode yang aktif. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NisaMethodFields(state: NisaMethodState) {
    SectionTitle("Metode")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FilterChip(
            selected = state.payloadOn.value,
            onClick = { state.payloadOn.value = !state.payloadOn.value },
            label = { Text("Payload") }
        )
        FilterChip(
            selected = state.tlsOn.value,
            onClick = { state.tlsOn.value = !state.tlsOn.value },
            label = { Text("TLS") }
        )
        FilterChip(
            selected = state.slowDns.enabled,
            onClick = { state.slowDns.enabled = !state.slowDns.enabled },
            label = { Text("SlowDNS") }
        )
    }

    if (state.slowDns.enabled) {
        SectionTitle("SlowDNS")
        SlowDnsDetailFields(state.slowDns)
    }

    if (state.payloadOn.value) {
        SectionTitle("Payload")
        FormTextField(
            label = "Payload kustom",
            value = state.payload.value,
            onValueChange = { state.payload.value = it },
            placeholder = "GET /vless-up HTTP/1.1[crlf]Host: [host][crlf]Connection: Upgrade[crlf]Upgrade: websocket[crlf][crlf]",
            supportingText = "Placeholder: [crlf] [lf] [cr] [host] [port] [host_port] [protocol] [ua] [split]. " +
                "Dengan transport HTTPUpgrade, payload yang mengirim upgrade (balasan 101 dibaca aplikasi), jadi Xray otomatis memakai TCP mentah."
        )
        if (!state.slowDns.enabled) {
            FormTextField(
                label = "Proxy jarak jauh ([user:pass@]host:port)",
                value = state.proxy.value,
                onValueChange = { state.proxy.value = it },
                supportingText = "Kosong = langsung ke server. Tidak dipakai bila SlowDNS aktif."
            )
        }
    }

    if (state.tlsOn.value) {
        SectionTitle("TLS")
        FormTextField(
            label = "SNI (kosong = pakai alamat server)",
            value = state.sni.value,
            onValueChange = { state.sni.value = it }
        )
        FormDropdownField(
            "Versi TLS",
            state.tlsVersion.value,
            TLS_VERSION_OPTIONS,
            { state.tlsVersion.value = it }
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "Izinkan koneksi tidak aman (lewati verifikasi sertifikat). Aktifkan hanya jika Anda memercayai server.",
                modifier = Modifier.weight(1f).padding(end = 12.dp),
                style = MaterialTheme.typography.bodyMedium
            )
            Switch(checked = state.insecure.value, onCheckedChange = { state.insecure.value = it })
        }
    }
}
