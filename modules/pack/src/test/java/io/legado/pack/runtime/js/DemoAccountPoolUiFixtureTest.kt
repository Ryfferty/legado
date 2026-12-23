package io.legado.pack.runtime.js

import io.legado.pack.TestPacks
import io.legado.pack.api.ComponentSpec
import io.legado.pack.api.NativeAbi
import io.legado.pack.api.PackCallContext
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackCapability
import io.legado.pack.api.PackComponentInvoker
import io.legado.pack.api.PackContext
import io.legado.pack.api.PackCrypto
import io.legado.pack.api.PackHttpClient
import io.legado.pack.api.PackHttpRequest
import io.legado.pack.api.PackHttpResponse
import io.legado.pack.api.PackId
import io.legado.pack.api.PackKeyValueStore
import io.legado.pack.api.PackLogLevel
import io.legado.pack.api.PackLogger
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackPlatform
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackStorage
import io.legado.pack.api.RelativePath
import io.legado.pack.api.RevisionId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipFile

/**
 * F6-01 capability audit fixture for the package-built account management page.
 *
 * The shipped `sample-packs/demo-account-pool` declares `ui.pages` (one form
 * page backed by the `accounts` command and one static in-pack HTML page),
 * while the account entity itself is owned by the pack in its own KV/cookie
 * storage. This JVM test parses the real manifest, checks the shipped ZIP is
 * byte-consistent with its source files, and executes the real `main.js`
 * through [JsPackRuntimeProvider] against an in-memory host context so the
 * page command's KV read/write and cookieClear calls are proven without a
 * device or network.
 */
class DemoAccountPoolUiFixtureTest {

    private fun repoRoot(): File {
        var candidate: File? = File(System.getProperty("user.dir")).absoluteFile
        while (candidate != null) {
            if (File(candidate, "sample-packs/demo-account-pool/pack.json").isFile) {
                return candidate
            }
            candidate = candidate.parentFile
        }
        error("cannot locate repo root from ${System.getProperty("user.dir")}")
    }

    private fun samplePackDir(): File = File(repoRoot(), "sample-packs/demo-account-pool")

    /**
     * The shipped ZIP is built from LF sources, but a fresh checkout may store the
     * working-tree text files with CRLF (`core.autocrlf=true` on Windows; the
     * repository has no `.gitattributes`). Undo that conversion before the byte
     * comparison by dropping only a CR that directly precedes an LF. The ZIP side
     * is still compared verbatim, so an entry that itself carries CRLF fails.
     */
    private fun ByteArray.withoutCheckoutCrLf(): ByteArray {
        val out = ByteArrayOutputStream(size)
        for (index in indices) {
            val byte = this[index].toInt() and 0xFF
            val next = if (index + 1 < size) this[index + 1].toInt() and 0xFF else -1
            if (byte == '\r'.code && next == '\n'.code) continue
            out.write(byte)
        }
        return out.toByteArray()
    }

    @Test
    fun samplePackUiDeclarationMatchesZipAndManifest() {
        val packDir = samplePackDir()
        val packJson = File(packDir, "pack.json").readText(Charsets.UTF_8)
        val manifest = TestPacks.parseValid(packJson)

        assertEquals(PackId.require("demo-account-pool"), manifest.id)
        assertTrue(PackCapability.UI in manifest.capabilities)
        assertTrue(PackCapability.KV in manifest.capabilities)
        assertTrue(PackCapability.HTTP in manifest.capabilities)
        assertTrue(manifest.ui.commandReferences().contains("accounts"))
        assertEquals(listOf("accounts-page", "accounts-guide"), manifest.ui.pages.map { it.id })

        val form = manifest.ui.pages.first { it.id == "accounts-page" }
        assertEquals("accounts", form.command)
        assertNull("form page must use the command template", form.path)
        val guide = manifest.ui.pages.first { it.id == "accounts-guide" }
        assertNull("web page must not declare a command", guide.command)
        assertEquals(RelativePath.require("page/accounts.html"), guide.path)

        val expectedEntries = listOf("pack.json", "main.js", "page/accounts.html")
        ZipFile(File(packDir, "demo-account-pool.zip")).use { zip ->
            val actualEntries = zip.entries().asSequence().map { it.name }.toList()
            assertEquals(expectedEntries, actualEntries)
            expectedEntries.forEach { name ->
                val entry = checkNotNull(zip.getEntry(name)) { "zip is missing $name" }
                val fromZip = zip.getInputStream(entry).use { it.readBytes() }
                val fromSource = File(packDir, name).readBytes().withoutCheckoutCrLf()
                assertTrue(
                    "zip entry $name differs from its source file",
                    fromSource.contentEquals(fromZip),
                )
            }
        }

        // The in-pack WebView fixture is a static, script-free page.
        val html = File(packDir, "page/accounts.html").readText(Charsets.UTF_8)
        assertTrue(html.contains("账号池说明"))
        assertFalse("static WebView fixture must not contain scripts", html.contains("<script"))
    }

    @Test
    fun accountFormCommandReadsAndWritesPackKvAndClearsNamedCookieJars() {
        val packDir = samplePackDir()
        val manifest = TestPacks.parseValid(File(packDir, "pack.json").readText(Charsets.UTF_8))
        val mainJs = File(packDir, "main.js").readText(Charsets.UTF_8)
        val context = SamplePackContext(manifest, mainJs)
        val provider = JsPackRuntimeProvider()
        val instance = provider.load(
            context.ref,
            manifest.components.single(),
            context,
            context.call(),
        )
        try {
            // Entering the form page asks the pack command for its schema; the
            // label/value fields come from the pack's own KV entities.
            val schemaBefore = instance.invoke("accounts", """{"action":"schema"}""", context.call())
            assertTrue(schemaBefore.contains("\"name\":\"nameA\""))
            assertTrue(schemaBefore.contains("\"name\":\"nameB\""))
            assertTrue(schemaBefore.contains("\"name\":\"clearA\""))
            assertTrue(schemaBefore.contains("\"name\":\"clearB\""))
            assertTrue(schemaBefore.contains("\"value\":\"alice\""))
            assertTrue(schemaBefore.contains("\"value\":\"bob\""))
            assertTrue(schemaBefore.contains("\"submitLabel\""))
            assertTrue(context.values.isEmpty())

            // Submitting writes the package-owned account entities into the pack KV
            // and clears only the named jar requested by the switch.
            val submitted = instance.invoke(
                "accounts",
                """{"action":"submit","values":{"nameA":"carol","nameB":"dave","clearA":true,"clearB":false}}""",
                context.call(),
            )
            assertTrue(submitted.contains("saved accounts to pack KV"))
            val stored = checkNotNull(context.values["accounts"]) {
                "account entities must be persisted in the pack KV"
            }
            assertTrue(stored.contains("\"acct-a\":\"carol\""))
            assertTrue(stored.contains("\"acct-b\":\"dave\""))
            assertEquals(listOf("acct-a"), context.cookieClears.toList())

            // Re-entering the page reads the saved entities back from pack KV.
            val schemaAfter = instance.invoke("accounts", """{"action":"schema"}""", context.call())
            assertTrue(schemaAfter.contains("\"value\":\"carol\""))
            assertTrue(schemaAfter.contains("\"value\":\"dave\""))
            assertFalse(schemaAfter.contains("\"value\":\"alice\""))

            // Invalid input is rejected before any write or cookie clear.
            val rejected = instance.invoke(
                "accounts",
                """{"action":"submit","values":{"nameA":"","nameB":"dave"}}""",
                context.call(),
            )
            assertTrue(rejected.contains("\"ok\":false"))
            assertEquals(stored, context.values["accounts"])
            assertEquals(listOf("acct-a"), context.cookieClears.toList())
        } finally {
            assertTrue("leaving the page must release the JS instance", instance.close().released)
        }
    }

    /** Host-only context for the sample JS: real storage semantics, no network. */
    private class SamplePackContext(
        override val manifest: PackManifest,
        source: String,
    ) : PackContext {
        override val ref = PackRef(manifest.id, RevisionId.require("a".repeat(64)), 1L)
        override val platform = PackPlatform(36, setOf(NativeAbi.X86_64))
        override val limits = PackResourceLimits()
        private val entry: String = (manifest.components.single() as ComponentSpec.Js).entry.value
        private val sourceBytes = source.toByteArray(Charsets.UTF_8)
        val values = ConcurrentHashMap<String, String>()
        val cookieClears = CopyOnWriteArrayList<String?>()

        override val storage = object : PackStorage {
            override fun openResource(relative: RelativePath): InputStream {
                if (relative.value != entry) throw IllegalArgumentException("unexpected resource ${relative.value}")
                return ByteArrayInputStream(sourceBytes)
            }

            override fun resourceExists(relative: RelativePath): Boolean = relative.value == entry

            override fun dataFile(relative: RelativePath): File =
                error("JS must never receive raw files")
        }

        override val kv = object : PackKeyValueStore {
            override fun get(key: String): String? = values[key]

            override fun put(key: String, value: String) {
                values[key] = value
            }

            override fun remove(key: String) {
                values.remove(key)
            }

            override fun keys(): Set<String> = values.keys
        }

        override val http = object : PackHttpClient {
            override fun execute(request: PackHttpRequest, call: PackCallContext): PackHttpResponse =
                error("accounts command must not perform network I/O")

            override fun cookieClear(jar: String?) {
                cookieClears += jar
            }
        }

        override val crypto = object : PackCrypto {
            override fun digest(algorithm: String, data: ByteArray): ByteArray = error("unused")

            override fun hmac(algorithm: String, key: ByteArray, data: ByteArray): ByteArray = error("unused")

            override fun cipher(spec: String, key: ByteArray, iv: ByteArray?, data: ByteArray): ByteArray =
                error("unused")
        }

        override val logger = object : PackLogger {
            override fun log(level: PackLogLevel, message: String, details: Map<String, String>) = Unit
        }

        override val components = object : PackComponentInvoker {
            override fun invoke(
                componentId: String,
                command: String,
                argJson: String,
                call: PackCallContext,
            ): String = error("unused")
        }

        fun call(timeoutMs: Long = 5_000): PackCallContext =
            PackCallContext.after("sample-account-ui", ref, PackCaller.Host, timeoutMs)
    }
}
