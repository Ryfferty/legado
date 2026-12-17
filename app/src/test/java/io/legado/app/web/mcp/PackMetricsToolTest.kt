package io.legado.app.web.mcp

import io.legado.app.help.pack.FakePackManager
import io.legado.app.help.pack.HostMcpToolNames
import io.legado.app.help.pack.PackToolPermissionStore
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackId
import io.legado.pack.api.PackMetricsReader
import io.legado.pack.api.PackMetricsSnapshot
import io.legado.pack.api.PackRef
import io.legado.pack.api.RevisionId
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * X3 `pack_metrics` MCP 契约：唯一只读工具、字段/类型/单位、错误封套、
 * 大整数 decimal-string 编码、保留名大小写冲突、调用无副作用。
 * 令牌保护（无 token 401）由既有 `McpApplicationTest` 覆盖，本类不改 McpAccess。
 */
class PackMetricsToolTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private fun permissions(): PackToolPermissionStore =
        PackToolPermissionStore(File(temp.newFolder(), "grants.json"))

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

    private fun ref(): PackRef = PackRef(
        id = PackId.require("demo.pack"),
        revision = RevisionId.require("a".repeat(64)),
        epoch = 3L,
    )

    private fun jsCache(): PackMetricsSnapshot.JsCacheSnapshot = PackMetricsSnapshot.JsCacheSnapshot(
        scope = "host-provider",
        entries = 2,
        sourceChars = 1234L,
        maxEntries = 32,
        maxSourceChars = 8_388_608L,
        reason = null,
    )

    private fun dexCache(): PackMetricsSnapshot.DexCacheSnapshot = PackMetricsSnapshot.DexCacheSnapshot(
        scope = "host-provider",
        loaders = 1,
        maxLoaders = 32,
        evictable = false,
        reason = null,
    )

    private fun snapshot(
        generation: Long = 7L,
        elapsedMs: Long = 12L,
        workerCpuMs: Long? = 450L,
        networkBytesIn: Long = 10L,
        networkBytesOut: Long = 20L,
        logBytes: Long = 30L,
        queueRejectedCount: Long = 1L,
        timeoutCount: Long = 2L,
        js: PackMetricsSnapshot.JsCacheSnapshot? = jsCache(),
        dex: PackMetricsSnapshot.DexCacheSnapshot? = dexCache(),
        httpReason: String? = null,
    ): PackMetricsSnapshot = PackMetricsSnapshot(
        schemaVersion = 1,
        ref = ref(),
        recordGeneration = generation,
        counters = PackMetricsSnapshot.Counters(
            elapsedMs = elapsedMs,
            workerCpuMs = workerCpuMs,
            workerCpuReason = if (workerCpuMs == null) "cpu-clock-unavailable" else null,
            networkBytesIn = networkBytesIn,
            networkBytesOut = networkBytesOut,
            logBytes = logBytes,
            queueRejectedCount = queueRejectedCount,
            timeoutCount = timeoutCount,
            overflow = false,
        ),
        kv = PackMetricsSnapshot.KvUsage(
            usedBytes = 4096L,
            limitBytes = 64L * 1024 * 1024,
            basis = "committed-kv-file-bytes",
        ),
        worker = PackMetricsSnapshot.WorkerState(
            queueDepth = 1,
            queueCapacity = 2,
            running = true,
            quarantined = false,
        ),
        httpCache = PackMetricsSnapshot.HttpCacheSnapshot(
            scope = "pack-epoch",
            proxyClientCount = 1,
            proxyClientLimit = 32,
            directClientCreated = true,
            namedJarCount = 2,
            reason = httpReason,
        ),
        jsCache = js,
        dexCache = dex,
        notes = listOf("cpu-sample-failed"),
        limitations = listOf(
            "trusted DEX/native code can bypass framework primitives; counters are lower bounds",
            "workerCpuMs covers only the pack worker's current thread",
            "JS/DEX caches are host-shared provider state and are not owned by this pack",
            "snapshot sub-items are read under their own locks; not globally atomic",
        ),
    )

    private class FakeMetricsReader(
        private val result: PackMetricsSnapshot? = null,
        private val failure: PackException? = null,
    ) : PackMetricsReader {
        var reads = 0
            private set

        override fun readMetrics(id: PackId): PackMetricsSnapshot? {
            reads += 1
            failure?.let { throw it }
            return result
        }
    }

    private fun tools(reader: PackMetricsReader?, manager: FakePackManager = FakePackManager()): McpPackTools =
        McpPackTools(
            managerProvider = { manager },
            permissions = permissions(),
            metricsReaderProvider = { reader },
        )

    private fun query(tools: McpPackTools, vararg arguments: Pair<String, JsonElement>) =
        tools.metricsResult(buildJsonObject { arguments.forEach { (key, value) -> put(key, value) } })

    private fun dataOf(result: io.modelcontextprotocol.kotlin.sdk.types.CallToolResult): JsonObject =
        result.structuredContent!!["data"]!!.jsonObject

    private fun codeOf(result: io.modelcontextprotocol.kotlin.sdk.types.CallToolResult): String =
        result.structuredContent!!["code"]!!.jsonPrimitive.content

    @Test(timeout = 30_000)
    fun registerAndSuccessEnvelopeIsConsistent() = runBlocking {
        val server = newServer()
        val tools = tools(FakeMetricsReader(snapshot()))
        tools.register(server)

        assertTrue(server.tools.containsKey("pack_metrics"))
        val result = query(tools, "id" to Json.parseToJsonElement("\"demo.pack\""))
        assertEquals("OK", codeOf(result))
        assertFalse(result.isError == true)

        val data = dataOf(result)
        assertEquals(
            setOf(
                "schemaVersion",
                "pack",
                "counters",
                "kv",
                "worker",
                "caches",
                "lifetime",
                "notes",
                "limitations",
            ),
            data.keys,
        )
        val text = (result.content.single() as TextContent).text
        assertEquals("text and structuredContent must carry the same object", result.structuredContent, Json.parseToJsonElement(text))
        server.close()
    }

    @Test(timeout = 30_000)
    fun outputFieldsAndTypesMatchSchema() = runBlocking {
        val server = newServer()
        val tools = tools(FakeMetricsReader(snapshot()))
        tools.register(server)
        val envelope = query(tools, "id" to Json.parseToJsonElement("\"demo.pack\""))
        assertEquals("metrics query failed: ${envelope.structuredContent}", "OK", codeOf(envelope))
        val data = dataOf(envelope)

        assertEquals(1, data["schemaVersion"]!!.jsonPrimitive.content.toInt())
        val pack = data["pack"]!!.jsonObject
        assertEquals("demo.pack", pack["id"]!!.jsonPrimitive.content)
        assertEquals("a".repeat(64), pack["revision"]!!.jsonPrimitive.content)
        assertEquals(3L, pack["epoch"]!!.jsonPrimitive.long)

        val counters = data["counters"]!!.jsonObject
        assertEquals(12L, counters["elapsedMs"]!!.jsonPrimitive.long)
        assertEquals(450L, counters["workerCpuMs"]!!.jsonPrimitive.long)
        assertEquals(10L, counters["networkBytesIn"]!!.jsonPrimitive.long)
        assertEquals(20L, counters["networkBytesOut"]!!.jsonPrimitive.long)
        assertEquals(30L, counters["logBytes"]!!.jsonPrimitive.long)
        assertEquals(1L, counters["queueRejectedCount"]!!.jsonPrimitive.long)
        assertEquals(2L, counters["timeoutCount"]!!.jsonPrimitive.long)

        val kv = data["kv"]!!.jsonObject
        assertEquals(4096L, kv["usedBytes"]!!.jsonPrimitive.long)
        assertEquals(64L * 1024 * 1024, kv["limitBytes"]!!.jsonPrimitive.long)
        assertEquals("committed-kv-file-bytes", kv["basis"]!!.jsonPrimitive.content)

        val worker = data["worker"]!!.jsonObject
        assertEquals(1, worker["queueDepth"]!!.jsonPrimitive.content.toInt())
        assertEquals(2, worker["queueCapacity"]!!.jsonPrimitive.content.toInt())
        assertTrue(worker["running"]!!.jsonPrimitive.booleanOrNull == true)
        assertFalse(worker["quarantined"]!!.jsonPrimitive.booleanOrNull == true)

        val http = data["caches"]!!.jsonObject["http"]!!.jsonObject
        assertEquals("pack-epoch", http["scope"]!!.jsonPrimitive.content)
        assertEquals(1, http["proxyClientCount"]!!.jsonPrimitive.content.toInt())
        assertEquals(32, http["proxyClientLimit"]!!.jsonPrimitive.content.toInt())
        assertTrue(http["directClientCreated"]!!.jsonPrimitive.booleanOrNull == true)
        assertEquals(2, http["namedJarCount"]!!.jsonPrimitive.content.toInt())
        assertNull(http["reason"])

        val js = data["caches"]!!.jsonObject["js"]!!.jsonObject
        assertEquals("host-provider", js["scope"]!!.jsonPrimitive.content)
        assertEquals(2, js["entries"]!!.jsonPrimitive.content.toInt())
        assertEquals(1234L, js["sourceChars"]!!.jsonPrimitive.long)
        assertEquals(32, js["maxEntries"]!!.jsonPrimitive.content.toInt())
        assertEquals(8_388_608L, js["maxSourceChars"]!!.jsonPrimitive.long)

        val dex = data["caches"]!!.jsonObject["dex"]!!.jsonObject
        assertEquals(1, dex["loaders"]!!.jsonPrimitive.content.toInt())
        assertEquals(32, dex["maxLoaders"]!!.jsonPrimitive.content.toInt())
        assertEquals(false, dex["evictable"]!!.jsonPrimitive.booleanOrNull)

        val lifetime = data["lifetime"]!!.jsonObject
        assertEquals("current-record-in-process", lifetime["counters"]!!.jsonPrimitive.content)
        assertEquals(7L, lifetime["generation"]!!.jsonPrimitive.long)
        assertEquals(3L, lifetime["measurementEpoch"]!!.jsonPrimitive.long)
        assertEquals(1, data["notes"]!!.jsonArray.size)
        assertEquals(4, data["limitations"]!!.jsonArray.size)

        // Provider caches absent (plain JVM host): object-level null, never fake 0.
        val nullCaches = tools(FakeMetricsReader(snapshot(js = null, dex = null)))
        val nullData = dataOf(query(nullCaches, "id" to Json.parseToJsonElement("\"demo.pack\"")))
        assertTrue(nullData["caches"]!!.jsonObject["js"] is JsonNull)
        assertTrue(nullData["caches"]!!.jsonObject["dex"] is JsonNull)
        server.close()
    }

    @Test(timeout = 30_000)
    fun unknownArgumentRejected() {
        val tools = tools(FakeMetricsReader(snapshot()))
        val result = tools.metricsResult(
            buildJsonObject {
                put("id", "demo.pack")
                put("reset", true)
            },
        )
        assertEquals(PackErrorCode.INVALID_REQUEST.wire, codeOf(result))
        assertTrue(result.isError == true)
        assertTrue(result.structuredContent!!["message"]!!.jsonPrimitive.content.contains("reset"))
    }

    @Test(timeout = 30_000)
    fun missingIdRejected() {
        val tools = tools(FakeMetricsReader(snapshot()))
        assertEquals(
            PackErrorCode.INVALID_REQUEST.wire,
            codeOf(tools.metricsResult(JsonObject(emptyMap()))),
        )
        assertEquals(
            PackErrorCode.INVALID_REQUEST.wire,
            codeOf(tools.metricsResult(buildJsonObject { put("id", "  ") })),
        )
    }

    @Test(timeout = 30_000)
    fun readerUnavailableReportsMetricsUnavailable() {
        val tools = McpPackTools(
            managerProvider = { FakePackManager() },
            permissions = permissions(),
        )
        val result = tools.metricsResult(buildJsonObject { put("id", "demo.pack") })
        assertEquals("METRICS_UNAVAILABLE", codeOf(result))
        assertTrue(result.isError == true)
    }

    @Test(timeout = 30_000)
    fun unknownPackReportsPackNotFound() {
        val tools = tools(FakeMetricsReader(result = null))
        val result = tools.metricsResult(buildJsonObject { put("id", "demo.pack") })
        assertEquals(PackErrorCode.PACK_NOT_FOUND.wire, codeOf(result))
        assertTrue(result.isError == true)
    }

    @Test(timeout = 30_000)
    fun readerFailureMapsToDiagnosticWireCode() {
        val ioFailure = tools(
            FakeMetricsReader(
                failure = PackException(
                    PackDiagnostic(PackErrorCode.IO_FAILED, "cannot list KV directory"),
                ),
            ),
        )
        val ioResult = ioFailure.metricsResult(buildJsonObject { put("id", "demo.pack") })
        assertEquals(PackErrorCode.IO_FAILED.wire, codeOf(ioResult))
        assertTrue(ioResult.isError == true)
        assertEquals(
            PackErrorCode.IO_FAILED.wire,
            ioResult.structuredContent!!["data"]!!.jsonObject["code"]!!.jsonPrimitive.content,
        )

        val cancelled = tools(
            FakeMetricsReader(
                failure = PackException(
                    PackDiagnostic(PackErrorCode.CANCELLED, "pack revision changed while metrics were being read"),
                ),
            ),
        )
        val cancelledResult = cancelled.metricsResult(buildJsonObject { put("id", "demo.pack") })
        assertEquals(PackErrorCode.CANCELLED.wire, codeOf(cancelledResult))
        assertTrue(cancelledResult.isError == true)
    }

    @Test(timeout = 30_000)
    fun largeCountersEncodeDecimalStringsAtJsSafeIntegerBoundary() {
        val tools = tools(
            FakeMetricsReader(
                snapshot(
                    elapsedMs = 9_007_199_254_740_991L,
                    networkBytesIn = 9_007_199_254_740_992L,
                ),
            ),
        )
        val counters = dataOf(query(tools, "id" to Json.parseToJsonElement("\"demo.pack\"")))["counters"]!!.jsonObject

        val max = counters["elapsedMs"]!!.jsonPrimitive
        assertFalse("2^53-1 stays a JSON number", max.isString)
        assertEquals("9007199254740991", max.content)

        val beyond = counters["networkBytesIn"]!!.jsonPrimitive
        assertTrue("2^53 is encoded as a decimal string, not silently rounded", beyond.isString)
        assertEquals("9007199254740992", beyond.content)
    }

    @Test(timeout = 30_000)
    fun workerCpuNullEncodedAsJsonNull() {
        val nullCpu = tools(FakeMetricsReader(snapshot(workerCpuMs = null)))
        val nullCounters = dataOf(query(nullCpu, "id" to Json.parseToJsonElement("\"demo.pack\"")))["counters"]!!.jsonObject
        assertTrue(nullCounters["workerCpuMs"] is JsonNull)

        val presentCpu = tools(FakeMetricsReader(snapshot(workerCpuMs = 0L)))
        val presentCounters = dataOf(query(presentCpu, "id" to Json.parseToJsonElement("\"demo.pack\"")))["counters"]!!.jsonObject
        assertEquals(0L, presentCounters["workerCpuMs"]!!.jsonPrimitive.long)
        assertFalse(presentCounters["workerCpuMs"]!!.jsonPrimitive.isString)
    }

    @Test(timeout = 30_000)
    fun reservedNameConflictsCaseInsensitive() {
        assertTrue(HostMcpToolNames.isReserved("pack_metrics"))
        assertTrue(HostMcpToolNames.isReserved("Pack_Metrics"))
        assertTrue(HostMcpToolNames.isReserved("PACK_METRICS"))
        assertTrue(HostMcpToolNames.PACK_MANAGEMENT.contains("pack_metrics"))
        assertTrue(HostMcpToolNames.RESERVED.contains("pack_metrics"))
    }

    @Test(timeout = 30_000)
    fun metricsQueryHasNoSideEffects() {
        val manager = FakePackManager()
        val reader = FakeMetricsReader(snapshot())
        val tools = tools(reader, manager)
        val listCallsBefore = manager.listCalls

        val result = tools.metricsResult(buildJsonObject { put("id", "demo.pack") })

        assertEquals("OK", codeOf(result))
        assertEquals(1, reader.reads)
        assertEquals("pack_metrics must not call manager.list()", listCallsBefore, manager.listCalls)
        assertEquals("pack_metrics must not execute self-tests", 0, manager.selfTestCount)
        assertNull(manager.lastInvocation)
        assertNull(manager.lastBlockingInvocation)
    }
}