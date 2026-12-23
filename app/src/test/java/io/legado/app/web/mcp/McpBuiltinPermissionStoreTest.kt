package io.legado.app.web.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class McpBuiltinPermissionStoreTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private fun newFile(): File = File(temp.newFolder(), "builtin-permissions.json")

    private fun realWrite(target: File, bytes: ByteArray): Boolean {
        target.parentFile?.mkdirs()
        return runCatching {
            target.writeBytes(bytes)
            true
        }.getOrDefault(false)
    }

    @Test
    fun initialStateDisablesAllFourTools() {
        val store = McpBuiltinPermissionStore(newFile())
        assertTrue(store.isReadable())
        assertEquals(
            mapOf(
                "save_source" to false,
                "delete_sources" to false,
                "set_cookie" to false,
                "clear_cookies" to false,
            ),
            store.snapshot(),
        )
        McpBuiltinPermissionStore.BUILTIN_TOOLS.forEach { tool ->
            assertEquals(McpBuiltinToolState.DISABLED, store.state(tool))
            assertFalse(store.isEnabled(tool))
        }
    }

    @Test
    fun enablePersistsAcrossStoreInstances() {
        val file = newFile()
        val store = McpBuiltinPermissionStore(file)
        assertTrue(store.setEnabled("save_source", true))
        assertTrue(store.setEnabled("set_cookie", true))
        assertTrue(file.exists())

        val restarted = McpBuiltinPermissionStore(file)
        assertTrue(restarted.isEnabled("save_source"))
        assertTrue(restarted.isEnabled("set_cookie"))
        assertFalse(restarted.isEnabled("delete_sources"))
        assertFalse(restarted.isEnabled("clear_cookies"))
        assertEquals(McpBuiltinToolState.ENABLED, restarted.state("save_source"))
    }

    @Test
    fun revokePersistsAndOverridesEnabledState() {
        val file = newFile()
        val store = McpBuiltinPermissionStore(file)
        assertTrue(store.setEnabled("clear_cookies", true))
        assertTrue(store.isEnabled("clear_cookies"))

        assertTrue(store.setEnabled("clear_cookies", false))
        assertFalse(store.isEnabled("clear_cookies"))

        val restarted = McpBuiltinPermissionStore(file)
        assertFalse(restarted.isEnabled("clear_cookies"))
        assertEquals(McpBuiltinToolState.DISABLED, restarted.state("clear_cookies"))
    }

    @Test
    fun unknownToolNamesAreRejectedAndNeverPersisted() {
        val file = newFile()
        val store = McpBuiltinPermissionStore(file)
        listOf("eval_js", "debug_source", "check_source", "pack_selftest", "get_source").forEach {
            assertFalse(store.setEnabled(it, true))
            assertFalse(store.isEnabled(it))
        }
        assertFalse(file.exists())
    }

    @Test
    fun corruptMainFileFailsClosedAndRejectsWrites() {
        val file = newFile()
        file.writeText("{not-json", Charsets.UTF_8)
        val store = McpBuiltinPermissionStore(file)
        assertFalse(store.isReadable())
        McpBuiltinPermissionStore.BUILTIN_TOOLS.forEach { tool ->
            assertEquals(McpBuiltinToolState.UNAVAILABLE, store.state(tool))
            assertFalse(store.isEnabled(tool))
            assertFalse(store.setEnabled(tool, true))
            assertFalse(store.setEnabled(tool, false))
        }
        assertTrue(store.snapshot().values.none { it })

        // Wrong schema / wrong value types are also corruption.
        file.writeText("""{"schemaVersion":2,"tools":{"save_source":true}}""", Charsets.UTF_8)
        assertFalse(McpBuiltinPermissionStore(file).isReadable())
        file.writeText(
            """{"schemaVersion":1,"tools":{"save_source":"true"}}""",
            Charsets.UTF_8,
        )
        assertFalse(McpBuiltinPermissionStore(file).isReadable())
    }

    @Test
    fun corruptRevocationFileFailsClosed() {
        val file = newFile()
        val store = McpBuiltinPermissionStore(file)
        assertTrue(store.setEnabled("save_source", true))
        val revocation = File(file.parentFile, file.name.removeSuffix(".json") + "-revocations.json")
        revocation.writeText("broken", Charsets.UTF_8)

        val restarted = McpBuiltinPermissionStore(file)
        assertFalse(restarted.isReadable())
        assertFalse(restarted.isEnabled("save_source"))
        assertEquals(McpBuiltinToolState.UNAVAILABLE, restarted.state("save_source"))
    }

    @Test
    fun failedEnableWriteDoesNotEnableMemoryOrDisk() {
        val file = newFile()
        val store = McpBuiltinPermissionStore(file) { _, _ -> false }
        assertFalse(store.setEnabled("save_source", true))
        assertFalse(store.isEnabled("save_source"))
        assertEquals(McpBuiltinToolState.DISABLED, store.state("save_source"))
        assertFalse(file.exists())
    }

    @Test
    fun failedMainWriteOnRevokeIsCoveredByDurableRevocationJournal() {
        val file = newFile()
        val initial = McpBuiltinPermissionStore(file)
        assertTrue(initial.setEnabled("set_cookie", true))

        val failingMain = McpBuiltinPermissionStore(file) { target, bytes ->
            if (target.name == file.name) {
                false
            } else {
                realWrite(target, bytes)
            }
        }
        assertTrue("revocation journal must preserve revoke", failingMain.setEnabled("set_cookie", false))
        assertFalse(failingMain.isEnabled("set_cookie"))

        val restarted = McpBuiltinPermissionStore(file)
        assertFalse("revoked tool must stay disabled after restart", restarted.isEnabled("set_cookie"))
        assertEquals(McpBuiltinToolState.DISABLED, restarted.state("set_cookie"))
    }

    @Test
    fun failedRevocationAndMainWriteReportsFailureAndFailsClosedInProcess() {
        val file = newFile()
        val initial = McpBuiltinPermissionStore(file)
        assertTrue(initial.setEnabled("delete_sources", true))

        val failingAll = McpBuiltinPermissionStore(file) { _, _ -> false }
        assertFalse(failingAll.setEnabled("delete_sources", false))
        assertFalse(
            "failed revoke must not keep allowing the tool in this process",
            failingAll.isEnabled("delete_sources"),
        )
        val otherInstance = McpBuiltinPermissionStore(file)
        assertFalse(otherInstance.isEnabled("delete_sources"))
    }

    @Test
    fun enablingAfterJournalRevocationClearsMarkerOnlyWhenMainWriteSucceeds() {
        val file = newFile()
        val initial = McpBuiltinPermissionStore(file)
        assertTrue(initial.setEnabled("save_source", true))

        val journalOnly = McpBuiltinPermissionStore(file) { target, bytes ->
            if (target.name == file.name) false else realWrite(target, bytes)
        }
        assertTrue(journalOnly.setEnabled("save_source", false))
        assertFalse(McpBuiltinPermissionStore(file).isEnabled("save_source"))

        // Enable with main write failing: marker remains and tool stays off.
        val failingMain = McpBuiltinPermissionStore(file) { target, bytes ->
            if (target.name == file.name) false else realWrite(target, bytes)
        }
        assertFalse(failingMain.setEnabled("save_source", true))
        assertFalse(McpBuiltinPermissionStore(file).isEnabled("save_source"))

        // Enable with working writer clears journal and persists enabled.
        val working = McpBuiltinPermissionStore(file) { target, bytes -> realWrite(target, bytes) }
        assertTrue(working.setEnabled("save_source", true))
        assertTrue(McpBuiltinPermissionStore(file).isEnabled("save_source"))
    }

    @Test
    fun otherJournalRevocationSurvivesSuccessfulRevokeOfAnotherTool() {
        val file = newFile()
        val initial = McpBuiltinPermissionStore(file)
        assertTrue(initial.setEnabled("delete_sources", true))
        assertTrue(initial.setEnabled("set_cookie", true))

        // set_cookie is revoked durably through the journal only (main write fails).
        val journalOnly = McpBuiltinPermissionStore(file) { target, bytes ->
            if (target.name == file.name) false else realWrite(target, bytes)
        }
        assertTrue(journalOnly.setEnabled("set_cookie", false))
        assertFalse(journalOnly.isEnabled("set_cookie"))
        val journal = File(file.parentFile, file.name.removeSuffix(".json") + "-revocations.json")
        assertTrue(journal.exists())

        // Revoking a different tool with a working writer must not drop the
        // other tool's journal entry or overwrite its effective disabled state.
        val working = McpBuiltinPermissionStore(file)
        assertTrue(working.setEnabled("delete_sources", false))

        val journalText = journal.readText(Charsets.UTF_8)
        assertTrue(
            "journal must keep the other tool's revocation",
            journalText.contains("set_cookie"),
        )
        assertFalse(
            "journal must drop the successfully persisted tool",
            journalText.contains("delete_sources"),
        )

        val restarted = McpBuiltinPermissionStore(file)
        assertFalse(
            "journal-revoked tool must stay disabled after restart",
            restarted.isEnabled("set_cookie"),
        )
        assertEquals(McpBuiltinToolState.DISABLED, restarted.state("set_cookie"))
        assertFalse(restarted.isEnabled("delete_sources"))
        assertEquals(McpBuiltinToolState.DISABLED, restarted.state("delete_sources"))
        assertFalse(restarted.isEnabled("save_source"))

        // Once the last journal entry is persisted to the main file, the
        // journal file is removed.
        assertTrue(restarted.setEnabled("set_cookie", false))
        assertFalse("empty revocation journal must be deleted", journal.exists())
        val restartedAgain = McpBuiltinPermissionStore(file)
        assertFalse(restartedAgain.isEnabled("set_cookie"))
        assertFalse(restartedAgain.isEnabled("delete_sources"))
    }

    @Test
    fun crossInstanceConcurrentEnableAndRevokeCannotResurrectTool() {
        val file = newFile()
        val initial = McpBuiltinPermissionStore(file)
        assertTrue(initial.setEnabled("delete_sources", true))

        val enableInWrite = CountDownLatch(1)
        val releaseEnableWrite = CountDownLatch(1)
        val storeEnable = McpBuiltinPermissionStore(file) { target, bytes ->
            if (target.name == file.name) {
                enableInWrite.countDown()
                releaseEnableWrite.await(10, TimeUnit.SECONDS)
            }
            realWrite(target, bytes)
        }
        val revokeInWrite = CountDownLatch(1)
        val storeRevoke = McpBuiltinPermissionStore(file) { target, bytes ->
            if (target.name == file.name) revokeInWrite.countDown()
            realWrite(target, bytes)
        }
        val failure = AtomicReference<Throwable?>(null)
        val enableThread = thread(name = "settings-page-enable") {
            try {
                storeEnable.setEnabled("set_cookie", true)
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }
        var revokeThread: Thread? = null
        try {
            assertTrue(
                "enable thread must reach the write section",
                enableInWrite.await(10, TimeUnit.SECONDS),
            )
            val revokeWorker = thread(name = "mcp-revoke") {
                try {
                    storeRevoke.setEnabled("delete_sources", false)
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }
            revokeThread = revokeWorker
            // While the enable write is paused inside the shared file lock,
            // the revoke from another store instance must not run ahead of it.
            revokeInWrite.await(1, TimeUnit.SECONDS)
            releaseEnableWrite.countDown()
            enableThread.join(10_000)
            revokeWorker.join(10_000)
            assertFalse("settings-page enable thread must finish", enableThread.isAlive)
            assertFalse("mcp revoke thread must finish", revokeWorker.isAlive)
            assertNull("no worker thread may fail", failure.get())
        } finally {
            releaseEnableWrite.countDown()
            enableThread.join(5_000)
            revokeThread?.join(5_000)
        }

        val restarted = McpBuiltinPermissionStore(file)
        assertFalse(
            "tool revoked by the MCP thread must not be resurrected by an interleaved enable",
            restarted.isEnabled("delete_sources"),
        )
        assertEquals(McpBuiltinToolState.DISABLED, restarted.state("delete_sources"))
        assertTrue("the interleaved enable must still persist", restarted.isEnabled("set_cookie"))
    }
}
