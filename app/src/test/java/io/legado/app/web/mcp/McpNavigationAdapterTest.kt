package io.legado.app.web.mcp

import io.legado.app.data.entities.Book
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpNavigationAdapterTest {

    private class NavigationHarness {
        val expectedNames: Map<McpNavigationDestination, String> = mapOf(
            McpNavigationDestination.MAIN to "io.legado.app.ui.main.MainActivity",
            McpNavigationDestination.SETTINGS to "io.legado.app.ui.config.ConfigActivity",
            McpNavigationDestination.ABOUT to "io.legado.app.ui.about.AboutActivity",
            McpNavigationDestination.PACK_MANAGE to "io.legado.app.ui.pack.PackManageActivity",
            McpNavigationDestination.SOURCE_MANAGE to
                "io.legado.app.ui.book.source.manage.BookSourceActivity",
            McpNavigationDestination.READER to
                "io.legado.app.ui.book.read.ReadBookActivity",
        )

        var foreground = true
        var topActivity: String? = "io.legado.app.ui.main.MainActivity"
        var launchFailure: Exception? = null
        var observedAfterLaunch: (McpNavigationDestination) -> String? = { destination ->
            expectedNames.getValue(destination)
        }
        val launched = mutableListOf<Pair<McpNavigationDestination, String?>>()
        val books = LinkedHashMap<String, Book>()

        val adapter = McpNavigationAdapter(
            bookProvider = { bookUrl -> books[bookUrl] },
            launch = { destination, book ->
                launchFailure?.let { throw it }
                launched += destination to book?.bookUrl
                val expected = expectedNames.getValue(destination)
                topActivity = observedAfterLaunch(destination) ?: topActivity
                expected
            },
            foregroundProvider = { foreground },
            topActivityProvider = { topActivity },
            mainDispatcher = Dispatchers.Unconfined,
            observeTimeoutMs = 30L,
            pollIntervalMs = 5L,
        )

        val tools = McpControlTools(
            navigationAdapter = adapter,
            actionIdProvider = { "fixed" },
            ioDispatcher = Dispatchers.Unconfined,
        )
    }

    private suspend fun nav(
        harness: NavigationHarness,
        vararg pairs: Pair<String, kotlinx.serialization.json.JsonElement>,
    ) = harness.tools.navigateAppResult(buildJsonObject {
        pairs.forEach { (key, value) -> put(key, value) }
    })

    private fun failureData(result: io.modelcontextprotocol.kotlin.sdk.types.CallToolResult): JsonObject =
        result.dataJson()

    @Test
    fun sixFixedDestinationsMapToInternalActivitiesAndReportOpenedWhenObserved() = runBlocking {
        val harness = NavigationHarness()
        val fixed = listOf(
            McpNavigationDestination.MAIN,
            McpNavigationDestination.SETTINGS,
            McpNavigationDestination.ABOUT,
            McpNavigationDestination.PACK_MANAGE,
            McpNavigationDestination.SOURCE_MANAGE,
        )
        fixed.forEach { destination ->
            val result = harness.tools.navigateAppResult(
                buildJsonObject { put("destination", destination.wire) },
            )
            assertEquals(destination.wire, "OK", result.codeName())
            assertFalse(destination.wire, result.isError == true)
            val data = result.dataJson()
            assertEquals(
                setOf("schemaVersion", "actionId", "destination", "status", "observedActivity"),
                data.keys,
            )
            assertEquals(1, data.getValue("schemaVersion").jsonPrimitive.content.toInt())
            assertEquals("nav-fixed", data.getValue("actionId").jsonPrimitive.content)
            assertEquals(destination.wire, data.getValue("destination").jsonPrimitive.content)
            assertEquals("opened", data.getValue("status").jsonPrimitive.content)
            assertEquals(
                harness.expectedNames.getValue(destination),
                data.getValue("observedActivity").jsonPrimitive.content,
            )
        }
        assertEquals(
            fixed.map { it to null },
            harness.launched.toList(),
        )
    }

    @Test
    fun readerRequiresExistingLocalBookAndUsesExistingBookEntry() = runBlocking {
        val harness = NavigationHarness()
        val bookUrl = "file:///storage/emulated/0/books/demo.txt"
        harness.books[bookUrl] = Book(bookUrl = bookUrl, name = "Demo")

        val opened = nav(
            harness,
            "destination" to JsonPrimitive("reader"),
            "bookUrl" to JsonPrimitive(bookUrl),
        )
        assertEquals("OK", opened.codeName())
        val data = opened.dataJson()
        assertEquals("reader", data.getValue("destination").jsonPrimitive.content)
        assertEquals("opened", data.getValue("status").jsonPrimitive.content)
        assertEquals(
            "io.legado.app.ui.book.read.ReadBookActivity",
            data.getValue("observedActivity").jsonPrimitive.content,
        )
        assertEquals(
            listOf(McpNavigationDestination.READER to bookUrl),
            harness.launched.toList(),
        )

        val missingUrl = "file:///storage/emulated/0/books/missing.txt"
        val missing = nav(
            harness,
            "destination" to JsonPrimitive("reader"),
            "bookUrl" to JsonPrimitive(missingUrl),
        )
        assertEquals(McpControlCodes.NOT_FOUND, missing.codeName())
        assertTrue(missing.isError == true)
        val missingData = failureData(missing)
        assertEquals(setOf("schemaVersion", "reason", "guidance"), missingData.keys)
        assertEquals("BOOK_NOT_FOUND", missingData.getValue("reason").jsonPrimitive.content)
        // Book lookup failed before any launch.
        assertEquals(1, harness.launched.size)
    }

    @Test
    fun bookUrlIsRejectedForNonReaderAndRequiredForReader() = runBlocking {
        val harness = NavigationHarness()

        val nonReader = nav(
            harness,
            "destination" to JsonPrimitive("main"),
            "bookUrl" to JsonPrimitive("https://example.test/book"),
        )
        assertEquals(McpControlCodes.INVALID_REQUEST, nonReader.codeName())
        assertEquals(
            "unexpected-book-url",
            failureData(nonReader).getValue("reason").jsonPrimitive.content,
        )

        val nonReaderNull = nav(
            harness,
            "destination" to JsonPrimitive("about"),
            "bookUrl" to JsonNull,
        )
        assertEquals(McpControlCodes.INVALID_REQUEST, nonReaderNull.codeName())
        assertEquals(
            "unexpected-book-url",
            failureData(nonReaderNull).getValue("reason").jsonPrimitive.content,
        )

        val readerMissing = nav(harness, "destination" to JsonPrimitive("reader"))
        assertEquals(McpControlCodes.INVALID_REQUEST, readerMissing.codeName())
        assertEquals(
            "book-url-required",
            failureData(readerMissing).getValue("reason").jsonPrimitive.content,
        )

        val readerEmpty = nav(
            harness,
            "destination" to JsonPrimitive("reader"),
            "bookUrl" to JsonPrimitive(""),
        )
        assertEquals(McpControlCodes.INVALID_REQUEST, readerEmpty.codeName())

        val readerBlank = nav(
            harness,
            "destination" to JsonPrimitive("reader"),
            "bookUrl" to JsonPrimitive("   "),
        )
        assertEquals(McpControlCodes.INVALID_REQUEST, readerBlank.codeName())
        assertEquals(
            "book-url-required",
            failureData(readerBlank).getValue("reason").jsonPrimitive.content,
        )

        val readerWrongType = nav(
            harness,
            "destination" to JsonPrimitive("reader"),
            "bookUrl" to JsonPrimitive(7),
        )
        assertEquals(McpControlCodes.INVALID_REQUEST, readerWrongType.codeName())

        val readerTooLong = nav(
            harness,
            "destination" to JsonPrimitive("reader"),
            "bookUrl" to JsonPrimitive("x".repeat(MCP_MAX_BOOK_URL_BYTES + 1)),
        )
        assertEquals(McpControlCodes.INVALID_REQUEST, readerTooLong.codeName())
        assertEquals(
            "argument-too-long",
            failureData(readerTooLong).getValue("reason").jsonPrimitive.content,
        )

        assertTrue(harness.launched.isEmpty())
    }

    @Test
    fun unknownAndRawIntentArgumentsAreRejected() = runBlocking {
        val harness = NavigationHarness()
        listOf("uri", "className", "extras", "intent", "component", "action", "data").forEach { key ->
            val result = nav(
                harness,
                "destination" to JsonPrimitive("main"),
                key to JsonPrimitive("anything"),
            )
            assertEquals(key, McpControlCodes.INVALID_REQUEST, result.codeName())
            assertEquals(
                key,
                "unknown-argument",
                failureData(result).getValue("reason").jsonPrimitive.content,
            )
        }
        listOf("https://example.test/deep", "MAIN", "MainActivity", "reader ").forEach { raw ->
            val result = nav(harness, "destination" to JsonPrimitive(raw))
            assertEquals(raw, McpControlCodes.INVALID_REQUEST, result.codeName())
            assertEquals(
                raw,
                "invalid-destination",
                failureData(result).getValue("reason").jsonPrimitive.content,
            )
        }
        val missingDestination = harness.tools.navigateAppResult(buildJsonObject { })
        assertEquals(McpControlCodes.INVALID_REQUEST, missingDestination.codeName())
        assertTrue(harness.launched.isEmpty())
    }

    @Test
    fun backgroundAppReturnsServiceUnavailableWithoutLaunching() = runBlocking {
        val harness = NavigationHarness()
        harness.foreground = false
        val result = harness.tools.navigateAppResult(
            buildJsonObject { put("destination", "settings") },
        )
        assertEquals(McpControlCodes.SERVICE_UNAVAILABLE, result.codeName())
        assertTrue(result.isError == true)
        val data = failureData(result)
        assertEquals(setOf("schemaVersion", "reason", "guidance"), data.keys)
        assertEquals("APP_IN_BACKGROUND", data.getValue("reason").jsonPrimitive.content)
        assertTrue(data.getValue("guidance").jsonPrimitive.content.contains("前台"))
        assertTrue(harness.launched.isEmpty())
    }

    @Test
    fun unobservedTargetReportsAcceptedWithoutClaimingOpened() = runBlocking {
        val harness = NavigationHarness()
        harness.observedAfterLaunch = { "io.legado.app.ui.other.OtherActivity" }
        val result = harness.tools.navigateAppResult(
            buildJsonObject { put("destination", "main") },
        )
        assertEquals("OK", result.codeName())
        val data = result.dataJson()
        assertEquals("accepted", data.getValue("status").jsonPrimitive.content)
        val observed = data.getValue("observedActivity").jsonPrimitive.content
        assertEquals("io.legado.app.ui.other.OtherActivity", observed)
        assertNotEquals(
            harness.expectedNames.getValue(McpNavigationDestination.MAIN),
            observed,
        )
    }

    @Test
    fun launchFailureIsReportedAsServiceUnavailable() = runBlocking {
        val harness = NavigationHarness()
        harness.launchFailure = IllegalStateException("activity start blocked")
        val result = harness.tools.navigateAppResult(
            buildJsonObject { put("destination", "about") },
        )
        assertEquals(McpControlCodes.SERVICE_UNAVAILABLE, result.codeName())
        assertTrue(result.isError == true)
        val data = failureData(result)
        assertEquals(setOf("schemaVersion", "reason", "guidance"), data.keys)
        assertEquals("NAVIGATION_FAILED", data.getValue("reason").jsonPrimitive.content)
        assertTrue(data.getValue("guidance").jsonPrimitive.content.contains("前台"))
        assertNull(harness.launched.firstOrNull()?.second)
    }
}
