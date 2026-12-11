package io.legado.pack.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Locks the bounded execution policy of one pack worker: the default
 * 10,000 / 30,000 / queue 1 / 2,000 values and the `timeoutFor` cap semantics
 * on that default policy.
 *
 * `CancellationAndDeadlineTest` already proves the same cap logic with custom
 * parameters (1,000 / 5,000); this class only pins the defaults and the
 * default-policy boundary so a silent default change cannot slip through.
 */
class PackExecutionPolicyContractTest {

    @Test
    fun defaultPolicyCarriesTheDocumentedBounds() {
        val policy = PackExecutionPolicy()

        assertEquals(10_000L, policy.defaultTimeoutMs)
        assertEquals(30_000L, policy.hardTimeoutMs)
        assertEquals(1, policy.queueCapacity)
        assertEquals(2_000L, policy.closeTimeoutMs)
    }

    @Test
    fun defaultPolicyCapsRequestedTimeouts() {
        val policy = PackExecutionPolicy()

        assertEquals("a missing request uses the default timeout", 10_000L, policy.timeoutFor(null))
        assertEquals("a request above the hard timeout is capped", 30_000L, policy.timeoutFor(99_999_999L))
        assertEquals("a request exactly at the hard timeout is kept", 30_000L, policy.timeoutFor(30_000L))
        assertEquals("a request below the hard timeout is kept", 1L, policy.timeoutFor(1L))
        assertThrows(IllegalArgumentException::class.java) {
            policy.timeoutFor(0L)
            Unit
        }
        assertThrows(IllegalArgumentException::class.java) {
            policy.timeoutFor(-1L)
            Unit
        }
    }

    @Test
    fun invalidPolicyBoundsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            PackExecutionPolicy(defaultTimeoutMs = 20_000L, hardTimeoutMs = 10_000L)
            Unit
        }
        assertThrows(IllegalArgumentException::class.java) {
            PackExecutionPolicy(defaultTimeoutMs = 0L)
            Unit
        }
        assertThrows(IllegalArgumentException::class.java) {
            PackExecutionPolicy(queueCapacity = 0)
            Unit
        }
        assertThrows(IllegalArgumentException::class.java) {
            PackExecutionPolicy(queueCapacity = 65)
            Unit
        }
        assertThrows(IllegalArgumentException::class.java) {
            PackExecutionPolicy(hardTimeoutMs = 600_001L)
            Unit
        }
        assertThrows(IllegalArgumentException::class.java) {
            PackExecutionPolicy(hardTimeoutMs = 10_000L, closeTimeoutMs = 10_001L)
            Unit
        }
    }
}