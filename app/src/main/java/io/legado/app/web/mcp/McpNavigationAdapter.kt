package io.legado.app.web.mcp

import android.content.Context
import android.content.Intent
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.help.LifecycleHelp
import io.legado.app.help.book.isAudio
import io.legado.app.help.book.isImage
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isVideo
import io.legado.app.help.config.AppConfig
import io.legado.app.ui.about.AboutActivity
import io.legado.app.ui.book.audio.AudioPlayActivity
import io.legado.app.ui.book.manga.ReadMangaActivity
import io.legado.app.ui.book.read.ReadBookActivity
import io.legado.app.ui.book.source.manage.BookSourceActivity
import io.legado.app.ui.config.ConfigActivity
import io.legado.app.ui.config.ConfigTag
import io.legado.app.ui.main.MainActivity
import io.legado.app.ui.pack.PackManageActivity
import io.legado.app.ui.video.VideoPlayerActivity
import io.legado.app.utils.startActivityForBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import splitties.init.appCtx

internal enum class McpNavigationDestination(val wire: String) {
    MAIN("main"),
    SETTINGS("settings"),
    ABOUT("about"),
    PACK_MANAGE("pack_manage"),
    SOURCE_MANAGE("source_manage"),
    READER("reader");

    companion object {
        fun parse(raw: String): McpNavigationDestination? =
            entries.firstOrNull { it.wire == raw }
    }
}

internal sealed interface McpNavigationOutcome {
    data class Result(
        val status: String,
        val observedActivity: String?,
    ) : McpNavigationOutcome

    data class Failure(
        val failure: McpFailure,
    ) : McpNavigationOutcome
}

/**
 * Fixed internal navigation adapter for `navigate_app`.
 *
 * Only six fixed destinations exist; the adapter never accepts a raw URI, a
 * component/class name or arbitrary Intent extras. Inputs are already strictly
 * validated by [McpControlTools].
 *
 * Background launches are restricted on modern Android, so when the app has no
 * resumed activity the adapter answers SERVICE_UNAVAILABLE with foreground
 * guidance instead of firing an Intent that will be silently blocked. After a
 * successful launch request the target activity is observed through
 * [LifecycleHelp]; only an observed target is reported as `opened`, otherwise
 * the result is `accepted` (never claiming the page opened).
 */
internal class McpNavigationAdapter(
    private val bookProvider: (String) -> Book? = { bookUrl ->
        appDb.bookDao.getBook(bookUrl)
    },
    private val launch: (McpNavigationDestination, Book?) -> String = ::launchInternalDestination,
    private val foregroundProvider: () -> Boolean = { LifecycleHelp.snapshot().foreground },
    private val topActivityProvider: () -> String? = { LifecycleHelp.snapshot().topActivity },
    private val mainDispatcher: CoroutineDispatcher? = null,
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    private val observeTimeoutMs: Long = 500L,
    private val pollIntervalMs: Long = 20L,
) {

    suspend fun navigate(
        destination: McpNavigationDestination,
        bookUrl: String?,
    ): McpNavigationOutcome {
        if (!appForeground()) {
            return McpNavigationOutcome.Failure(
                McpFailure(
                    code = McpControlCodes.SERVICE_UNAVAILABLE,
                    message = "应用处于后台，无法打开应用页面",
                    reason = "APP_IN_BACKGROUND",
                    guidance = "请将应用置于前台后重试",
                ),
            )
        }
        val book = if (destination == McpNavigationDestination.READER) {
            val url = bookUrl
                ?: return McpNavigationOutcome.Failure(
                    McpFailure(
                        code = McpControlCodes.INVALID_REQUEST,
                        message = "destination=reader 时必须提供 bookUrl",
                        reason = "BOOK_URL_REQUIRED",
                    ),
                )
            val found = try {
                bookProvider(url)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                return McpNavigationOutcome.Failure(
                    McpFailure(
                        code = McpControlCodes.IO_FAILED,
                        message = boundedMessage(error.localizedMessage, "读取本地书籍失败"),
                        reason = "BOOK_LOOKUP_FAILED",
                    ),
                )
            }
            found ?: return McpNavigationOutcome.Failure(
                McpFailure(
                    code = McpControlCodes.NOT_FOUND,
                    message = "本地书架中未找到该书籍，无法打开阅读界面",
                    reason = "BOOK_NOT_FOUND",
                ),
            )
        } else {
            null
        }

        val expectedActivity = try {
            launchOnMain { launch(destination, book) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return McpNavigationOutcome.Failure(
                McpFailure(
                    code = McpControlCodes.SERVICE_UNAVAILABLE,
                    message = boundedMessage(error.localizedMessage, "打开应用页面失败"),
                    reason = "NAVIGATION_FAILED",
                    guidance = "请将应用置于前台后重试",
                ),
            )
        }

        var observed = runCatching { topActivityProvider() }.getOrNull()
        if (observed == expectedActivity) {
            return McpNavigationOutcome.Result("opened", observed)
        }
        val deadline = wallClock() + observeTimeoutMs
        while (wallClock() < deadline) {
            delay(pollIntervalMs)
            observed = runCatching { topActivityProvider() }.getOrNull()
            if (observed == expectedActivity) {
                return McpNavigationOutcome.Result("opened", observed)
            }
        }
        return McpNavigationOutcome.Result("accepted", observed)
    }

    private fun appForeground(): Boolean =
        runCatching { foregroundProvider() }.getOrDefault(false)

    private suspend fun <T> launchOnMain(block: () -> T): T {
        val dispatcher = mainDispatcher ?: Dispatchers.Main.immediate
        return withContext(dispatcher) { block() }
    }

    private fun boundedMessage(message: String?, fallback: String): String {
        val raw = message?.takeIf { it.isNotBlank() } ?: fallback
        val safe = McpDiagnosticRedaction.redactAndTruncate(raw, 512).first
        return safe.ifBlank { fallback }
    }
}

/**
 * Fixed map from destination to internal Activity / existing navigation entry.
 * `settings` reuses the existing ConfigActivity + ConfigTag.OTHER_CONFIG entry;
 * `reader` reuses Context.startActivityForBook with a book already in the local
 * database (no arbitrary book opening or deep link).
 */
private fun launchInternalDestination(
    destination: McpNavigationDestination,
    book: Book?,
): String {
    val context = appCtx
    return when (destination) {
        McpNavigationDestination.MAIN -> {
            context.startActivityInternal(MainActivity::class.java)
            MainActivity::class.java.name
        }

        McpNavigationDestination.SETTINGS -> {
            context.startActivityInternal(ConfigActivity::class.java) {
                putExtra("configTag", ConfigTag.OTHER_CONFIG)
            }
            ConfigActivity::class.java.name
        }

        McpNavigationDestination.ABOUT -> {
            context.startActivityInternal(AboutActivity::class.java)
            AboutActivity::class.java.name
        }

        McpNavigationDestination.PACK_MANAGE -> {
            context.startActivityInternal(PackManageActivity::class.java)
            PackManageActivity::class.java.name
        }

        McpNavigationDestination.SOURCE_MANAGE -> {
            context.startActivityInternal(BookSourceActivity::class.java)
            BookSourceActivity::class.java.name
        }

        McpNavigationDestination.READER -> {
            val targetBook = requireNotNull(book) {
                "reader navigation requires a local book"
            }
            val targetClass = when {
                targetBook.isVideo -> VideoPlayerActivity::class.java
                targetBook.isAudio -> AudioPlayActivity::class.java
                !targetBook.isLocal && targetBook.isImage && AppConfig.showMangaUi ->
                    ReadMangaActivity::class.java

                else -> ReadBookActivity::class.java
            }
            context.startActivityForBook(targetBook)
            targetClass.name
        }
    }
}


/** Same intent shape as Context.startActivity<T>: internal class + NEW_TASK, no caller extras. */
private fun Context.startActivityInternal(
    target: Class<out android.app.Activity>,
    configure: Intent.() -> Unit = {},
) {
    val intent = Intent(this, target)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        .apply(configure)
    startActivity(intent)
}
