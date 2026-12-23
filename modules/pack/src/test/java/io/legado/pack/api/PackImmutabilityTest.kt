package io.legado.pack.api

import io.legado.pack.TestPacks
import io.legado.pack.registry.PackRegistration
import io.legado.pack.registry.PackRegistrationSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PackImmutabilityTest {

    @Test
    fun `json objects and arrays copy input collections`() {
        val entries = mutableMapOf<String, JsonValue>("a" to JsonValue.Str("x"))
        val obj = JsonValue.Obj(entries)
        entries["b"] = JsonValue.Str("y")

        assertFalse(obj.entries.containsKey("b"))
        assertThrows(UnsupportedOperationException::class.java) {
            (obj.entries as MutableMap<String, JsonValue>)["c"] = JsonValue.Str("z")
            Unit
        }

        val items = mutableListOf<JsonValue>(JsonValue.Str("x"))
        val arr = JsonValue.Arr(items)
        items += JsonValue.Str("y")

        assertEquals(1, arr.items.size)
        assertThrows(UnsupportedOperationException::class.java) {
            (arr.items as MutableList<JsonValue>).add(JsonValue.Str("z"))
            Unit
        }
    }

    @Test
    fun `manifest copies every collection`() {
        val source = TestPacks.parseValid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","TTS"]""",
                ttsEngines = """[{"name":"local","command":"hello"}]""",
            ),
        )
        val components = source.components.toMutableList()
        val commands = source.commands.toMutableList()
        val capabilities = source.capabilities.toMutableSet()
        val tools = source.mcpTools.toMutableList()
        val routes = source.apiRoutes.toMutableList()
        val selfTests = source.selfTests.toMutableList()
        val ttsEngines = source.ttsEngines.toMutableList()

        val copy = PackManifest(
            schemaVersion = source.schemaVersion,
            id = source.id,
            name = source.name,
            version = source.version,
            versionCode = source.versionCode,
            packLib = source.packLib,
            components = components,
            commands = commands,
            description = source.description,
            author = source.author,
            capabilities = capabilities,
            network = source.network,
            mcpTools = tools,
            apiRoutes = routes,
            selfTests = selfTests,
            ttsEngines = ttsEngines,
        )

        components.clear()
        commands.clear()
        capabilities.clear()
        tools.clear()
        routes.clear()
        selfTests.clear()
        ttsEngines.clear()

        assertEquals(1, copy.components.size)
        assertEquals(1, copy.commands.size)
        assertEquals(1, copy.ttsEngines.size)
        assertTrue(copy.capabilities.isNotEmpty())
        assertThrows(UnsupportedOperationException::class.java) {
            (copy.components as MutableList<ComponentSpec>).clear()
            Unit
        }
        assertThrows(UnsupportedOperationException::class.java) {
            (copy.capabilities as MutableSet<PackCapability>).clear()
            Unit
        }
        assertThrows(UnsupportedOperationException::class.java) {
            (copy.ttsEngines as MutableList<TtsEngineSpec>).clear()
            Unit
        }
    }

    @Test
    fun `pack ui copies its input collections`() {
        val buttons = mutableListOf(PackUiSpec.Button("btn-open", "打开", "hello"))
        val icons = mutableListOf(PackUiSpec.Icon("icon-main", RelativePath.require("icons/main.png")))
        val bars = mutableListOf(PackUiSpec.Bar("bar-find", "发现", "hello"))
        val pages = mutableListOf(PackUiSpec.Page("page-form", "表单", command = "hello"))

        val ui = PackUi(buttons = buttons, icons = icons, bars = bars, pages = pages)

        buttons.clear()
        icons.clear()
        bars.clear()
        pages.clear()

        assertEquals(1, ui.buttons.size)
        assertEquals(1, ui.icons.size)
        assertEquals(1, ui.bars.size)
        assertEquals(1, ui.pages.size)
        assertThrows(UnsupportedOperationException::class.java) {
            (ui.buttons as MutableList<PackUiSpec.Button>).clear()
            Unit
        }
        assertThrows(UnsupportedOperationException::class.java) {
            (ui.pages as MutableList<PackUiSpec.Page>).clear()
            Unit
        }
    }

    @Test
    fun `manifest copy and equality carry the ui section`() {
        val withUi = TestPacks.parseValid(
            TestPacks.manifestJson(
                capabilities = TestPacks.UI_CAPABILITIES,
                ui = TestPacks.uiJson(
                    buttons = """[{"id":"btn-open","title":"打开","command":"hello"}]""",
                ),
            ),
        )
        val withoutUi = TestPacks.parseValid(
            TestPacks.manifestJson(capabilities = TestPacks.UI_CAPABILITIES),
        )

        assertEquals(withUi, withUi.copy())
        assertEquals(withUi.ui, withUi.copy().ui)
        // The manager re-verifies staged manifests through manifest equality;
        // a ui-only difference must not compare equal.
        assertNotEquals(withoutUi, withUi)
        assertNotEquals(withUi, withoutUi)
        assertEquals(withoutUi, withoutUi.copy())
    }

    @Test
    fun `permission grant snapshot and preview copy their inputs`() {
        val source = TestPacks.parseValid(TestPacks.manifestJson())
        val capabilities = mutableSetOf(PackCapability.KV)
        val sourceCommands = mutableSetOf("hello")
        val tools = mutableSetOf("demo_add")
        val routes = mutableSetOf("status")
        val permissions = PackPermissionSet(
            packId = source.id,
            capabilities = capabilities,
            network = NetworkPolicy.None,
            sourceCommands = sourceCommands,
            mcpTools = tools,
            apiRoutes = routes,
        )
        capabilities.clear()
        sourceCommands.clear()
        tools.clear()
        routes.clear()

        assertTrue(PackCapability.KV in permissions.capabilities)
        assertTrue("hello" in permissions.sourceCommands)
        assertTrue("demo_add" in permissions.mcpTools)
        assertTrue("status" in permissions.apiRoutes)
        assertThrows(UnsupportedOperationException::class.java) {
            (permissions.capabilities as MutableSet<PackCapability>).clear()
            Unit
        }

        val toolPermissions = mutableMapOf("demo_add" to true)
        val routePermissions = mutableMapOf("status" to true)
        val grant = PackGrant(
            permissionHash = "a".repeat(64),
            toolPermissions = toolPermissions,
            routePermissions = routePermissions,
        )
        toolPermissions["demo_add"] = false
        routePermissions["status"] = false
        assertTrue(grant.permitsTool("demo_add"))
        assertTrue(grant.permitsRoute("status"))
        assertThrows(UnsupportedOperationException::class.java) {
            (grant.toolPermissions as MutableMap<String, Boolean>)["demo_add"] = false
            Unit
        }
        assertThrows(UnsupportedOperationException::class.java) {
            (grant.routePermissions as MutableMap<String, Boolean>)["status"] = false
            Unit
        }

        val registration = PackRegistration(TestPacks.ref("hello-js"), source)
        val registrations = mutableMapOf(registration.ref.id to registration)
        val snapshot = PackRegistrationSnapshot(1L, registrations)
        registrations.clear()
        assertEquals(1, snapshot.registrations.size)
        assertThrows(UnsupportedOperationException::class.java) {
            (snapshot.registrations as MutableMap<PackId, PackRegistration>).clear()
            Unit
        }

        val warnings = mutableListOf(PackDiagnostic(PackErrorCode.INTERNAL, "warning"))
        val preview = ImportPreview(
            token = "preview-token",
            manifest = source,
            contentSha256 = RevisionId.require("a".repeat(64)),
            warnings = warnings,
        )
        warnings.clear()
        assertEquals(1, preview.warnings.size)
        assertThrows(UnsupportedOperationException::class.java) {
            (preview.warnings as MutableList<PackDiagnostic>).clear()
            Unit
        }

        val patterns = mutableListOf(DomainPattern.require("*.example.com"))
        val policy = NetworkPolicy.Allowlist(patterns)
        patterns.clear()
        assertEquals(1, policy.patterns.size)
        assertThrows(UnsupportedOperationException::class.java) {
            (policy.patterns as MutableList<DomainPattern>).clear()
            Unit
        }
    }

    @Test
    fun manifestCopyAndEqualityCarryTheTlsPolicy() {
        val plain = TestPacks.parseValid(TestPacks.manifestJson())
        val withModern = TestPacks.parseValid(
            TestPacks.manifestJson(
                network = """{"mode":"patterns","patterns":["example.com"],"tlsPolicy":"modern"}""",
            ),
        )
        val withRestricted = TestPacks.parseValid(
            TestPacks.manifestJson(
                network = """{"mode":"patterns","patterns":["example.com"],"tlsPolicy":"restricted"}""",
            ),
        )

        assertNull(plain.tlsPolicy)
        assertEquals(TlsPolicy.MODERN, withModern.tlsPolicy)
        assertEquals(TlsPolicy.RESTRICTED, withRestricted.tlsPolicy)

        // The legacy 20-argument copy keeps the declaration.
        assertEquals(withModern, withModern.copy())
        assertEquals(TlsPolicy.MODERN, withModern.copy().tlsPolicy)
        assertEquals(TlsPolicy.MODERN, withModern.copy(version = "2.0.0").tlsPolicy)

        // copyWithTlsPolicy is the defaulted additive path; unset fields stay.
        assertEquals(withRestricted, withModern.copyWithTlsPolicy(tlsPolicy = TlsPolicy.RESTRICTED))
        assertEquals(withModern, withModern.copyWithTlsPolicy())
        assertEquals(TlsPolicy.RESTRICTED, withRestricted.copyWithTlsPolicy().tlsPolicy)
        assertNull(
            plain.copyWithTlsPolicy(tlsPolicy = TlsPolicy.MODERN)
                .copyWithTlsPolicy(tlsPolicy = null)
                .tlsPolicy,
        )

        // A tlsPolicy-only difference must not compare equal.
        assertNotEquals(withModern, withRestricted)
        assertNotEquals(withModern, plain)
        assertNotEquals(withModern.hashCode(), withRestricted.hashCode())
    }
}