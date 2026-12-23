package io.legado.app.web.mcp

import io.legado.pack.api.ImportPreview
import io.legado.pack.api.PackManifest
import io.legado.pack.api.RevisionId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class McpImportPreviewStoreTest {

    private val fixedClock = 1_000_000L
    private val tokenCounter = AtomicInteger(0)

    private fun newEntry(
        previewId: String = McpImportPreviewStore.generatePreviewId(),
        sessionId: String = "session-a",
        now: Long = fixedClock,
        ttlMs: Long = McpImportPreviewStore.DEFAULT_TTL_MS,
        manifest: PackManifest = importSimpleManifest(),
        token: String = "tok-secret-${tokenCounter.incrementAndGet()}",
    ): McpImportPreviewEntry = McpImportPreviewEntry(
        previewId = previewId,
        sessionId = sessionId,
        importPreview = ImportPreview(token, manifest, RevisionId.require("c".repeat(64))),
        download = McpImportDownloadSummary(null, null, 12L, "a".repeat(64)),
        oldPackRef = null,
        enabledOnCommit = true,
        requirements = McpImportRequirements(false, false, false),
        risks = emptyList(),
        createdAtEpochMs = now,
        expiresAtEpochMs = now + ttlMs,
    )

    @Test
    fun previewIdsAreRandomOpaqueAndAtMost64Bytes() {
        val ids = HashSet<String>()
        repeat(200) { ids += McpImportPreviewStore.generatePreviewId() }
        assertEquals(200, ids.size)
        ids.forEach { id ->
            assertTrue("opaque hex id expected: $id", id.matches(Regex("[0-9a-f]{48}")))
            assertTrue(id.toByteArray(Charsets.UTF_8).size <= McpImportPreviewStore.MAX_PREVIEW_ID_BYTES)
            assertFalse(id.contains("token"))
        }
        val store = McpImportPreviewStore(clock = { fixedClock })
        val storeId = store.newPreviewId()
        assertTrue(storeId.matches(Regex("[0-9a-f]{48}")))
        assertTrue(storeId.toByteArray(Charsets.UTF_8).size <= McpImportPreviewStore.MAX_PREVIEW_ID_BYTES)
    }

    @Test
    fun addEnforcesPerSessionLimitTwoAndServiceLimitEight() {
        val store = McpImportPreviewStore(clock = { fixedClock })
        val added = ArrayList<McpImportPreviewEntry>()
        fun add(session: String): McpImportCapacityResult {
            val entry = newEntry(sessionId = session)
            added += entry
            return store.add(entry)
        }

        assertEquals(McpImportCapacityResult.Available, add("s1"))
        assertEquals(McpImportCapacityResult.Available, add("s1"))
        assertEquals(
            McpImportCapacityResult.Rejected(McpImportPreviewStore.REASON_SESSION_LIMIT),
            add("s1"),
        )
        assertEquals(2, store.sessionActiveCount("s1"))
        assertEquals(2, store.activeCount())

        listOf("s2", "s3", "s4").forEach { session ->
            assertEquals(McpImportCapacityResult.Available, add(session))
            assertEquals(McpImportCapacityResult.Available, add(session))
        }
        assertEquals(8, store.activeCount())
        assertEquals(
            McpImportCapacityResult.Rejected(McpImportPreviewStore.REASON_SERVICE_LIMIT),
            add("s5"),
        )
        assertEquals(8, store.activeCount())

        assertNotNull(store.removeActive(added.first().previewId))
        assertEquals(7, store.activeCount())
        assertEquals(McpImportCapacityResult.Available, store.checkCapacity("s1"))
        assertEquals(McpImportCapacityResult.Available, add("s5"))
        assertEquals(8, store.activeCount())
        assertEquals(
            McpImportCapacityResult.Rejected(McpImportPreviewStore.REASON_SERVICE_LIMIT),
            add("s5"),
        )

        assertNotNull(store.removeActive(added[3].previewId))
        assertEquals(7, store.activeCount())
        assertEquals(McpImportCapacityResult.Available, add("s5"))
        assertEquals(2, store.sessionActiveCount("s5"))
        assertEquals(8, store.activeCount())
    }

    @Test
    fun expiredEntriesAreCollectedLazilyByOperationsWithoutTimer() {
        var now = fixedClock
        val store = McpImportPreviewStore(clock = { now })
        val entry = newEntry(previewId = "preview-expiring", now = now)
        assertEquals(McpImportCapacityResult.Available, store.add(entry))
        assertEquals(now + McpImportPreviewStore.DEFAULT_TTL_MS, entry.expiresAtEpochMs)
        assertEquals(300_000L, McpImportPreviewStore.DEFAULT_TTL_MS)

        now += 299_999L
        assertTrue(store.removeExpired(now).isEmpty())
        assertEquals(1, store.activeCount())

        // A new operation triggering cleanup leaves the explicitly handled
        // target alone until the caller resolves it.
        now = entry.expiresAtEpochMs
        assertTrue(store.removeExpired(now, exceptPreviewId = entry.previewId).isEmpty())
        assertEquals(1, store.activeCount())

        val removed = store.removeExpired(now)
        assertEquals(1, removed.size)
        assertSame(entry, removed.first())
        assertEquals(0, store.activeCount())
        assertTrue(store.removeExpired(now).isEmpty())

        assertEquals(
            McpImportCapacityResult.Available,
            store.add(newEntry(previewId = "preview-next", now = now)),
        )
        assertEquals(1, store.activeCount())
    }

    @Test
    fun peekAndClaimForCommitEnforceSessionExpiryAndSingleUse() {
        var now = fixedClock
        val store = McpImportPreviewStore(clock = { now })
        val entry = newEntry(previewId = "p1", sessionId = "sA", now = now)
        assertEquals(McpImportCapacityResult.Available, store.add(entry))

        val peekOwn = store.peekForCommit("sA", "p1", now)
        assertTrue(peekOwn is McpImportTakeResult.Taken)
        assertSame(entry, (peekOwn as McpImportTakeResult.Taken).entry)
        assertEquals(1, store.activeCount())

        assertTrue(store.peekForCommit("sB", "p1", now) is McpImportTakeResult.ForeignActive)
        assertTrue(store.claimForCommit("sB", "p1", now) is McpImportTakeResult.ForeignActive)
        assertEquals(1, store.activeCount())

        val claimed = store.claimForCommit("sA", "p1", now)
        assertTrue(claimed is McpImportTakeResult.Taken)
        assertSame(entry, (claimed as McpImportTakeResult.Taken).entry)
        assertEquals(0, store.activeCount())
        assertEquals(McpImportTakeResult.NotFound, store.claimForCommit("sA", "p1", now))
        assertEquals(McpImportTakeResult.NotFound, store.peekForCommit("sA", "p1", now))

        val expiring = newEntry(previewId = "p2", sessionId = "sA", now = now)
        assertEquals(McpImportCapacityResult.Available, store.add(expiring))
        now = expiring.expiresAtEpochMs
        val expired = store.peekForCommit("sA", "p2", now)
        assertTrue(expired is McpImportTakeResult.Expired)
        assertSame(expiring, (expired as McpImportTakeResult.Expired).entry)
        assertEquals(0, store.activeCount())

        val discarded = newEntry(previewId = "p3", sessionId = "sA", now = now)
        assertEquals(McpImportCapacityResult.Available, store.add(discarded))
        assertTrue(store.takeForDiscard("sA", "p3", now) is McpImportTakeResult.Taken)
        assertEquals(McpImportTakeResult.AlreadyDiscarded, store.peekForCommit("sA", "p3", now))
        assertEquals(McpImportTakeResult.AlreadyDiscarded, store.claimForCommit("sA", "p3", now))
        assertEquals(McpImportTakeResult.NotFound, store.peekForCommit("sB", "p3", now))
    }

    @Test
    fun discardLookupSeparatesActiveIdempotentForeignAndExpired() {
        var now = fixedClock
        val store = McpImportPreviewStore(clock = { now })
        val active = newEntry(previewId = "pa", sessionId = "sA", now = now)
        assertEquals(McpImportCapacityResult.Available, store.add(active))

        assertTrue(store.takeForDiscard("sB", "pa", now) is McpImportTakeResult.ForeignActive)
        assertEquals(1, store.activeCount())

        val taken = store.takeForDiscard("sA", "pa", now)
        assertTrue(taken is McpImportTakeResult.Taken)
        assertSame(active, (taken as McpImportTakeResult.Taken).entry)
        assertEquals(0, store.activeCount())
        assertEquals(McpImportTakeResult.AlreadyDiscarded, store.takeForDiscard("sA", "pa", now))
        assertEquals(McpImportTakeResult.NotFound, store.takeForDiscard("sB", "pa", now))
        assertEquals(McpImportTakeResult.NotFound, store.takeForDiscard("sA", "unknown", now))

        val expiring = newEntry(previewId = "pe", sessionId = "sC", now = now)
        assertEquals(McpImportCapacityResult.Available, store.add(expiring))
        now = expiring.expiresAtEpochMs
        val expiredOwn = store.takeForDiscard("sC", "pe", now)
        assertTrue(expiredOwn is McpImportTakeResult.Expired)
        assertSame(expiring, (expiredOwn as McpImportTakeResult.Expired).entry)
        assertEquals(0, store.activeCount())

        val expiringForeign = newEntry(previewId = "pe2", sessionId = "sC", now = now)
        assertEquals(McpImportCapacityResult.Available, store.add(expiringForeign))
        now += McpImportPreviewStore.DEFAULT_TTL_MS
        val expiredForeign = store.takeForDiscard("sD", "pe2", now)
        assertTrue(expiredForeign is McpImportTakeResult.Expired)
        assertSame(expiringForeign, (expiredForeign as McpImportTakeResult.Expired).entry)
        assertEquals(0, store.activeCount())
        assertEquals(McpImportTakeResult.NotFound, store.takeForDiscard("sC", "pe2", now))
    }

    @Test
    fun redCardsAreBoundedAndEntriesNeverRenderTokenInToString() {
        val store = McpImportPreviewStore(clock = { fixedClock })
        val sentinel = "TOKEN-SENTINEL-0123456789"
        val entry = newEntry(
            previewId = "preview-1",
            sessionId = "session-a",
            token = sentinel,
        )
        val rendered = entry.toString()
        assertFalse("toString must not leak the prepare token", rendered.contains(sentinel))
        assertFalse(rendered.contains("tok-"))
        assertTrue(rendered.contains("preview-1"))
        assertTrue(rendered.contains("demo.simple"))
        assertEquals(sentinel, entry.previewToken)

        repeat(40) { index ->
            store.recordCleanupFailure(
                previewId = "p-$index",
                message = "failure-$index",
                atEpochMs = fixedClock + index,
            )
        }
        val cards = store.cleanupRedCards()
        assertEquals(32, cards.size)
        assertEquals("p-8", cards.first().previewId)
        assertEquals("p-39", cards.last().previewId)
        assertEquals("failure-39", cards.last().message)
        assertEquals(fixedClock + 39, cards.last().atEpochMs)
        assertFalse(cards.any { it.message.contains(sentinel) })
    }

    @Test
    fun releaseSessionAndAbsentSessionCleanupReturnEntriesAndDropTombstones() {
        val store = McpImportPreviewStore(clock = { fixedClock })
        val a1 = newEntry(previewId = "a1", sessionId = "sA")
        val a2 = newEntry(previewId = "a2", sessionId = "sA")
        val b1 = newEntry(previewId = "b1", sessionId = "sB")
        val c1 = newEntry(previewId = "c1", sessionId = "sC")
        val c2 = newEntry(previewId = "c2", sessionId = "sC")
        listOf(a1, a2, b1, c1, c2).forEach {
            assertEquals(McpImportCapacityResult.Available, store.add(it))
        }

        assertTrue(store.takeForDiscard("sA", "a1", fixedClock) is McpImportTakeResult.Taken)
        assertEquals(McpImportTakeResult.AlreadyDiscarded, store.takeForDiscard("sA", "a1", fixedClock))

        val released = store.releaseSession("sA")
        assertEquals(listOf(a2.previewId), released.map { it.previewId })
        assertSame(a2, released.first())
        assertEquals(McpImportTakeResult.NotFound, store.takeForDiscard("sA", "a1", fixedClock))
        assertEquals(3, store.activeCount())

        val absentRemoved = store.removeSessionsAbsent(present = { session -> session == "sB" })
        assertEquals(setOf(c1.previewId, c2.previewId), absentRemoved.map { it.previewId }.toSet())
        assertSame(b1, store.findActive("b1"))
        assertEquals(1, store.activeCount())

        val c3 = newEntry(previewId = "c3", sessionId = "sC")
        assertEquals(McpImportCapacityResult.Available, store.add(c3))
        assertTrue(
            store.removeSessionsAbsent(
                present = { session -> session == "sB" },
                exceptPreviewId = "c3",
            ).isEmpty()
        )
        assertSame(c3, store.findActive("c3"))

        assertTrue(store.takeForDiscard("sB", "b1", fixedClock) is McpImportTakeResult.Taken)
        val releasedC = store.releaseSession("sC")
        assertEquals(listOf(c3.previewId), releasedC.map { it.previewId })
        // Only the sB tombstone remains; the absent-session pass drops it.
        assertTrue(store.removeSessionsAbsent(present = { false }).isEmpty())
        assertEquals(McpImportTakeResult.NotFound, store.takeForDiscard("sB", "b1", fixedClock))
    }
}
