package org.pixelstream

import org.junit.Assert.*
import org.junit.Test

class SessionLifecycleTest {
    @Test fun preservesInitialConnectionGraceAndExpiresInactiveSession() {
        assertFalse(SessionLifecycle.shouldStop(10_000, 10_000, 20_000, 15_000))
        assertFalse(SessionLifecycle.shouldStop(30_000, 14_999, 20_000, 15_000))
        assertTrue(SessionLifecycle.shouldStop(30_000, 15_000, 20_000, 15_000))
    }
}
