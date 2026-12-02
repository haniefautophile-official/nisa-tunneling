package com.v2ray.ang.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SshManagerTest {
    @Test
    fun parallelConnectionsByDefault() {
        assertEquals(SshManager.PARALLEL_CONNS, SshManager.connsFor(slowDns = false, blocked = false))
    }

    @Test
    fun slowDnsAlwaysUsesSingleConnection() {
        assertEquals(1, SshManager.connsFor(slowDns = true, blocked = false))
    }

    @Test
    fun blockedAccountFallsBackToSingleConnection() {
        assertEquals(1, SshManager.connsFor(slowDns = false, blocked = true))
    }

    @Test
    fun exitSoonAfterExtraLoginMeansKicked() {
        assertTrue(SshManager.looksKicked(poolUpAt = 1_000, exitAt = 1_000 + 5_000))
    }

    @Test
    fun exitLongAfterExtraLoginIsNotKicked() {
        assertFalse(SshManager.looksKicked(poolUpAt = 1_000, exitAt = 1_000 + 120_000))
    }

    @Test
    fun noExtraLoginIsNeverKicked() {
        assertFalse(SshManager.looksKicked(poolUpAt = 0, exitAt = 5_000))
    }
}
