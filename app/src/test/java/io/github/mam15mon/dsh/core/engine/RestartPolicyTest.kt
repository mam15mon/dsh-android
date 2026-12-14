package io.github.mam15mon.dsh.core.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RestartPolicyTest {
    private var now = 0L
    private val policy = RestartPolicy { now }

    @Test fun thirdFailureOpensBreaker() {
        assertEquals(1_000L, policy.recordFailure())
        assertEquals(2_000L, policy.recordFailure())
        assertFalse(policy.open)
        assertNull(policy.recordFailure())
        assertTrue(policy.open)
        assertEquals(3, policy.recentFailures)
    }

    @Test fun failedTrialAfterWindowDoesNotScheduleAutomaticRestart() {
        repeat(3) { policy.recordFailure() }
        now += RestartPolicy.WINDOW_MS + 1
        assertNull(policy.recordFailure())
        assertTrue(policy.open)
    }

    @Test fun stableRunClosesBreakerAndResetsBackoff() {
        repeat(3) { policy.recordFailure() }
        now += RestartPolicy.STABLE_MS
        policy.recordHealthy()
        assertFalse(policy.open)
        assertEquals(0, policy.recentFailures)
        assertEquals(1_000L, policy.recordFailure())
    }

    @Test fun failuresExpireBeforeBreakerOpens() {
        repeat(2) { policy.recordFailure() }
        now += RestartPolicy.WINDOW_MS + 1
        assertEquals(1_000L, policy.recordFailure())
        assertFalse(policy.open)
    }
}
