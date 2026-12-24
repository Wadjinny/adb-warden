package com.wadjinny.adbwarden

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TcpStateTest {
    private val off = TcpState(enabled = false, paired = true)

    @Test fun lockRequiredBeforeAndDuringSetup() {
        assertTrue(off.copy(enabled = true).requiresLock)
        assertTrue(off.copy(working = true).requiresLock)
    }

    @Test fun disablingOrLosingTrustDoesNotReleaseLockUntilPortCleared() {
        val pending = off.copy(armed = true)
        assertTrue(pending.requiresLock)
        assertTrue(pending.copy(paired = false).requiresLock)
        assertFalse(pending.copy(armed = false).requiresLock)
    }
}
