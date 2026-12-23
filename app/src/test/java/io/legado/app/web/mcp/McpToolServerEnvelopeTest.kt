package io.legado.app.web.mcp

import io.legado.pack.api.PackErrorCode
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * O3 smoke tests: the 13 built-in source/debug tools answer with the same
 * `{code,data,message,isError}` envelope as the pack tools.
 *
 * The handler cases below only use argument-validation failures or the
 * injected database seams, so the assertions never touch Room, Android
 * storage or the network; the registered handlers are still the real
 * production lambdas.
 */
class McpToolServerEnvelopeTest {

    @Test
    fun `built-in result helpers emit the shared four key envelope`() {
        val success = McpToolServer.ok("已保存")
        assertEnvelope(success, code = "OK", isError = false, expectedMessage = "已保存")
        assertTrue(success.structuredContent!!["data"] is JsonNull)

        val withData = McpToolServer.ok(
            message = "已保存",
            data = buildJsonObject { put("bookSourceUrl", "https://example.com") },
        )
        assertEquals(
            "https://example.com",
            withData.structuredContent!!["data"]!!.jsonObject["bookSourceUrl"]!!
                .jsonPrimitive.content,
        )

        val failure = McpToolServer.err(PackErrorCode.TIMEOUT.wire, "求值超时")
        assertEnvelope(failure, code = "TIMEOUT", isError = true, expectedMessage = "求值超时")
        assertTrue(failure.structuredContent!!["data"] is JsonNull)
    }

    @Test
    fun `built-in handlers return coded envelopes without touching app storage`() = runBlocking {
        val server = newServer()
        McpToolServer.registerTools(server, builtinPermissions = enabledBuiltinPermissions())
        assertEquals(BUILTIN_TOOL_NAMES, server.tools.keys)

        val session = server.createSession(NoopTransport())
        val connection = server.clientConnection(session.sessionId)
        INVALID_ARGUMENT_CASES.forEach { (name, arguments) ->
            val handler = server.tools.getValue(name).handler
            val result = handler(
                connection,
                CallToolRequest(
                    CallToolRequestParams(name = name, arguments = arguments),
                ),
            )
            assertEnvelope(
                result,
                code = PackErrorCode.INVALID_REQUEST.wire,
                isError = true,
            )
        }
        server.close()
    }

    @Test
    fun `built-in handlers reject wrong argument types as INVALID_REQUEST`() = runBlocking {
        val server = newServer()
        var saves = 0
        McpToolServer.registerTools(
            server,
            saveDeclarativeSource = { source ->
                saves++
                source
            },
            builtinPermissions = enabledBuiltinPermissions(),
        )
        val session = server.createSession(NoopTransport())
        val connection = server.clientConnection(session.sessionId)
        try {
            WRONG_TYPE_CASES.forEach { (name, arguments) ->
                val handler = server.tools.getValue(name).handler
                val result = handler(
                    connection,
                    CallToolRequest(
                        CallToolRequestParams(name = name, arguments = arguments),
                    ),
                )
                assertEnvelope(
                    result,
                    code = PackErrorCode.INVALID_REQUEST.wire,
                    isError = true,
                )
            }
            assertEquals("参数类型错误不应触达存储层", 0, saves)
        } finally {
            server.close()
        }
    }

    @Test
    fun `get_source keeps database failures INTERNAL`() = runBlocking {
        val server = newServer()
        McpToolServer.registerTools(
            server,
            loadBookSource = { throw IllegalStateException("database unavailable") },
        )
        val session = server.createSession(NoopTransport())
        val connection = server.clientConnection(session.sessionId)
        try {
            val result = callTool(
                server,
                connection,
                "get_source",
                buildJsonObject { put("url", "https://example.test/source") },
            )
            assertEnvelope(
                result,
                code = PackErrorCode.INTERNAL.wire,
                isError = true,
                expectedMessage = "database unavailable",
            )
        } finally {
            server.close()
        }
    }

    @Test
    fun `check_source converts a source lookup failure to the internal envelope`() = runBlocking {
        val server = newServer()
        McpToolServer.registerTools(
            server,
            loadBookSourcePart = { throw IllegalStateException("database unavailable") },
        )
        val session = server.createSession(NoopTransport())
        val connection = server.clientConnection(session.sessionId)
        try {
            val result = server.tools.getValue("check_source").handler(
                connection,
                CallToolRequest(
                    CallToolRequestParams(
                        name = "check_source",
                        arguments = buildJsonObject {
                            putJsonArray("urls") {
                                add(JsonPrimitive("https://example.com/source"))
                            }
                        },
                    ),
                ),
            )
            assertEnvelope(
                result,
                code = PackErrorCode.INTERNAL.wire,
                isError = true,
                expectedMessage = "database unavailable",
            )
        } finally {
            server.close()
        }
    }

    @Test
    fun `built-in handlers route every result through the envelope helpers`() {
        val source = projectFile("app/src/main/java/io/legado/app/web/mcp/McpToolServer.kt")
        val handlers = source.substringAfter("fun registerTools")
        assertFalse(handlers.contains("CallToolResult("))
        assertEquals(
            Regex("""\berr\(""").findAll(handlers).count(),
            Regex("""\berr\(\s*(PackErrorCode\.[A-Z_]+\.wire|CODE_[A-Z_]+)""")
                .findAll(handlers)
                .count(),
        )
    }

    @Test
    fun `save_source maps declarative validation failures to INVALID_REQUEST`() = runBlocking {
        val server = newServer()
        var saves = 0
        McpToolServer.registerTools(
            server,
            saveDeclarativeSource = { source ->
                saves++
                source
            },
            builtinPermissions = enabledBuiltinPermissions(),
        )
        val session = server.createSession(NoopTransport())
        val connection = server.clientConnection(session.sessionId)
        val invalidPayloads = listOf(
            "{", // JSON 语法错误
            "[]", // 不是 BookSource 对象
            "{}", // 缺名称/URL
            """{"bookSourceName":"n","bookSourceUrl":"https://example.test","mainJs":"x"}""",
            "null", // JSON null 不是 BookSource 对象
        )
        try {
            invalidPayloads.forEach { payload ->
                val result = callTool(
                    server,
                    connection,
                    "save_source",
                    buildJsonObject {
                        put("source", payload)
                        put("format", "json")
                    },
                )
                assertEnvelope(
                    result,
                    code = PackErrorCode.INVALID_REQUEST.wire,
                    isError = true,
                )
            }
            assertEquals("参数校验失败不应触达存储层", 0, saves)
        } finally {
            server.close()
        }
    }

    @Test
    fun `save_source keeps storage failures INTERNAL after valid JSON`() = runBlocking {
        val server = newServer()
        McpToolServer.registerTools(
            server,
            saveDeclarativeSource = { throw IllegalStateException("database unavailable") },
            builtinPermissions = enabledBuiltinPermissions(),
        )
        val session = server.createSession(NoopTransport())
        val connection = server.clientConnection(session.sessionId)
        try {
            val result = callTool(
                server,
                connection,
                "save_source",
                buildJsonObject {
                    put(
                        "source",
                        """{"bookSourceName":"n","bookSourceUrl":"https://example.test"}""",
                    )
                    put("format", "json")
                },
            )
            assertEnvelope(
                result,
                code = PackErrorCode.INTERNAL.wire,
                isError = true,
                expectedMessage = "database unavailable",
            )
        } finally {
            server.close()
        }
    }

    @Test
    fun `debug timeout reports TIMEOUT with the partial log instead of OK`() {
        val timedOut = McpToolServer.debugSourceResult(
            log = "步骤一\n步骤二",
            timedOut = true,
            timeoutSec = 30,
        )
        assertEnvelope(timedOut, code = PackErrorCode.TIMEOUT.wire, isError = true)
        val message = timedOut.structuredContent!!.getValue("message").jsonPrimitive.content
        assertTrue(message.contains("步骤一"))
        assertTrue(message.contains("步骤二"))
        assertTrue(message.contains("调试超时 30s"))
        assertTrue(message.contains("部分日志"))

        val finished = McpToolServer.debugSourceResult(
            log = "步骤一",
            timedOut = false,
            timeoutSec = 30,
        )
        assertEnvelope(finished, code = "OK", isError = false, expectedMessage = "步骤一")

        val empty = McpToolServer.debugSourceResult("", timedOut = false, timeoutSec = 30)
        assertEnvelope(empty, code = "OK", isError = false, expectedMessage = "（调试无输出）")
    }

    @Test
    fun `debug handler formats results through the shared timeout-aware helper`() {
        val source = projectFile("app/src/main/java/io/legado/app/web/mcp/McpToolServer.kt")
        val handler = source.substringAfter("name = \"debug_source\"")
            .substringBefore("name = \"list_sources\"")
        assertTrue(handler.contains("debugSourceResult(log, timedOut, timeoutSec)"))
        assertFalse(handler.contains("ok("))
    }

    private fun enabledBuiltinPermissions(): McpBuiltinPermissionStore {
        val file = java.io.File(
            System.getProperty("java.io.tmpdir"),
            "mcp-builtin-envelope-${System.nanoTime()}.json",
        )
        file.deleteOnExit()
        val store = McpBuiltinPermissionStore(file)
        McpBuiltinPermissionStore.BUILTIN_TOOLS.forEach { tool ->
            assertTrue("failed to enable $tool", store.setEnabled(tool, true))
        }
        return store
    }

    private suspend fun callTool(
        server: Server,
        connection: ClientConnection,
        name: String,
        arguments: JsonObject,
    ): CallToolResult = server.tools.getValue(name).handler(
        connection,
        CallToolRequest(
            CallToolRequestParams(name = name, arguments = arguments),
        ),
    )

    private fun assertEnvelope(
        result: CallToolResult,
        code: String,
        isError: Boolean,
        expectedMessage: String? = null,
    ) {
        val structured = requireNotNull(result.structuredContent) { "structuredContent missing" }
        assertEquals(setOf("code", "data", "message", "isError"), structured.keys)
        assertEquals(code, structured.getValue("code").jsonPrimitive.content)
        assertEquals(isError, structured.getValue("isError").jsonPrimitive.boolean)
        assertEquals(isError, result.isError == true)
        val message = structured.getValue("message").jsonPrimitive.content
        assertTrue(message.isNotBlank())
        if (expectedMessage != null) {
            assertEquals(expectedMessage, message)
        }
        val text = result.content.single() as TextContent
        assertEquals(structured.toString(), text.text)
    }

    private fun newServer(): Server = Server(
        serverInfo = Implementation(name = "test", version = "1"),
        options = ServerOptions(
            capabilities = ServerCapabilities(
                tools = ServerCapabilities.Tools(listChanged = true),
                resources = ServerCapabilities.Resources(),
                logging = ServerCapabilities.Logging,
            ),
        ),
    )

    private fun projectFile(path: String): String {
        var root = java.io.File(requireNotNull(System.getProperty("user.dir")))
        repeat(6) {
            val candidate = java.io.File(root, path)
            if (candidate.exists()) return candidate.readText()
            root = root.parentFile ?: error("Project root not found for: $path")
        }
        error("Project path not found: $path")
    }

    private class NoopTransport : Transport {
        override suspend fun start() = Unit

        override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) = Unit

        override suspend fun close() = Unit

        override fun onClose(block: () -> Unit) = Unit

        override fun onError(block: (Throwable) -> Unit) = Unit

        override fun onMessage(block: suspend (JSONRPCMessage) -> Unit) = Unit
    }

    private companion object {
        val BUILTIN_TOOL_NAMES: Set<String> = linkedSetOf(
            "save_source",
            "debug_source",
            "list_sources",
            "get_source",
            "delete_sources",
            "get_http_logs",
            "get_http_log",
            "set_http_log_recording",
            "get_cookies",
            "set_cookie",
            "clear_cookies",
            "eval_js",
            "check_source",
        )

        /**
         * Every entry fails argument validation before any Android lookup, so
         * the real handler runs on the JVM without app context or database.
         */
        val INVALID_ARGUMENT_CASES: List<Pair<String, JsonObject>> = listOf(
            "save_source" to buildJsonObject { },
            "debug_source" to buildJsonObject { },
            "get_source" to buildJsonObject { },
            "delete_sources" to buildJsonObject { putJsonArray("urls") { } },
            "get_http_log" to buildJsonObject { },
            "set_http_log_recording" to buildJsonObject { },
            "get_cookies" to buildJsonObject { },
            "set_cookie" to buildJsonObject { put("url", "https://example.com") },
            "clear_cookies" to buildJsonObject { },
            "eval_js" to buildJsonObject { },
            "check_source" to buildJsonObject { putJsonArray("urls") { } },
        )

        /**
         * Wrong JSON types for schema-typed arguments. Object/array values must
         * answer `INVALID_REQUEST`, never `INTERNAL`, and must not reach the
         * database or a platform API.
         */
        val WRONG_TYPE_CASES: List<Pair<String, JsonObject>> = listOf(
            "save_source" to buildJsonObject {
                put("source", buildJsonObject { })
            },
            "debug_source" to buildJsonObject {
                put("url", buildJsonObject { })
                put("key", "搜索")
            },
            "list_sources" to buildJsonObject {
                put("search", buildJsonArray { })
            },
            "get_source" to buildJsonObject {
                put("url", buildJsonObject { })
            },
            "delete_sources" to buildJsonObject {
                put("urls", buildJsonObject { })
            },
            "get_http_logs" to buildJsonObject {
                put("limit", buildJsonObject { })
            },
            "get_http_log" to buildJsonObject {
                put("id", buildJsonArray { })
            },
            "set_http_log_recording" to buildJsonObject {
                put("enabled", buildJsonObject { })
            },
            "get_cookies" to buildJsonObject {
                put("url", buildJsonArray { })
            },
            "set_cookie" to buildJsonObject {
                put("url", buildJsonObject { })
                put("cookie", "a=b")
            },
            "clear_cookies" to buildJsonObject {
                put("url", buildJsonArray { })
            },
            "eval_js" to buildJsonObject {
                put("js", buildJsonObject { })
            },
            "check_source" to buildJsonObject {
                put("urls", buildJsonObject { })
            },
        )
    }
}
