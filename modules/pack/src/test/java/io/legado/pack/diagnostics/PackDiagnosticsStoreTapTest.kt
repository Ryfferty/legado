package io.legado.pack.diagnostics

import io.legado.pack.api.DiagnosticEvent
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackDiagnosticListener
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackId
import io.legado.pack.api.PackLogLevel
import io.legado.pack.api.PackRef
import io.legado.pack.api.RevisionId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Batch 9, O4 (W3-I): the live tap of [PackDiagnosticsStore].
 *
 * The tap is what feeds `subscribe_app_events(topics=[pack])`. It must be a
 * pure side channel of the ring: listeners are told about an event only once
 * the event is committed and the ring lock is released, on the thread that
 * recorded it, in registration order, with a copy they cannot use to change
 * the ring; a misbehaving listener must never fail the record or disturb
 * the ring or the other listeners; and a listener is removed by identity.
 */
class PackDiagnosticsStoreTapTest {

    private fun ref(id: String): PackRef = PackRef(
        id = PackId.require(id),
        revision = RevisionId.require("b".repeat(64)),
        epoch = 2L,
    )

    private class RecordingListener : PackDiagnosticListener {
        val events = CopyOnWriteArrayList<DiagnosticEvent>()
        val threads = CopyOnWriteArrayList<Thread>()

        override fun onDiagnosticEvent(event: DiagnosticEvent) {
            events += event
            threads += Thread.currentThread()
        }
    }

    @Test
    fun listenersAreNotifiedInOrderAfterTheRecordLeavesTheStoreLock() {
        val store = PackDiagnosticsStore()
        val first = RecordingListener()
        val second = RecordingListener()
        assertTrue(store.addDiagnosticListener(first))
        assertTrue(store.addDiagnosticListener(second))

        // From inside a listener the ring already holds the event, and the
        // ring lock is free: another thread can read the store while the
        // notification is still running (it would block behind the monitor
        // if the store still held it).
        val seenFromAnotherThread = AtomicReference<List<DiagnosticEvent>>()
        val otherThreadStillBlocked = AtomicReference<Boolean>()
        val probe = PackDiagnosticListener { event ->
            val reader = Thread {
                seenFromAnotherThread.set(store.snapshot(null, 50))
            }
            reader.isDaemon = true
            reader.start()
            reader.join(TimeUnit.SECONDS.toMillis(5))
            otherThreadStillBlocked.set(reader.isAlive)
            // The event this listener was told about is already committed.
            assertTrue(store.snapshot(null, 50).contains(event))
        }
        assertTrue(store.addDiagnosticListener(probe))

        val recordingThread = Thread.currentThread()
        val messages = listOf("first event", "second event", "third event")
        messages.forEach { message ->
            store.record(
                packRef = ref("tap.pack"),
                requestId = "req-$message",
                code = PackErrorCode.IO_FAILED,
                message = message,
                path = "commands.fail",
                details = mapOf("k1" to "v1", "k2" to "v2"),
            )
        }

        // Every listener saw every event, once, in record order, on the
        // thread that recorded it.
        for (listener in listOf(first, second)) {
            assertEquals(messages, listener.events.map { it.message })
            assertEquals(3, listener.threads.size)
            assertTrue(listener.threads.all { it === recordingThread })
        }
        assertFalse("the ring lock must be free while a listener runs", otherThreadStillBlocked.get() == true)
        assertEquals(
            messages,
            seenFromAnotherThread.get().map { it.message },
        )

        // The notified events are exactly the ring's events, as copies.
        val ring = store.snapshot(null, 50)
        assertEquals(ring, first.events)
        assertEquals(ring, second.events)
        assertEquals("req-second event", first.events[1].requestId)
        assertEquals(PackErrorCode.IO_FAILED, first.events[1].code)
        assertEquals("tap.pack", first.events[1].packRef?.id?.value)
        assertEquals("commands.fail", first.events[1].path)
        assertEquals(mapOf("k1" to "v1", "k2" to "v2"), first.events[1].details)
        assertNotSame("a listener must not hold the ring's details map", ring[1].details, first.events[1].details)
        assertEquals(ring[1].details, first.events[1].details)

        // recordDiagnostic goes through the same record path.
        store.recordDiagnostic(ref("tap.pack"), "req-diag", PackDiagnostic(PackErrorCode.TIMEOUT, "timed out"))
        assertEquals(4, first.events.size)
        assertEquals("timed out", first.events.last().message)
        assertEquals(PackErrorCode.TIMEOUT, first.events.last().code)
    }

    @Test
    fun aFailingListenerIsIsolatedAndLeavesTheRingAndOtherListenersIntact() {
        val store = PackDiagnosticsStore(maxGlobalEvents = 10)
        val seenByThrowing = CopyOnWriteArrayList<String>()
        val throwing = PackDiagnosticListener { event ->
            seenByThrowing += event.message
            throw IllegalStateException("listener exploded for ${event.message}")
        }
        val errorThrowing = PackDiagnosticListener { event ->
            throw AssertionError("listener asserted for ${event.message}")
        }
        val healthy = RecordingListener()
        assertTrue(store.addDiagnosticListener(throwing))
        assertTrue(store.addDiagnosticListener(errorThrowing))
        assertTrue(store.addDiagnosticListener(healthy))

        // Recording never propagates a listener failure (exception or error),
        // and a listener that failed once is still told about the next event.
        for (message in listOf("one", "two")) {
            store.record(ref("tap.pack"), null, null, message)
        }
        assertEquals(listOf("one", "two"), seenByThrowing)
        assertEquals(listOf("one", "two"), healthy.events.map { it.message })

        // The ring is unaffected by the tap.
        val ring = store.snapshot(null, 50)
        assertEquals(2, ring.size)
        assertEquals(listOf("one", "two"), ring.map { it.message })
        assertEquals(ring, healthy.events)

        // The same holds for the blank-message fallback and the per-pack ring.
        store.record(null, null, PackErrorCode.IO_FAILED, "")
        assertEquals(3, healthy.events.size)
        assertEquals(PackErrorCode.IO_FAILED.wire, healthy.events.last().message)
        assertEquals(3, store.snapshot(null, 50).size)
        assertEquals(listOf("one", "two"), store.snapshot(ref("tap.pack").id, 50).map { it.message })
        assertEquals(3, store.diagnosticListenerCount())
    }

    @Test
    fun listenersAreRemovedByIdentityWithoutChangingSnapshots() {
        val store = PackDiagnosticsStore(maxGlobalEvents = 4, maxPerPackEvents = 2)
        store.record(ref("tap.pack"), null, PackErrorCode.TIMEOUT, "before any listener", level = PackLogLevel.WARN)

        // Notification order is registration order; each listener is an
        // identity of its own.
        val order = CopyOnWriteArrayList<String>()
        val a = PackDiagnosticListener { order += "a:${it.message}" }
        val b = PackDiagnosticListener { order += "b:${it.message}" }
        val probe = PackDiagnosticListener { order += "probe:${it.message}" }

        // Registration is idempotent by identity.
        assertTrue(store.addDiagnosticListener(a))
        assertFalse("the same listener is registered only once", store.addDiagnosticListener(a))
        assertTrue(store.addDiagnosticListener(b))
        assertTrue(store.addDiagnosticListener(probe))
        assertEquals(3, store.diagnosticListenerCount())

        store.record(ref("tap.pack"), null, null, "ordered")
        assertEquals(listOf("a:ordered", "b:ordered", "probe:ordered"), order)

        // Removing one listener never touches another.
        assertTrue(store.removeDiagnosticListener(a))
        assertFalse("a second removal is a no-op", store.removeDiagnosticListener(a))
        assertEquals(2, store.diagnosticListenerCount())
        order.clear()
        store.record(ref("tap.pack"), null, null, "after a is gone")
        assertEquals(listOf("b:after a is gone", "probe:after a is gone"), order)

        // Removing a listener does not alter the ring.
        val before = store.snapshot(null, 50)
        assertEquals(3, before.size)
        assertTrue(store.removeDiagnosticListener(probe))
        assertEquals(before, store.snapshot(null, 50))

        // With no listener left the store still records and nothing is told.
        assertTrue(store.removeDiagnosticListener(b))
        assertEquals(0, store.diagnosticListenerCount())
        assertFalse(store.removeDiagnosticListener(PackDiagnosticListener {}))
        order.clear()
        store.record(ref("tap.pack"), null, PackErrorCode.IO_FAILED, "nobody is listening")
        assertTrue(order.isEmpty())
        val global = store.snapshot(null, 50)
        assertEquals(4, global.size)
        assertEquals("nobody is listening", global.last().message)
        // Per-pack bound (2) is unchanged by the tap.
        assertEquals(
            listOf("after a is gone", "nobody is listening"),
            store.snapshot(ref("tap.pack").id, 50).map { it.message },
        )
    }
}
