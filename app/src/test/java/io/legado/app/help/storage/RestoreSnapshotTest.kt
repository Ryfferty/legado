package io.legado.app.help.storage

import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * 恢复失败不破坏现有数据的 JVM 行为测试（不依赖 Android 运行时）：
 * - 配置文件原子替换：复制失败时原文件保持不变；
 * - 快照回滚：文件、偏好在数据表事务失败时恢复到恢复前的内容；
 * - 提交顺序：事务失败（含取消）时回滚并抛出原因，事务提交后收尾步骤出错不再向外抛出。
 *
 * 数据库事务本身的原子性由 Room 的 `withTransaction` 保证，这里用一个“异常即撤销”的内存表
 * 模拟事务体，用来观察提交失败时 [restoreWithSnapshot] 对非数据库数据的处理。
 */
class RestoreSnapshotTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun aConfigFileIsReplacedOnlyAfterTheBackupCopyIsComplete() {
        val directory = temporary.newFolder()
        val target = directory.resolve("themeConfig.json").apply { writeText("current") }
        val source = directory.resolve("backup/themeConfig.json").apply {
            parentFile!!.mkdirs()
            writeText("restored")
        }

        replaceFileAtomically(target, source)

        assertEquals("restored", target.readText())
        assertEquals(listOf(target), directory.listFiles()!!.filter { it.isFile }.toList())
    }

    @Test
    fun aMissingBackupFileLeavesTheCurrentConfigUntouched() {
        val directory = temporary.newFolder()
        val target = directory.resolve("themeConfig.json").apply { writeText("current") }
        val missing = directory.resolve("backup/themeConfig.json")

        assertThrows(IOException::class.java) { replaceFileAtomically(target, missing) }

        assertEquals("current", target.readText())
        assertEquals(listOf(target), directory.listFiles()!!.toList())
    }

    @Test
    fun aBackupCopyThatFailsHalfwayLeavesTheCurrentConfigUntouched() {
        val directory = temporary.newFolder()
        val target = directory.resolve("readConfig.json").apply { writeText("current") }

        assertThrows(IOException::class.java) {
            writeAtomically(target) { output ->
                output.write("res".toByteArray())
                throw IOException("disk full")
            }
        }

        assertEquals("current", target.readText())
        // 半成品临时文件被清理，目录里只剩原文件
        assertEquals(listOf(target), directory.listFiles()!!.toList())
    }

    @Test
    fun rollbackWritesBackThePreviousConfigAndRemovesOneThatDidNotExist() {
        val directory = temporary.newFolder()
        val current = directory.resolve("files/themeConfig.json").apply {
            parentFile!!.mkdirs()
            writeText("current")
        }
        val backup = directory.resolve("backup").apply { mkdirs() }
        val snapshot = RestoreStateSnapshot { _, error -> throw AssertionError(error) }

        snapshot.replaceFile(current, backup.resolve("themeConfig.json").apply { writeText("restored") })
        val created = directory.resolve("files/shareReadConfig.json")
        snapshot.replaceFile(created, backup.resolve("shareReadConfig.json").apply { writeText("new") })
        assertEquals("restored", current.readText())
        assertEquals("new", created.readText())

        snapshot.rollback()

        assertEquals("current", current.readText())
        assertFalse(created.exists())
        // 回滚用同样的方式写回，目录里不留下临时文件
        assertEquals(listOf(current), directory.resolve("files").listFiles()!!.toList())
    }

    @Test
    fun rollbackRestoresEveryPreferenceValueIncludingRemovedAndAddedKeys() {
        val preferences = FakePreferences().apply {
            edit().putString("reader", "old").putInt("fontSize", 18).putBoolean("night", true)
                .putStringSet("styles", mutableSetOf("a", "b")).putLong("lastRead", 7L).commit()
        }
        val snapshot = RestoreStateSnapshot { _, error -> throw AssertionError(error) }
        val other = FakePreferences()

        snapshot.editPreferences(preferences) {
            putString("reader", "restored")   // 改动
            remove("fontSize")                // 删除
            putBoolean("added", false)        // 新增
            putStringSet("styles", mutableSetOf("c"))
        }
        snapshot.editPreferences(other) { putString("untouched", "value") }
        assertEquals("restored", preferences.getString("reader", null))

        snapshot.rollback()

        assertEquals(
            mapOf(
                "reader" to "old",
                "fontSize" to 18,
                "night" to true,
                "styles" to mutableSetOf("a", "b"),
                "lastRead" to 7L,
            ),
            preferences.all,
        )
        assertFalse(other.contains("untouched"))
        // 回滚之后快照结束，再回滚不会重复执行
        snapshot.rollback()
        assertEquals("old", preferences.getString("reader", null))
    }

    @Test
    fun aFailedDatabaseTransactionRollsBackConfigAndPreferences() = runTest {
        val directory = temporary.newFolder()
        val config = directory.resolve("files/themeConfig.json").apply {
            parentFile!!.mkdirs()
            writeText("current")
        }
        val backupConfig = directory.resolve("backup/themeConfig.json").apply {
            parentFile!!.mkdirs()
            writeText("restored")
        }
        val preferences = FakePreferences().apply { edit().putString("reader", "old").commit() }
        val table = FakeTable()
        var released = false
        var afterCommit = 0
        val snapshot = RestoreStateSnapshot { _, error -> throw AssertionError(error) }
        val failure = IOException("database full")

        val thrown = expectThrows(IOException::class.java) {
            restoreWithSnapshot(
                snapshot = snapshot,
                applyNonDatabase = {
                    snapshot.replaceFile(config, backupConfig)
                    snapshot.editPreferences(preferences) { putString("reader", "restored") }
                },
                commitDatabase = { checkCancelled ->
                    table.transaction {
                        table.rows += "inserted"
                        throw failure
                    }
                },
                afterCommit = {
                    afterCommit++
                    snapshot.onCommit { released = true }
                },
                onAfterCommitFailure = { throw AssertionError(it) },
            )
        }

        // 异常跨越 withContext 边界时协程会复制一份用于堆栈恢复，复制件的 cause 仍是原异常
        assertTrue(thrown === failure || thrown.cause === failure)
        assertEquals("current", config.readText())
        assertEquals("old", preferences.getString("reader", null))
        assertEquals(setOf("existing-row"), table.rows)
        assertEquals(0, afterCommit)
        assertFalse(released)
    }

    @Test
    fun aFailureWhileApplyingConfigRollsBackWhatWasAlreadyApplied() = runTest {
        val directory = temporary.newFolder()
        val backup = directory.resolve("backup").apply { mkdirs() }
        val first = directory.resolve("files/readConfig.json").apply {
            parentFile!!.mkdirs()
            writeText("current")
        }
        val second = directory.resolve("files/shareReadConfig.json").apply { writeText("current") }
        val snapshot = RestoreStateSnapshot { _, error -> throw AssertionError(error) }
        var committed = false

        expectThrows(IOException::class.java) {
            restoreWithSnapshot(
                snapshot = snapshot,
                applyNonDatabase = {
                    snapshot.replaceFile(first, backup.resolve("readConfig.json").apply { writeText("restored") })
                    throw IOException("cannot copy shareReadConfig.json")
                },
                commitDatabase = { committed = true },
                afterCommit = {},
                onAfterCommitFailure = { throw AssertionError(it) },
            )
        }

        assertEquals("current", first.readText())
        assertEquals("current", second.readText())
        assertFalse(committed)
    }

    @Test
    fun cancellingWhileTablesAreBeingWrittenRollsBackConfigAndPreferences() = runTest {
        val directory = temporary.newFolder()
        val config = directory.resolve("files/themeConfig.json").apply {
            parentFile!!.mkdirs()
            writeText("current")
        }
        val backupConfig = directory.resolve("backup/themeConfig.json").apply {
            parentFile!!.mkdirs()
            writeText("restored")
        }
        val preferences = FakePreferences().apply { edit().putString("reader", "old").commit() }
        val table = FakeTable()
        val enteredTransaction = CompletableDeferred<Unit>()
        val finishWriting = CompletableDeferred<Unit>()
        var rollbackRan = false
        val snapshot = RestoreStateSnapshot { _, error -> throw AssertionError(error) }

        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            restoreWithSnapshot(
                snapshot = snapshot,
                applyNonDatabase = {
                    snapshot.replaceFile(config, backupConfig)
                    snapshot.editPreferences(preferences) { putString("reader", "restored") }
                    snapshot.onRollback("marker") { rollbackRan = true }
                },
                commitDatabase = { checkCancelled ->
                    // 与 restoreDatabase 相同：写表之间检查调用方是否已取消
                    table.transaction {
                        table.rows += "inserted"
                        enteredTransaction.complete(Unit)
                        finishWriting.await()   // 模拟一次尚未结束的写表
                        checkCancelled()
                        table.rows += "more"
                    }
                },
                afterCommit = { throw AssertionError("cancelled restore must not finish") },
                onAfterCommitFailure = { throw AssertionError(it) },
            )
        }
        enteredTransaction.await()
        job.cancel()
        finishWriting.complete(Unit)
        job.join()

        assertTrue(job.isCancelled)
        assertTrue(rollbackRan)
        assertEquals("current", config.readText())
        assertEquals("old", preferences.getString("reader", null))
        assertEquals(setOf("existing-row"), table.rows)
    }

    @Test
    fun aCallerCancelledAfterTheLastTableStillCommitsAndFinishes() = runTest {
        val directory = temporary.newFolder()
        val config = directory.resolve("files/themeConfig.json").apply {
            parentFile!!.mkdirs()
            writeText("current")
        }
        val backupConfig = directory.resolve("backup/themeConfig.json").apply {
            parentFile!!.mkdirs()
            writeText("restored")
        }
        val table = FakeTable()
        val enteredTransaction = CompletableDeferred<Unit>()
        val finishWriting = CompletableDeferred<Unit>()
        var rollbackRan = false
        var released = false
        var finished = false
        val snapshot = RestoreStateSnapshot { _, error -> throw AssertionError(error) }
        snapshot.onCommit { released = true }

        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            restoreWithSnapshot(
                snapshot = snapshot,
                applyNonDatabase = {
                    snapshot.replaceFile(config, backupConfig)
                    snapshot.onRollback("marker") { rollbackRan = true }
                },
                commitDatabase = {
                    // 最后一张表写入期间没有取消检查：取消不会让已经写完的事务半途回滚
                    table.transaction {
                        table.rows += "inserted"
                        enteredTransaction.complete(Unit)
                        finishWriting.await()
                        table.rows += "last"
                    }
                },
                afterCommit = { finished = true },
                onAfterCommitFailure = { throw AssertionError(it) },
            )
        }
        enteredTransaction.await()
        job.cancel()
        finishWriting.complete(Unit)
        job.join()

        // 调用方收到的是取消，但恢复已经完整提交并收尾，媒体与配置不会被回滚
        assertTrue(job.isCancelled)
        assertTrue(finished)
        assertTrue(released)
        assertFalse(rollbackRan)
        assertEquals(setOf("existing-row", "inserted", "last"), table.rows)
        assertEquals("restored", config.readText())
    }

    @Test
    fun aCancelledCallerStillRollsBack() = runTest {
        val snapshot = RestoreStateSnapshot { _, error -> throw AssertionError(error) }
        var rolledBack = false

        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            restoreWithSnapshot(
                snapshot = snapshot,
                applyNonDatabase = { snapshot.onRollback("marker") { rolledBack = true } },
                commitDatabase = { throw CancellationException("cancelled") },
                afterCommit = {},
                onAfterCommitFailure = { throw AssertionError(it) },
            )
        }
        job.join()

        assertTrue(job.isCancelled)
        assertTrue(rolledBack)
    }

    @Test
    fun afterTheTransactionCommitsFailingFinishStepsDoNotReportAFailure() = runTest {
        val snapshot = RestoreStateSnapshot { _, error -> throw AssertionError(error) }
        var released = false
        var finishFailure: Throwable? = null
        var finished = false

        snapshot.onCommit { released = true }
        restoreWithSnapshot(
            snapshot = snapshot,
            applyNonDatabase = {},
            commitDatabase = { snapshot.onRollback("must not run") { throw AssertionError("rollback after commit") } },
            afterCommit = {
                finished = true
                throw IllegalStateException("toast failed")
            },
            onAfterCommitFailure = { finishFailure = it },
        )

        assertTrue(released)
        assertTrue(finished)
        assertTrue(finishFailure is IllegalStateException)
        snapshot.rollback()
    }

    @Test
    fun aFailingRollbackStepIsReportedWithoutHidingTheCauseOrSkippingTheRest() = runTest {
        val directory = temporary.newFolder()
        val config = directory.resolve("files/themeConfig.json").apply {
            parentFile!!.mkdirs()
            writeText("current")
        }
        val backup = directory.resolve("backup").apply { mkdirs() }
        val reported = arrayListOf<String>()
        val snapshot = RestoreStateSnapshot { message, _ -> reported.add(message) }
        var ranAfterFailure = false
        val failure = IOException("database full")

        val thrown = expectThrows(IOException::class.java) {
            restoreWithSnapshot(
                snapshot = snapshot,
                applyNonDatabase = {
                    // 回滚按登记的逆序执行：先还原文件，再执行会失败的一步，最后是这里最先登记的一步
                    snapshot.onRollback("runs after the failure") { ranAfterFailure = true }
                    snapshot.onRollback("failing step") { throw IOException("disk removed") }
                    snapshot.replaceFile(config, backup.resolve("themeConfig.json").apply { writeText("restored") })
                },
                commitDatabase = { throw failure },
                afterCommit = {},
                onAfterCommitFailure = { throw AssertionError(it) },
            )
        }

        // 异常跨越 withContext 边界时协程会复制一份用于堆栈恢复，复制件的 cause 仍是原异常
        assertTrue(thrown === failure || thrown.cause === failure)
        assertEquals(listOf("恢复失败后撤销“failing step”出错"), reported)
        assertTrue(ranAfterFailure)
        assertEquals("current", config.readText())
    }

    /** 挂起版本的 assertThrows：恢复流程本身是挂起函数。 */
    private suspend fun <T : Throwable> expectThrows(type: Class<T>, block: suspend () -> Unit): T {
        try {
            block()
        } catch (error: Throwable) {
            assertTrue("期望 ${type.simpleName}，实际为 $error", type.isInstance(error))
            return type.cast(error)
        }
        throw AssertionError("期望 ${type.simpleName}，但没有抛出异常")
    }

    /** 模拟数据库事务：块内抛出任何异常（含取消）都撤销块内的写入。 */
    private class FakeTable {
        val rows = linkedSetOf("existing-row")

        inline fun transaction(block: () -> Unit) {
            val before = rows.toSet()
            try {
                block()
            } catch (error: Throwable) {
                rows.clear()
                rows.addAll(before)
                throw error
            }
        }
    }

    /** 内存中的 SharedPreferences 实现，行为与框架一致：put(null) 等于 remove，apply 立即生效。 */
    private class FakePreferences : SharedPreferences {
        private val values = linkedMapOf<String, Any>()

        override fun getAll(): MutableMap<String, Any?> = HashMap(values)

        override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = FakeEditor()
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener,
        ) = Unit

        private inner class FakeEditor : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any>()
            private val removed = hashSetOf<String>()
            private var clearFirst = false

            private fun set(key: String, value: Any?): FakeEditor {
                removed += key
                if (value != null) pending[key] = value
                return this
            }

            override fun putString(key: String, value: String?) = set(key, value)
            override fun putStringSet(key: String, values: MutableSet<String>?) = set(key, values?.toSet())
            override fun putInt(key: String, value: Int) = set(key, value)
            override fun putLong(key: String, value: Long) = set(key, value)
            override fun putFloat(key: String, value: Float) = set(key, value)
            override fun putBoolean(key: String, value: Boolean) = set(key, value)
            override fun remove(key: String): SharedPreferences.Editor = apply { removed += key }
            override fun clear(): SharedPreferences.Editor = apply { clearFirst = true }

            private fun applyPending() {
                if (clearFirst) values.clear()
                removed.forEach(values::remove)
                values.putAll(pending)
                pending.clear()
                removed.clear()
                clearFirst = false
            }

            override fun commit(): Boolean {
                applyPending()
                return true
            }

            override fun apply() = applyPending()
        }
    }
}
