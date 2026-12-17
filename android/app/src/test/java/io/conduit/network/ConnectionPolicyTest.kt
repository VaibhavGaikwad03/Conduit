package io.conduit.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionPolicyTest {
    @Test fun correlatesOnlyTheCurrentPingBeforeItsDeadline() {
        val probe = HeartbeatProbe("ping-2", 20_000, legacy = false)
        assertNull(probe.roundTripMs("ping-1", 20_001))
        assertNull(probe.roundTripMs(null, 20_001))
        assertEquals(30L, probe.roundTripMs("ping-2", 20_030))
        assertNull(probe.roundTripMs("ping-2", 30_000))
        assertEquals(30L, HeartbeatProbe("ping-2", 20_000, legacy = true).roundTripMs(null, 20_030))
    }

    @Test fun retryPolicyRequiresAnEligiblePeerAndCapsJitteredBackoff() {
        assertTrue(ConnectionPolicy.canRetry(true, true, false, false, 0))
        assertFalse(ConnectionPolicy.canRetry(false, true, false, false, 0))
        assertFalse(ConnectionPolicy.canRetry(true, false, false, false, 0))
        assertFalse(ConnectionPolicy.canRetry(true, true, true, false, 0))
        assertFalse(ConnectionPolicy.canRetry(true, true, false, true, 0))
        assertFalse(ConnectionPolicy.canRetry(true, true, false, false, ConnectionPolicy.ENDPOINT_LIFETIME_MS))
        assertEquals(800, ConnectionPolicy.retryDelayMs(0, 0.0))
        assertEquals(2_000, ConnectionPolicy.retryDelayMs(1, 0.5))
        assertEquals(30_000, ConnectionPolicy.retryDelayMs(40, 1.0))
        assertTrue(ConnectionPolicy.isSelector("a", "b"))
        assertFalse(ConnectionPolicy.isSelector("b", "a"))
    }
}
