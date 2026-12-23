package io.legado.pack.manager

import io.legado.pack.api.ComponentKind
import io.legado.pack.api.ComponentSpec
import io.legado.pack.api.PackCallContext
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackCancelledException
import io.legado.pack.api.PackContext
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackExecutionPolicy
import io.legado.pack.api.PackHttpRequest
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackStorageLayout
import io.legado.pack.api.RelativePath
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * F6-01 capability audit: pack isolation through the production manager.
 *
 * Every test installs two real packs into a temporary `files/packs` tree with
 * [DefaultPackManager] and a fake JS runtime provider that captures the
 * manager-assembled [PackContext]. The production KV store, storage and HTTP
 * client (with its per-pack cookie directory) are then exercised exactly as a
 * pack would use them, including manager rebuild (new manager over the same
 * disk), disable (old ref/primitives fail), and uninstall (only the target
 * pack's directory disappears).
 */
class PackCapabilityAuditIsolationTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private fun managerFor(
        root: java.io.File,
        provider: FakeRuntimeProvider,
    ): Pair<DefaultPackManager, PackRegistry> {
        val environment = FakeEnvironment(root, mapOf(ComponentKind.JS to provider))
        val registry = PackRegistry()
        val manager = DefaultPackManager(
            environment,
            registry,
            executionPolicy = PackExecutionPolicy(
                defaultTimeoutMs = 5_000,
                hardTimeoutMs = 10_000,
                closeTimeoutMs = 1_000,
            ),
        )
        return manager to registry
    }

    private suspend fun install(
        manager: DefaultPackManager,
        id: String,
        commands: List<String> = listOf("hello"),
        capabilities: List<String> = listOf("SOURCE_COMMANDS"),
        network: String? = null,
        body: String = "globalThis.__packExports = { hello: function (arg) { return arg; } };",
    ) = PackFixtures.install(
        manager,
        PackFixtures.userscript(
            id = id,
            capabilities = capabilities,
            commands = commands,
            network = network,
            body = body,
        ),
    ).info

    private fun triggerAndCapture(
        manager: DefaultPackManager,
        id: String,
        contexts: Map<String, PackContext>,
        command: String = "hello",
    ): PackContext {
        val result = manager.invokeBlocking(PackId.require(id), command, "{}", PackCaller.Host)
        assertFalse("trigger command '$command' failed for $id: ${result.code} ${result.message}", result.isError)
        return checkNotNull(contexts[id]) { "provider did not load pack $id" }
    }

    private fun assertCancelled(message: String, block: () -> Unit) {
        try {
            block()
            org.junit.Assert.fail(message)
        } catch (_: PackCancelledException) {
            // expected fail-closed red card for an inactive revision
        }
    }

    @Test
    fun kvIsolationBetweenTwoPacksPersistsAcrossRebuildDisableAndUninstallTargetOnly() = runBlocking {
        val root = temp.newFolder("kv-packs")
        val layout = PackStorageLayout(root)
        val contexts = ConcurrentHashMap<String, PackContext>()
        fun newProvider() = FakeRuntimeProvider(loader = { ref, component, context, _ ->
            contexts[ref.id.value] = context
            FakeInstance(ref, component.id)
        })

        var provider = newProvider()
        val (manager, registry) = managerFor(root, provider)
        try {
            val infoA = install(manager, "kv-pack-a")
            val infoB = install(manager, "kv-pack-b")
            val contextA = triggerAndCapture(manager, "kv-pack-a", contexts)
            val contextB = triggerAndCapture(manager, "kv-pack-b", contexts)

            // Same key, different values; a key written by one pack is unseen by the other.
            contextA.kv.put("shared", "a-value")
            contextA.kv.put("only-a", "A")
            contextB.kv.put("shared", "b-value")
            contextB.kv.put("only-b", "B")
            assertEquals("a-value", contextA.kv.get("shared"))
            assertEquals("b-value", contextB.kv.get("shared"))
            assertNull(contextA.kv.get("only-b"))
            assertNull(contextB.kv.get("only-a"))
            assertEquals(setOf("shared", "only-a"), contextA.kv.keys())
            assertEquals(setOf("shared", "only-b"), contextB.kv.keys())

            val packA = PackId.require("kv-pack-a")
            val packB = PackId.require("kv-pack-b")
            val kvDirA = layout.kvDir(packA)
            val kvDirB = layout.kvDir(packB)
            assertEquals(2, checkNotNull(kvDirA.listFiles()).count { it.isFile && it.name.endsWith(".kv") })
            assertEquals(2, checkNotNull(kvDirB.listFiles()).count { it.isFile && it.name.endsWith(".kv") })
            assertTrue(kvDirA.canonicalPath.startsWith(layout.packDir(packA).canonicalPath))
            assertTrue(kvDirB.canonicalPath.startsWith(layout.packDir(packB).canonicalPath))

            // Rebuild: close the manager and recover a fresh one from the same disk.
            manager.close()
            contexts.clear()
            provider = newProvider()
            val (rebuilt, rebuiltRegistry) = managerFor(root, provider)
            try {
                val reloadedA = triggerAndCapture(rebuilt, "kv-pack-a", contexts)
                val reloadedB = triggerAndCapture(rebuilt, "kv-pack-b", contexts)
                assertEquals("a-value", reloadedA.kv.get("shared"))
                assertEquals("b-value", reloadedB.kv.get("shared"))
                assertNull(reloadedA.kv.get("only-b"))
                assertNull(reloadedB.kv.get("only-a"))
                assertEquals(setOf("shared", "only-a"), reloadedA.kv.keys())
                assertEquals(setOf("shared", "only-b"), reloadedB.kv.keys())

                // Disable old ref: every old primitive operation fails, stale ref admission fails,
                // and the other pack stays untouched.
                val staleA = reloadedA
                val disabled = rebuilt.setEnabled(packA, false)
                assertFalse(disabled.isError)
                assertCancelled("old kv.get must fail after disable") { staleA.kv.get("shared") }
                assertCancelled("old kv.put must fail after disable") { staleA.kv.put("shared", "late") }
                assertCancelled("old kv.remove must fail after disable") { staleA.kv.remove("shared") }
                assertCancelled("old kv.keys must fail after disable") { staleA.kv.keys() }
                val disabledCall = rebuilt.invokeBlocking(packA, "hello", "{}", PackCaller.Host)
                assertTrue("disabled pack call must fail", disabledCall.isError)
                assertEquals("PACK_DISABLED", disabledCall.code)
                val staleRefCall = rebuilt.invoke(
                    PackInvocation(
                        expectedRef = infoA.ref,
                        entry = PackEntryPoint.DirectCommand("hello"),
                        argJson = "{}",
                        caller = PackCaller.Host,
                    ),
                )
                assertTrue("old ref must not reach the disabled pack", staleRefCall.isError)
                assertEquals("b-value", reloadedB.kv.get("shared"))
                assertEquals(setOf("shared", "only-b"), reloadedB.kv.keys())

                // Uninstall only the target pack's directory; the other pack's KV stays readable.
                val report = rebuilt.uninstall(packA)
                assertTrue("uninstall must be clean: ${report.failure}", report.clean)
                assertTrue(report.residualPaths.isEmpty())
                assertFalse(layout.packDir(packA).exists())
                assertTrue(layout.packDir(packB).exists())
                assertEquals("b-value", reloadedB.kv.get("shared"))
                assertEquals(setOf("shared", "only-b"), reloadedB.kv.keys())
                assertEquals(2, checkNotNull(kvDirB.listFiles()).count { it.isFile && it.name.endsWith(".kv") })
                assertCancelled("old kv.write must fail after uninstall") {
                    staleA.kv.put("shared", "after-uninstall")
                }
                assertEquals(infoB.ref, rebuilt.info(packB)?.ref)
            } finally {
                rebuilt.close()
                rebuiltRegistry.close()
            }
        } finally {
            runCatching { manager.close() }
            runCatching { registry.close() }
        }
    }

    @Test
    fun fileDataIsolationBetweenTwoPacksPersistsAcrossRebuildAndUninstallTargetOnly() = runBlocking {
        val root = temp.newFolder("file-packs")
        val layout = PackStorageLayout(root)
        val contexts = ConcurrentHashMap<String, PackContext>()
        fun newProvider() = FakeRuntimeProvider(loader = { ref, component, context, _ ->
            contexts[ref.id.value] = context
            FakeInstance(ref, component.id)
        })

        var provider = newProvider()
        val (manager, registry) = managerFor(root, provider)
        try {
            install(
                manager,
                "file-pack-a",
                body = "globalThis.__packExports = { hello: function () { return { source: 'file-pack-a' }; } };",
            )
            install(
                manager,
                "file-pack-b",
                body = "globalThis.__packExports = { hello: function () { return { source: 'file-pack-b' }; } };",
            )
            val contextA = triggerAndCapture(manager, "file-pack-a", contexts)
            val contextB = triggerAndCapture(manager, "file-pack-b", contexts)

            val relative = RelativePath.require("accounts/state.json")
            val dataA = contextA.storage.dataFile(relative)
            val dataB = contextB.storage.dataFile(relative)
            assertNotEquals(dataA.canonicalPath, dataB.canonicalPath)
            dataA.writeText("a-file-value", Charsets.UTF_8)
            dataB.writeText("b-file-value", Charsets.UTF_8)
            assertEquals("a-file-value", dataA.readText(Charsets.UTF_8))
            assertEquals("b-file-value", dataB.readText(Charsets.UTF_8))
            assertTrue(dataA.canonicalPath.startsWith(layout.dataDir(PackId.require("file-pack-a")).canonicalPath))
            assertTrue(dataB.canonicalPath.startsWith(layout.dataDir(PackId.require("file-pack-b")).canonicalPath))

            // Code resources are read through the same per-pack storage; each pack
            // reads only its own revision's materialized body.
            val sourceA = contextA.storage.openResource(RelativePath.require("main.js")).use {
                String(it.readBytes(), Charsets.UTF_8)
            }
            val sourceB = contextB.storage.openResource(RelativePath.require("main.js")).use {
                String(it.readBytes(), Charsets.UTF_8)
            }
            assertTrue(sourceA.contains("source: 'file-pack-a'"))
            assertTrue(sourceB.contains("source: 'file-pack-b'"))
            assertFalse(sourceA.contains("source: 'file-pack-b'"))
            assertFalse(sourceB.contains("source: 'file-pack-a'"))

            // Rebuild: new manager/contexts over the same disk read the persisted data back.
            manager.close()
            contexts.clear()
            provider = newProvider()
            val (rebuilt, rebuiltRegistry) = managerFor(root, provider)
            try {
                val reloadedA = triggerAndCapture(rebuilt, "file-pack-a", contexts)
                val reloadedB = triggerAndCapture(rebuilt, "file-pack-b", contexts)
                assertEquals(
                    "a-file-value",
                    reloadedA.storage.dataFile(relative).readText(Charsets.UTF_8),
                )
                assertEquals(
                    "b-file-value",
                    reloadedB.storage.dataFile(relative).readText(Charsets.UTF_8),
                )

                // Disable old ref: old storage primitives fail, other pack still reads/writes.
                val staleA = reloadedA
                assertFalse(rebuilt.setEnabled(PackId.require("file-pack-a"), false).isError)
                assertCancelled("old openResource must fail after disable") {
                    staleA.storage.openResource(RelativePath.require("main.js")).close()
                }
                assertCancelled("old dataFile must fail after disable") {
                    staleA.storage.dataFile(relative)
                }
                assertEquals(
                    "b-file-value",
                    reloadedB.storage.dataFile(relative).readText(Charsets.UTF_8),
                )
                reloadedB.storage.dataFile(relative).writeText("b-file-updated", Charsets.UTF_8)

                val report = rebuilt.uninstall(PackId.require("file-pack-a"))
                assertTrue("uninstall must be clean: ${report.failure}", report.clean)
                assertFalse(layout.packDir(PackId.require("file-pack-a")).exists())
                assertTrue(layout.packDir(PackId.require("file-pack-b")).exists())
                assertEquals(
                    "b-file-updated",
                    reloadedB.storage.dataFile(relative).readText(Charsets.UTF_8),
                )
                assertCancelled("old dataFile must fail after uninstall") {
                    staleA.storage.dataFile(relative)
                }
            } finally {
                rebuilt.close()
                rebuiltRegistry.close()
            }
        } finally {
            runCatching { manager.close() }
            runCatching { registry.close() }
        }
    }

    @Test
    fun cookieJarsAreIsolatedBetweenTwoPacksAcrossRebuildClearDisableAndUninstall() = runBlocking {
        val root = temp.newFolder("cookie-packs")
        val layout = PackStorageLayout(root)
        val server = LoopbackCookieServer()
        val commands = listOf(
            "hello",
            "login-a", "login-b", "login-default",
            "me-a", "me-b", "me-default",
            "clear-a", "clear-b", "clear-default",
        )
        val contexts = ConcurrentHashMap<String, PackContext>()
        fun newProvider() = FakeRuntimeProvider(loader = { ref: PackRef, component: ComponentSpec, context: PackContext, _: PackCallContext ->
            contexts[ref.id.value] = context
            FakeInstance(
                ref,
                component.id,
                invoker = { command, _, call ->
                    fun execute(path: String, jar: String?): String {
                        val response = context.http.execute(
                            PackHttpRequest("GET", server.baseUrl + path, cookieJar = jar),
                            call,
                        )
                        return response.use { String(it.bodyStream().readBytes(), Charsets.UTF_8) }
                    }
                    fun cookieJson(cookie: String): String =
                        "{\"cookie\":\"" + cookie.replace("\\", "\\\\").replace("\"", "\\\"") + "\"}"
                    val owner = ref.id.value
                    when (command) {
                        "login-a" -> {
                            execute("/login/$owner-a", "acct-a")
                            "{}"
                        }

                        "login-b" -> {
                            execute("/login/$owner-b", "acct-b")
                            "{}"
                        }

                        "login-default" -> {
                            execute("/login/$owner-default", null)
                            "{}"
                        }

                        "me-a" -> cookieJson(execute("/me", "acct-a"))
                        "me-b" -> cookieJson(execute("/me", "acct-b"))
                        "me-default" -> cookieJson(execute("/me", null))
                        "clear-a" -> {
                            context.http.cookieClear("acct-a")
                            "{}"
                        }

                        "clear-b" -> {
                            context.http.cookieClear("acct-b")
                            "{}"
                        }

                        "clear-default" -> {
                            context.http.cookieClear(null)
                            "{}"
                        }

                        else -> "{}"
                    }
                },
            )
        })

        fun callCookie(manager: DefaultPackManager, id: String, command: String): String {
            val result = manager.invokeBlocking(PackId.require(id), command, "{}", PackCaller.Host)
            assertFalse("$id/$command failed: ${result.code} ${result.message}", result.isError)
            return result.dataJson.orEmpty()
        }

        fun assertCookieContains(json: String, expected: String) {
            assertTrue("expected cookie '$expected' in $json", json.contains("\"cookie\":\"$expected\""))
        }

        val packA = PackId.require("cookie-pack-a")
        val packB = PackId.require("cookie-pack-b")
        var provider = newProvider()
        val (manager, registry) = managerFor(root, provider)
        try {
            install(manager, "cookie-pack-a", commands = commands, capabilities = listOf("HTTP"), network = "patterns:127.0.0.1")
            install(manager, "cookie-pack-b", commands = commands, capabilities = listOf("HTTP"), network = "patterns:127.0.0.1")

            // Pack A populates its named and default jars.
            callCookie(manager, "cookie-pack-a", "login-a")
            callCookie(manager, "cookie-pack-a", "login-default")
            assertCookieContains(callCookie(manager, "cookie-pack-a", "me-a"), "sid=cookie-pack-a-a-tok")
            assertCookieContains(callCookie(manager, "cookie-pack-a", "me-default"), "sid=cookie-pack-a-default-tok")

            // Pack B's same-named jar and default jar are still empty: no cross-pack reading.
            assertCookieContains(callCookie(manager, "cookie-pack-b", "me-a"), "")
            assertCookieContains(callCookie(manager, "cookie-pack-b", "me-b"), "")
            assertCookieContains(callCookie(manager, "cookie-pack-b", "me-default"), "")
            assertCookieContains(callCookie(manager, "cookie-pack-a", "me-b"), "")

            // Pack B logs in with the same jar name and default jar; A is unaffected.
            callCookie(manager, "cookie-pack-b", "login-a")
            callCookie(manager, "cookie-pack-b", "login-default")
            assertCookieContains(callCookie(manager, "cookie-pack-b", "me-a"), "sid=cookie-pack-b-a-tok")
            assertCookieContains(callCookie(manager, "cookie-pack-b", "me-default"), "sid=cookie-pack-b-default-tok")
            assertCookieContains(callCookie(manager, "cookie-pack-a", "me-a"), "sid=cookie-pack-a-a-tok")
            assertCookieContains(callCookie(manager, "cookie-pack-a", "me-default"), "sid=cookie-pack-a-default-tok")

            // Disk files live under each pack's own cookies/ directory and never blend.
            val dirA = layout.cookiesDir(packA)
            val dirB = layout.cookiesDir(packB)
            val jarAA = java.io.File(dirA, "acct-a.json")
            val jarAB = java.io.File(dirB, "acct-a.json")
            val defaultA = java.io.File(dirA, "cookies.json")
            val defaultB = java.io.File(dirB, "cookies.json")
            assertTrue(jarAA.isFile)
            assertTrue(jarAB.isFile)
            assertTrue(defaultA.isFile)
            assertTrue(defaultB.isFile)
            assertTrue(jarAA.readText().contains("cookie-pack-a-a-tok"))
            assertFalse(jarAA.readText().contains("cookie-pack-b-a-tok"))
            assertTrue(jarAB.readText().contains("cookie-pack-b-a-tok"))
            assertFalse(jarAB.readText().contains("cookie-pack-a-a-tok"))
            assertTrue(defaultA.readText().contains("cookie-pack-a-default-tok"))
            assertFalse(defaultA.readText().contains("cookie-pack-b-default-tok"))
            assertTrue(defaultB.readText().contains("cookie-pack-b-default-tok"))
            assertFalse(defaultB.readText().contains("cookie-pack-a-default-tok"))

            // Rebuild: cookies persist across manager reconstruction.
            manager.close()
            contexts.clear()
            provider = newProvider()
            val (rebuilt, rebuiltRegistry) = managerFor(root, provider)
            try {
                assertCookieContains(callCookie(rebuilt, "cookie-pack-a", "me-a"), "sid=cookie-pack-a-a-tok")
                assertCookieContains(callCookie(rebuilt, "cookie-pack-b", "me-a"), "sid=cookie-pack-b-a-tok")
                assertCookieContains(callCookie(rebuilt, "cookie-pack-a", "me-default"), "sid=cookie-pack-a-default-tok")
                assertCookieContains(callCookie(rebuilt, "cookie-pack-b", "me-default"), "sid=cookie-pack-b-default-tok")

                // Clear pack A's named jar only; B and A's default jar keep their cookies.
                callCookie(rebuilt, "cookie-pack-a", "clear-a")
                assertCookieContains(callCookie(rebuilt, "cookie-pack-a", "me-a"), "")
                assertCookieContains(callCookie(rebuilt, "cookie-pack-b", "me-a"), "sid=cookie-pack-b-a-tok")
                assertCookieContains(callCookie(rebuilt, "cookie-pack-a", "me-default"), "sid=cookie-pack-a-default-tok")
                assertTrue(
                    "cleared jar must be rewritten empty on disk",
                    jarAA.readText().replace(" ", "").contains("\"cookies\":[]"),
                )

                // Disable pack A: old captured clients fail closed; pack B keeps working.
                callCookie(rebuilt, "cookie-pack-a", "login-a")
                val staleA = checkNotNull(contexts["cookie-pack-a"])
                assertFalse(rebuilt.setEnabled(packA, false).isError)
                val call = PackCallContext.after(
                    requestId = "cookie-audit-stale",
                    packRef = staleA.ref,
                    caller = PackCaller.Host,
                    timeoutMs = 2_000,
                )
                assertCancelled("old http execute must fail after disable") {
                    staleA.http.execute(PackHttpRequest("GET", server.baseUrl + "/me", cookieJar = "acct-a"), call).close()
                }
                assertCancelled("old cookieClear must fail after disable") {
                    staleA.http.cookieClear("acct-a")
                }
                val disabledCall = rebuilt.invokeBlocking(packA, "me-a", "{}", PackCaller.Host)
                assertTrue(disabledCall.isError)
                assertEquals("PACK_DISABLED", disabledCall.code)
                assertCookieContains(callCookie(rebuilt, "cookie-pack-b", "me-a"), "sid=cookie-pack-b-a-tok")

                // Uninstall pack A: its cookie directory is gone; pack B's cookies remain valid.
                val report = rebuilt.uninstall(packA)
                assertTrue("uninstall must be clean: ${report.failure}", report.clean)
                assertFalse(dirA.exists())
                assertTrue(dirB.isDirectory)
                assertCookieContains(callCookie(rebuilt, "cookie-pack-b", "me-a"), "sid=cookie-pack-b-a-tok")
                assertCookieContains(callCookie(rebuilt, "cookie-pack-b", "me-default"), "sid=cookie-pack-b-default-tok")
            } finally {
                rebuilt.close()
                rebuiltRegistry.close()
            }
        } finally {
            runCatching { manager.close() }
            runCatching { registry.close() }
            server.close()
        }
    }

    /**
     * Tiny loopback HTTP server for the cookie tests: `/login/<who>` sets
     * `sid=<who>-tok` and `/me` echoes the Cookie header it actually received.
     */
    private class LoopbackCookieServer : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val baseUrl: String = "http://127.0.0.1:${socket.localPort}"
        val requests = CopyOnWriteArrayList<String>()

        private val thread = Thread {
            while (!socket.isClosed) {
                try {
                    socket.accept().use { connection -> handle(connection) }
                } catch (_: Exception) {
                    if (socket.isClosed) break
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        private fun handle(connection: java.net.Socket) {
            val reader = BufferedReader(
                InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8),
            )
            val requestLine = reader.readLine() ?: return
            val path = requestLine.split(' ').getOrNull(1)?.substringBefore('?') ?: return
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val separator = line.indexOf(':')
                if (separator > 0) {
                    headers[line.substring(0, separator).trim().lowercase()] =
                        line.substring(separator + 1).trim()
                }
            }
            requests += path
            val body: String
            val extraHeaders = StringBuilder()
            if (path.startsWith("/login/")) {
                val who = path.removePrefix("/login/")
                body = ""
                extraHeaders.append("Set-Cookie: sid=$who-tok; Path=/\r\n")
            } else if (path == "/me") {
                body = headers["cookie"].orEmpty()
            } else {
                body = ""
            }
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            val head = StringBuilder()
                .append("HTTP/1.1 200 OK\r\n")
                .append("Content-Length: ${bytes.size}\r\n")
                .append("Connection: close\r\n")
                .append(extraHeaders)
                .append("\r\n")
            val output = connection.getOutputStream()
            output.write(head.toString().toByteArray(StandardCharsets.US_ASCII))
            output.write(bytes)
            output.flush()
        }

        override fun close() {
            socket.close()
            thread.interrupt()
        }
    }
}
