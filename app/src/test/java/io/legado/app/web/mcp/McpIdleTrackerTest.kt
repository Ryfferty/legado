package io.legado.app.web.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpIdleTrackerTest {

    private var nowNanos = 1_000_000_000L
    private val tracker = McpIdleTracker { nowNanos }

    @Test
    fun `reset starts the idle countdown`() {
        tracker.reset()
        advanceMinutes(29)
        assertFalse(tracker.isIdleFor(THIRTY_MINUTES_MILLIS))
        advanceMinutes(1)
        assertTrue(tracker.isIdleFor(THIRTY_MINUTES_MILLIS))
    }

    @Test
    fun `active request prevents idle stop regardless of elapsed time`() {
        tracker.reset()
        tracker.onRequestStarted()
        advanceMinutes(120)
        assertTrue(tracker.hasActiveRequests())
        assertFalse(tracker.isIdleFor(THIRTY_MINUTES_MILLIS))
    }

    @Test
    fun `finishing a request restarts the idle countdown`() {
        tracker.reset()
        val request = tracker.onRequestStarted()
        advanceMinutes(60)
        tracker.onRequestFinished(request)
        assertFalse(tracker.hasActiveRequests())
        advanceMinutes(29)
        assertFalse(tracker.isIdleFor(THIRTY_MINUTES_MILLIS))
        advanceMinutes(1)
        assertTrue(tracker.isIdleFor(THIRTY_MINUTES_MILLIS))
    }

    @Test
    fun `activity refresh restarts the idle countdown without active requests`() {
        tracker.reset()
        advanceMinutes(10)
        tracker.onActivity()
        advanceMinutes(29)
        assertFalse(tracker.hasActiveRequests())
        assertFalse(tracker.isIdleFor(THIRTY_MINUTES_MILLIS))
        advanceMinutes(1)
        assertTrue(tracker.isIdleFor(THIRTY_MINUTES_MILLIS))
    }

    @Test
    fun `non positive timeout disables auto stop`() {
        tracker.reset()
        advanceMinutes(24 * 60)
        assertFalse(tracker.isIdleFor(0L))
        assertFalse(tracker.isIdleFor(-1L))
    }

    @Test
    fun `finish from a reset engine does not refresh activity`() {
        tracker.reset()
        val oldRequest = tracker.onRequestStarted()
        tracker.reset()
        advanceMinutes(30)
        tracker.onRequestFinished(oldRequest)
        assertTrue(tracker.isIdleFor(THIRTY_MINUTES_MILLIS))
    }

    @Test
    fun `finish from a reset engine does not consume a new engine request`() {
        tracker.reset()
        val oldRequest = tracker.onRequestStarted()
        tracker.reset()
        tracker.onRequestFinished(oldRequest)

        val newRequest = tracker.onRequestStarted()
        advanceMinutes(120)
        // 旧引擎请求在新引擎请求仍在途时才结束，不能把新请求的计数减掉。
        tracker.onRequestFinished(oldRequest)
        assertTrue(tracker.hasActiveRequests())
        assertFalse(tracker.isIdleFor(THIRTY_MINUTES_MILLIS))

        tracker.onRequestFinished(newRequest)
        assertFalse(tracker.hasActiveRequests())
    }

    private fun advanceMinutes(minutes: Int) {
        nowNanos += minutes * NANOS_PER_MINUTE
    }

    companion object {
        private const val THIRTY_MINUTES_MILLIS = 30L * 60 * 1_000
        private const val NANOS_PER_MINUTE = 60L * 1_000_000_000L
    }
}