package io.legado.app.model

import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.AutoTaskRule
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.utils.putPrefBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AutoTaskBatchInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun rhinoTimeoutLeavesOnlyUnstartedWorkForANewBatch() = runBlocking(Dispatchers.IO) {
        val prefix = "batch-test-${UUID.randomUUID()}"
        val prefs = context.getSharedPreferences(prefix, 0)
        val isolated = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
        val slow = AutoTaskRule(
            cron = "* * * * *",
            // Bound the loop independently in case the instruction observer regresses.
            script = "var end = Date.now() + 5000; while (Date.now() < end) {} 'late'"
        )
        val tail = AutoTaskRule(cron = "* * * * *", script = "'tail'")
        val rules = linkedMapOf(slow.id to slow, tail.id to tail)
        val results = linkedMapOf<String, AutoTaskRunner.Result?>()
        var elapsed = 0L
        val now = System.currentTimeMillis()
        suspend fun runBatch(timeout: Long): Boolean {
            val checkpoint = AutoTaskCheckpoint(isolated)
            return AutoTaskBatch(timeout, timeout + 100L, { elapsed }, { now }).run(
                rules = rules.values.toList(),
                previous = checkpoint.load(),
                save = checkpoint::save,
                enabled = checkpoint::enabled,
                read = rules::get,
                execute = { AutoTaskRunner.runTask(context, it) },
                record = { task, result ->
                    results[task.id] = result
                    rules[task.id] = task.copy(lastRunAt = now)
                    elapsed += 200
                }
            )
        }
        try {
            isolated.putPrefBoolean(PreferKey.autoTaskService, true)
            assertTrue(AutoTaskRunner.runTask(context, tail).success)
            val startedAt = SystemClock.elapsedRealtime()
            assertTrue(runBatch(300L))
            assertTrue(SystemClock.elapsedRealtime() - startedAt < 4_500L)
            assertEquals(setOf(slow.id), results.keys)
            assertNull(results[slow.id])
            assertTrue(AutoTaskCheckpoint.hasUnstarted(isolated))
            assertEquals(listOf(0L), AutoTaskCheckpoint(isolated).load().values.toList())
            assertFalse(runBatch(5_000L))
            assertEquals("tail", results[tail.id]?.result)
            assertFalse(AutoTaskCheckpoint.hasUnstarted(isolated))
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test
    fun staleRunCannotReplaceAnEditedScriptOrANewerCompletion() {
        val dao = appDb.autoTaskRuleDao
        val original = AutoTaskRule(script = "1", cron = "0 0 31 2 *")
        val edited = original.copy(script = "2")
        try {
            dao.upsert(edited)
            AutoTask.updateRunState(original, 10L, "stale", null, "old")
            assertEquals(edited, dao.getById(original.id))
            AutoTask.updateRunState(edited, 20L, "current", null, "ok")
            AutoTask.updateRunState(edited, 30L, null, "stale error", "old")
            assertEquals(
                edited.copy(lastRunAt = 20L, lastResult = "current", lastLog = "ok"),
                dao.getById(original.id)
            )
        } finally {
            dao.deleteByIds(listOf(original.id))
        }
    }

    @Test
    fun generatedAndDirectRefreshOnlyReportNewChaptersOnceAfterASourceChange() =
        runBlocking(Dispatchers.IO) {
            withTocBook { book ->
                val name = book.name
                val url = book.origin
                val moved = """{"type":"refreshToc","bookUrl":"$url/old","bookName":"$name",
                    "generatedBy":"bookUpdate","respectCanUpdate":true}"""
                val direct = """{"type":"refreshToc","bookUrl":"${book.bookUrl}"}"""
                val summaries = withTimeout(15_000) {
                    val start = CompletableDeferred<Unit>()
                    val actions = listOf(moved, direct).map { action ->
                        async(start = CoroutineStart.UNDISPATCHED) {
                            start.await()
                            AutoTaskProtocol.handle(action, context)
                        }
                    }
                    start.complete(Unit)
                    actions.awaitAll()
                }
                assertEquals(setOf("$name: +2", "$name: +0"), summaries.toSet())
                assertEquals("$url/toc", appDb.bookDao.getBook(book.bookUrl)?.tocUrl)
                assertEquals(2, appDb.bookChapterDao.getChapterList(book.bookUrl).size)
                assertTrue(appDb.bookChapterDao.getChapterList("$url/old").isEmpty())
            }
        }

    @Test
    fun refreshMergesNewerReadingStateAndRejectsADifferentToc() = runBlocking(Dispatchers.IO) {
        withTocBook { snapshot ->
            val dao = appDb.bookDao
            val current = snapshot.copy(
                tocUrl = "${snapshot.origin}/toc",
                durChapterIndex = 1,
                durChapterTitle = "old title",
                durChapterPos = 42,
                durChapterTime = 123L,
                canUpdate = false,
                readConfig = Book.ReadConfig(pageAnim = 2, useReplaceRule = false)
            )
            // Simulate a reader save after the task took its snapshot.
            dao.update(current)
            AutoTaskProtocol.refreshBookToc(snapshot.copy())
            val saved = checkNotNull(dao.getBook(snapshot.bookUrl))
            assertEquals(1, saved.durChapterIndex)
            assertEquals("two", saved.durChapterTitle)
            assertEquals(42, saved.durChapterPos)
            assertEquals(123L, saved.durChapterTime)
            assertFalse(saved.canUpdate)
            assertEquals(current.readConfig, saved.readConfig)

            val switched = saved.copy(tocUrl = "${snapshot.origin}/other")
            dao.update(switched)
            appDb.bookChapterDao.delByBook(snapshot.bookUrl)
            val failure = runCatching { AutoTaskProtocol.refreshBookToc(snapshot) }.exceptionOrNull()
            assertEquals("refreshToc book source changed", failure?.message)
            assertEquals(switched.tocUrl, dao.getBook(snapshot.bookUrl)?.tocUrl)
            assertTrue(appDb.bookChapterDao.getChapterList(snapshot.bookUrl).isEmpty())
        }
    }

    private suspend fun withTocBook(test: suspend (Book) -> Unit) {
        val name = "toc-${UUID.randomUUID()}"
        val url = "https://$name.invalid"
        val source = BookSource(
            bookSourceUrl = url,
            bookSourceName = name,
            mainJs = """
                function getBookInfo(book) { return {tocUrl:'$url/toc'}; }
                function getChapters(book) { return [{title:'one',url:'/1'}, {title:'two',url:'/2'}]; }
            """.trimIndent()
        )
        val book = Book(bookUrl = "$url/new", origin = url, name = name)
        try {
            appDb.bookSourceDao.insert(source)
            appDb.bookDao.insert(book)
            test(book)
        } finally {
            appDb.bookChapterDao.delByBook(book.bookUrl)
            appDb.bookDao.delete(book)
            appDb.bookSourceDao.delete(source)
        }
    }
}
