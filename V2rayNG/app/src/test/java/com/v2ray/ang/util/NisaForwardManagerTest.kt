package com.v2ray.ang.util

import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NisaForwardManagerTest {
    private fun p(type: EConfigType = EConfigType.VLESS) = ProfileItem(configType = type)

    @Test
    fun plainProfileDoesNotNeedForwarder() {
        assertFalse(NisaForwardManager.needed(p()))
        assertFalse(NisaForwardManager.needed(null))
    }

    @Test
    fun slowDnsAloneDoesNotNeedForwarder() {
        assertFalse(NisaForwardManager.needed(p().apply { slowDnsEnabled = true }))
    }

    @Test
    fun tlsOrPayloadNeedsForwarderForV2rayTypes() {
        for (t in listOf(EConfigType.VLESS, EConfigType.VMESS, EConfigType.TROJAN)) {
            assertTrue(NisaForwardManager.needed(p(t).apply { sshTls = true }))
            assertTrue(NisaForwardManager.needed(p(t).apply { sshPayload = "GET / HTTP/1.1[crlf][crlf]" }))
        }
        assertFalse(NisaForwardManager.needed(p().apply { sshPayload = "   " }))
    }

    @Test
    fun sshAndOtherTypesNeverUseForwarder() {
        assertFalse(NisaForwardManager.needed(p(EConfigType.SSH).apply { sshTls = true; sshPayload = "GET /" }))
        assertFalse(NisaForwardManager.needed(p(EConfigType.SHADOWSOCKS).apply { sshTls = true }))
    }

    @Test
    fun tlsIsHandledByForwarderOnlyWhenTlsMethodIsOn() {
        assertTrue(NisaForwardManager.tlsByForwarder(p().apply { sshTls = true }))
        assertFalse(NisaForwardManager.tlsByForwarder(p().apply { sshPayload = "GET /" }))
    }

    @Test
    fun payloadReplacesHttpUpgradeOnly() {
        val up = p().apply { sshPayload = "GET /vless-up HTTP/1.1[crlf][crlf]"; network = "httpupgrade" }
        assertTrue(NisaForwardManager.payloadDoesUpgrade(up))
        assertFalse(NisaForwardManager.payloadDoesUpgrade(up.copy(network = "ws")))
        assertFalse(NisaForwardManager.payloadDoesUpgrade(up.copy(sshPayload = null)))
        assertFalse(NisaForwardManager.payloadDoesUpgrade(up.copy(configType = EConfigType.SSH)))
    }
}
