package io.legado.pack.manifest

import io.legado.pack.TestPacks
import io.legado.pack.api.ComponentSpec
import io.legado.pack.api.JsonValue
import io.legado.pack.api.NativeAbi
import io.legado.pack.api.NativeLoadMode
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackArchiveSpec
import io.legado.pack.api.PackCapability
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackId
import io.legado.pack.api.PackUiKind
import io.legado.pack.api.TlsPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PackManifestParserTest {

    @Test
    fun `minimal js manifest defaults network to none`() {
        val manifest = TestPacks.parseValid(TestPacks.manifestJson())

        assertEquals(PackId.require("hello-js"), manifest.id)
        assertEquals(1, manifest.components.size)
        val component = manifest.components.single() as ComponentSpec.Js
        assertEquals(PackArchiveSpec.SINGLE_FILE_JS_ENTRY, component.entry.value)
        assertTrue(manifest.network is NetworkPolicy.None)
        assertFalse(manifest.network.permits("example.com"))
        assertFalse(manifest.permissions.requiresOpenNetworkApproval)
        assertEquals(setOf("hello"), manifest.permissions.sourceCommands)
    }

    @Test
    fun `duplicate json fields are rejected before model construction`() {
        val diagnostics = TestPacks.parseInvalid(
            """{"schemaVersion":1,"id":"hello-js","id":"other"}""",
        )

        assertTrue(diagnostics.any { it.code == PackErrorCode.MANIFEST_INVALID })
        assertTrue(diagnostics.any { it.path == "$.id" && it.message.contains("duplicate") })
    }

    @Test
    fun `invalid id and traversal entry are rejected`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                id = "../evil",
                components = """[{"id":"main","type":"js","entry":"../main.js"}]""",
            ),
        )

        assertTrue(diagnostics.any { it.path == "$.id" })
        assertTrue(diagnostics.any { it.path == "$.components[0].entry" })
    }

    @Test
    fun `incompatible packLib gate is a red card`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(packLib = ">=2.0.0 <3.0.0"),
        )

        val mismatch = diagnostics.single { it.code == PackErrorCode.PACKLIB_INCOMPATIBLE }
        assertTrue(mismatch.isRedCard)
        assertEquals("$.packLib", mismatch.path)
    }

    @Test
    fun `newer manifest schema is rejected`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson().replace("\"schemaVersion\":1", "\"schemaVersion\":2"),
        )

        assertTrue(diagnostics.any { it.code == PackErrorCode.MANIFEST_SCHEMA_UNSUPPORTED })
    }

    @Test
    fun `duplicate tool names are rejected`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","MCP_TOOLS"]""",
                mcpTools = """[
                    {"name":"demo_add","command":"hello"},
                    {"name":"demo_add","command":"hello"}
                ]""",
            ),
        )

        assertTrue(
            diagnostics.any {
                it.path == "$.mcpTools[1].name" && it.message.contains("duplicate tool")
            },
        )
    }

    @Test
    fun `reserved tool name is a conflict`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","MCP_TOOLS"]""",
                mcpTools = """[{"name":"demo_add","command":"hello"}]""",
            ),
            ManifestValidationContext(reservedToolNames = setOf("demo_add")),
        )

        assertTrue(diagnostics.any { it.code == PackErrorCode.TOOL_CONFLICT })
    }

    @Test
    fun `tool schema required properties must exist`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","MCP_TOOLS"]""",
                mcpTools = """[{
                    "name":"demo_add",
                    "command":"hello",
                    "inputSchema":{
                        "type":"object",
                        "properties":{"a":{"type":"number"}},
                        "required":["b"]
                    }
                }]""",
            ),
        )

        assertTrue(diagnostics.any { it.path == "$.mcpTools[0].inputSchema.required[0]" })
    }

    @Test
    fun `tool command must reference an existing command`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","MCP_TOOLS"]""",
                mcpTools = """[{"name":"demo_add","command":"missing"}]""",
            ),
        )

        assertTrue(diagnostics.any { it.path == "$.mcpTools[0].command" })
    }

    @Test
    fun `pattern allowlist matches subdomains but not the bare domain`() {
        val manifest = TestPacks.parseValid(
            TestPacks.manifestJson(
                network = """{"mode":"patterns","patterns":["*.example.com","api.test"]}""",
            ),
        )

        val policy = manifest.network as NetworkPolicy.Allowlist
        assertTrue(policy.permits("api.example.com"))
        assertTrue(policy.permits("a.b.example.com"))
        assertFalse(policy.permits("example.com"))
        assertFalse(policy.permits("notexample.com"))
        assertTrue(policy.permits("api.test"))
    }

    @Test
    fun `open network is parsed and flagged for explicit consent`() {
        val result = PackManifestParser().parseJson(
            TestPacks.manifestJson(
                network = """{"mode":"open","reason":"dynamic host discovery"}""",
            ),
        )

        assertTrue(result is ManifestParseResult.Valid)
        val valid = result as ManifestParseResult.Valid
        assertTrue(valid.manifest.network is NetworkPolicy.Open)
        assertTrue(valid.manifest.network.permits("anything.example"))
        assertTrue(valid.manifest.permissions.requiresOpenNetworkApproval)
        assertTrue(valid.warnings.any { it.code == PackErrorCode.NETWORK_OPEN_REQUIRES_CONSENT })
    }

    @Test
    fun `unknown field is rejected`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(extra = "\"unexpected\":1"),
        )

        assertTrue(diagnostics.any { it.path == "$.unexpected" })
    }

    @Test
    fun `duplicate capability is rejected`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(capabilities = """["KV","KV"]"""),
        )

        assertTrue(diagnostics.any { it.path == "$.capabilities[1]" })
    }

    @Test
    fun `js dex and native declarations parse without claiming runtime availability`() {
        val manifest = TestPacks.parseValid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS"]""",
                components = """[
                    {"id":"js","type":"js","entry":"main.js"},
                    {"id":"dex","type":"dex","path":"classes.dex","class":"example.pack.Entry"},
                    {"id":"native","type":"native","path":"libs/arm64-v8a/libhello.so","abi":"arm64-v8a","mode":"memfd","abiVersion":1}
                ]""",
                commands = """[{"name":"hello","component":"js","source":true}]""",
            ),
        )

        assertEquals(3, manifest.components.size)
        val native = manifest.components.single { it is ComponentSpec.Native } as ComponentSpec.Native
        assertEquals(NativeAbi.ARM64_V8A, native.abi)
        assertEquals(NativeLoadMode.MEMFD, native.requestedMode)
    }

    @Test
    fun `source exported command requires its capability`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(capabilities = """[]"""),
        )

        assertTrue(diagnostics.any { it.path == "$.commands[0].source" })
    }

    @Test
    fun `mcp tools require the mcp capability`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS"]""",
                mcpTools = """[{"name":"demo_add","command":"hello"}]""",
            ),
        )

        assertTrue(diagnostics.any { it.path == "$.capabilities" })
    }

    @Test
    fun `write route must use post`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","API_ROUTES"]""",
                apiRoutes = """[{"name":"status","method":"GET","command":"hello","write":true}]""",
            ),
        )

        assertTrue(diagnostics.any { it.path == "$.apiRoutes[0].write" })
    }

    @Test
    fun `duplicate component ids and commands are rejected`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                components = """[
                    {"id":"main","type":"js","entry":"a.js"},
                    {"id":"main","type":"js","entry":"b.js"}
                ]""",
                commands = """[
                    {"name":"hello","component":"main"},
                    {"name":"hello","component":"main"}
                ]""",
            ),
        )

        assertTrue(diagnostics.any { it.path == "$.components[1].id" })
        assertTrue(diagnostics.any { it.path == "$.commands[1].name" })
    }

    @Test
    fun `tool schema without type is normalized before publication`() {
        val manifest = TestPacks.parseValid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","MCP_TOOLS"]""",
                mcpTools = """[{
                    "name":"demo_add",
                    "command":"hello",
                    "inputSchema":{"properties":{"a":{"type":"string"}}}
                }]""",
            ),
        )

        val schema = manifest.mcpTools.single().inputSchema
        assertEquals("object", (schema["type"] as JsonValue.Str).value)
    }

    @Test
    fun `tool schema rejects uppercase and invalid nested types`() {
        val uppercase = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","MCP_TOOLS"]""",
                mcpTools = """[{
                    "name":"demo_add",
                    "command":"hello",
                    "inputSchema":{"type":"OBJECT"}
                }]""",
            ),
        )
        assertTrue(uppercase.any { it.path == "$.mcpTools[0].inputSchema.type" })

        val nested = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","MCP_TOOLS"]""",
                mcpTools = """[{
                    "name":"demo_add",
                    "command":"hello",
                    "inputSchema":{
                        "type":"object",
                        "properties":{"a":{"type":17}}
                    }
                }]""",
            ),
        )
        assertTrue(nested.any { it.path == "$.mcpTools[0].inputSchema.properties.a.type" })
    }

    @Test
    fun `tool schema rejects unsupported keywords`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","MCP_TOOLS"]""",
                mcpTools = """[{
                    "name":"demo_add",
                    "command":"hello",
                    "inputSchema":{"type":"object","${'$'}ref":"#/definitions/x"}
                }]""",
            ),
        )

        assertTrue(diagnostics.any { it.path == "$.mcpTools[0].inputSchema.\$ref" })
    }

    @Test
    fun `invalid tool constraints are rejected through json parser`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","MCP_TOOLS"]""",
                mcpTools = """[{
                    "name":"demo_add",
                    "command":"hello",
                    "inputSchema":{
                        "type":"object",
                        "properties":{
                            "a":{"type":"string","minLength":-1.5},
                            "b":{"type":"array","maxItems":-1},
                            "c":{"type":"number","multipleOf":0},
                            "d":{"type":"string","pattern":"["}
                        }
                    }
                }]""",
            ),
        )

        assertTrue(diagnostics.any { it.path == "$.mcpTools[0].inputSchema.properties.a.minLength" })
        assertTrue(diagnostics.any { it.path == "$.mcpTools[0].inputSchema.properties.b.maxItems" })
        assertTrue(diagnostics.any { it.path == "$.mcpTools[0].inputSchema.properties.c.multipleOf" })
        assertTrue(diagnostics.any { it.path == "$.mcpTools[0].inputSchema.properties.d.pattern" })
    }

    @Test
    fun `malformed and non object json are rejected`() {
        assertTrue(
            TestPacks.parseInvalid("{").any { it.code == PackErrorCode.MANIFEST_INVALID },
        )
        assertTrue(
            TestPacks.parseInvalid("[]").any { it.code == PackErrorCode.MANIFEST_INVALID },
        )
    }

    @Test
    fun `tts engines parse with their capability`() {
        val manifest = TestPacks.parseValid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","TTS"]""",
                ttsEngines = """[{
                    "name":"local",
                    "command":"hello",
                    "description":"Local synthesis"
                }]""",
            ),
        )

        val engine = manifest.ttsEngines.single()
        assertEquals("local", engine.name)
        assertEquals("hello", engine.command)
        assertEquals("Local synthesis", engine.description)
        assertTrue(PackCapability.TTS in manifest.capabilities)
    }

    @Test
    fun `tts engines require the tts capability`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                ttsEngines = """[{"name":"local","command":"hello"}]""",
            ),
        )

        assertTrue(
            diagnostics.any {
                it.path == "$.capabilities" && it.message.contains("TTS")
            },
        )
    }

    @Test
    fun `tts engine command must exist`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","TTS"]""",
                ttsEngines = """[{"name":"local","command":"ghost"}]""",
            ),
        )

        assertTrue(
            diagnostics.any {
                it.path == "$.ttsEngines[0].command" && it.message.contains("missing command")
            },
        )
    }

    @Test
    fun `duplicate tts engine names and unknown fields are rejected`() {
        val duplicate = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","TTS"]""",
                ttsEngines = """[
                    {"name":"local","command":"hello"},
                    {"name":"local","command":"hello"}
                ]""",
            ),
        )
        assertTrue(
            duplicate.any {
                it.path == "$.ttsEngines[1].name" && it.message.contains("duplicate TTS engine")
            },
        )

        val unknown = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","TTS"]""",
                ttsEngines = """[{"name":"local","command":"hello","voice":"x"}]""",
            ),
        )
        assertTrue(unknown.any { it.path == "$.ttsEngines[0].voice" })
    }

    @Test
    fun `invalid tts engine name is rejected`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","TTS"]""",
                ttsEngines = """[{"name":"Local Engine","command":"hello"}]""",
            ),
        )

        assertTrue(diagnostics.any { it.path == "$.ttsEngines[0].name" })
    }

    @Test
    fun `hooks parse with their capability and enter the permission set`() {
        val manifest = TestPacks.parseValid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","CONTENT_HOOK"]""",
                extra = """"hooks":[{
                    "name":"purify",
                    "command":"hello",
                    "description":"Chapter body cleanup"
                }]""",
            ),
        )

        val hook = manifest.hooks.single()
        assertEquals("purify", hook.name)
        assertEquals("hello", hook.command)
        assertEquals("Chapter body cleanup", hook.description)
        assertTrue(PackCapability.CONTENT_HOOK in manifest.capabilities)
        assertEquals(setOf("purify:hello"), manifest.permissions.contentHooks)
    }

    @Test
    fun `hooks require the content hook capability`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                extra = """"hooks":[{"name":"purify","command":"hello"}]""",
            ),
        )

        assertTrue(
            diagnostics.any {
                it.path == "$.capabilities" && it.message.contains("CONTENT_HOOK")
            },
        )
    }

    @Test
    fun `hook command must exist`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","CONTENT_HOOK"]""",
                extra = """"hooks":[{"name":"purify","command":"ghost"}]""",
            ),
        )

        assertTrue(
            diagnostics.any {
                it.path == "$.hooks[0].command" && it.message.contains("missing command")
            },
        )
    }

    @Test
    fun `duplicate hook names and unknown fields are rejected`() {
        val duplicate = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","CONTENT_HOOK"]""",
                extra = """"hooks":[
                    {"name":"purify","command":"hello"},
                    {"name":"purify","command":"hello"}
                ]""",
            ),
        )
        assertTrue(
            duplicate.any {
                it.path == "$.hooks[1].name" && it.message.contains("duplicate content hook")
            },
        )

        val unknown = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","CONTENT_HOOK"]""",
                extra = """"hooks":[{"name":"purify","command":"hello","point":"chapter"}]""",
            ),
        )
        assertTrue(unknown.any { it.path == "$.hooks[0].point" })

        val notArray = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","CONTENT_HOOK"]""",
                extra = """"hooks":{"name":"purify"}""",
            ),
        )
        assertTrue(notArray.any { it.path == "$.hooks" })
    }

    @Test
    fun `hook count is capped at the declared limit`() {
        val entries = (1..9).joinToString(",") { index ->
            """{"name":"purify-$index","command":"hello"}"""
        }
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","CONTENT_HOOK"]""",
                extra = """"hooks":[$entries]""",
            ),
        )

        assertTrue(
            diagnostics.any {
                it.path == "$.hooks" && it.message.contains("at most")
            },
        )
    }

    @Test
    fun `invalid hook name is rejected`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS","CONTENT_HOOK"]""",
                extra = """"hooks":[{"name":"Purify","command":"hello"}]""",
            ),
        )

        assertTrue(diagnostics.any { it.path == "$.hooks[0].name" })
    }

    @Test
    fun `ui section parses buttons icons bars and pages`() {
        val manifest = TestPacks.parseValid(
            TestPacks.manifestJson(
                capabilities = TestPacks.UI_CAPABILITIES,
                ui = TestPacks.uiJson(
                    buttons = """[{"id":"btn-open","title":"打开","command":"hello"}]""",
                    icons = """[{"id":"icon-main","path":"icons/main.png"}]""",
                    bars = """[{"id":"bar-find","title":"发现","command":"hello"}]""",
                    pages = """[
                        {"id":"page-form","title":"表单","command":"hello"},
                        {"id":"page-web","title":"网页","path":"page/help.html"}
                    ]""",
                ),
            ),
        )

        assertEquals(PackUiKind.BUTTON, manifest.ui.buttons.single().kind)
        assertEquals("btn-open", manifest.ui.buttons.single().id)
        assertEquals("打开", manifest.ui.buttons.single().title)
        assertEquals("hello", manifest.ui.buttons.single().command)
        assertEquals("icons/main.png", manifest.ui.icons.single().path.value)
        assertEquals("bar-find", manifest.ui.bars.single().id)
        assertEquals("page-form", manifest.ui.pages[0].id)
        assertEquals("hello", manifest.ui.pages[0].command)
        assertEquals(
            "page/help.html",
            manifest.ui.pages[1].path!!.value,
        )
        assertEquals(5, manifest.ui.all().size)
        // UI mounts are metadata, not a permission: the digest of a pack that
        // declares mounts equals the digest of the same pack without them.
        val withoutUi = TestPacks.parseValid(
            TestPacks.manifestJson(capabilities = TestPacks.UI_CAPABILITIES),
        )
        assertEquals(withoutUi.permissions.digest(), manifest.permissions.digest())
    }

    @Test
    fun `unknown ui field and unknown ui entry field are rejected`() {
        val unknownSection = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = TestPacks.UI_CAPABILITIES,
                ui = """{"menus":[]}""",
            ),
        )
        assertTrue(unknownSection.any { it.path == "$.ui.menus" })

        val unknownEntry = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = TestPacks.UI_CAPABILITIES,
                ui = TestPacks.uiJson(
                    buttons = """[{"id":"btn","title":"打开","command":"hello","icon":"x"}]""",
                ),
            ),
        )
        assertTrue(unknownEntry.any { it.path == "$.ui.buttons[0].icon" })
    }

    @Test
    fun `duplicate ui ids are rejected across kinds`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = TestPacks.UI_CAPABILITIES,
                ui = TestPacks.uiJson(
                    buttons = """[{"id":"dup","title":"按钮","command":"hello"}]""",
                    bars = """[{"id":"dup","title":"发现","command":"hello"}]""",
                ),
            ),
        )

        assertTrue(diagnostics.any { it.path == "$.ui.bars[0].id" && it.message.contains("duplicate UI id") })
    }

    @Test
    fun `ui per-kind entry count is capped at sixteen`() {
        val buttons = (1..17).joinToString(",") {
            """{"id":"btn-$it","title":"按钮$it","command":"hello"}"""
        }
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = TestPacks.UI_CAPABILITIES,
                ui = TestPacks.uiJson(buttons = "[$buttons]"),
            ),
        )

        assertTrue(diagnostics.any { it.path == "$.ui.buttons" && it.message.contains("at most 16") })
    }

    @Test
    fun `ui title is capped at 256 characters`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = TestPacks.UI_CAPABILITIES,
                ui = TestPacks.uiJson(
                    buttons = """[{"id":"btn","title":"${"长".repeat(257)}","command":"hello"}]""",
                ),
            ),
        )

        assertTrue(diagnostics.any { it.path == "$.ui.buttons[0].title" })
    }

    @Test
    fun `ui command must reference a declared command`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = TestPacks.UI_CAPABILITIES,
                ui = TestPacks.uiJson(
                    buttons = """[{"id":"btn","title":"按钮","command":"missing"}]""",
                ),
            ),
        )

        assertTrue(diagnostics.any { it.path == "$.ui.buttons[0].command" })
    }

    @Test
    fun `ui mounts require the UI capability`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = """["SOURCE_COMMANDS"]""",
                ui = TestPacks.uiJson(
                    icons = """[{"id":"icon-main","path":"icons/main.png"}]""",
                ),
            ),
        )

        assertTrue(diagnostics.any { it.path == "$.capabilities" && it.message.contains("UI") })
    }

    @Test
    fun `ui icon must be png webp or jpg`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = TestPacks.UI_CAPABILITIES,
                ui = TestPacks.uiJson(
                    icons = """[{"id":"icon-main","path":"icons/main.svg"}]""",
                ),
            ),
        )

        assertTrue(diagnostics.any { it.path == "$.ui.icons[0].path" && it.message.contains("png") })
    }

    @Test
    fun `ui page must declare exactly one of command or path`() {
        val both = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = TestPacks.UI_CAPABILITIES,
                ui = TestPacks.uiJson(
                    pages = """[{"id":"page","title":"页面","command":"hello","path":"page/help.html"}]""",
                ),
            ),
        )
        assertTrue(both.any { it.path == "$.ui.pages[0]" && it.message.contains("not both") })

        val neither = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                capabilities = TestPacks.UI_CAPABILITIES,
                ui = TestPacks.uiJson(
                    pages = """[{"id":"page","title":"页面"}]""",
                ),
            ),
        )
        assertTrue(neither.any { it.path == "$.ui.pages[0]" && it.message.contains("command or a path") })
    }

    @Test
    fun `ui must be an object`() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(extra = """"ui":[]"""),
        )

        assertTrue(diagnostics.any { it.path == "$.ui" && it.message.contains("ui must be an object") })
    }

    @Test
    fun tlsPolicyPresetsAreParsedCaseSensitivelyFromJson() {
        val cases = listOf(
            "modern" to TlsPolicy.MODERN,
            "compatible" to TlsPolicy.COMPATIBLE,
            "restricted" to TlsPolicy.RESTRICTED,
        )
        for ((wire, expected) in cases) {
            val manifest = TestPacks.parseValid(
                TestPacks.manifestJson(
                    network = """{"mode":"patterns","patterns":["example.com"],"tlsPolicy":"$wire"}""",
                ),
            )
            assertEquals(wire, expected, manifest.tlsPolicy)
            val policy = manifest.network as NetworkPolicy.Allowlist
            assertTrue(policy.permits("example.com"))
            assertFalse(policy.permits("other.example"))
        }
    }

    @Test
    fun tlsPolicyIsOptionalAndKeepsLegacyManifestsUnchanged() {
        val noNetwork = TestPacks.parseValid(TestPacks.manifestJson())
        assertNull(noNetwork.tlsPolicy)
        assertTrue(noNetwork.network is NetworkPolicy.None)

        val networkWithoutTls = TestPacks.parseValid(
            TestPacks.manifestJson(network = """{"mode":"patterns","patterns":["example.com"]}"""),
        )
        assertNull(networkWithoutTls.tlsPolicy)

        val withTls = TestPacks.parseValid(
            TestPacks.manifestJson(
                network = """{"mode":"patterns","patterns":["example.com"],"tlsPolicy":"modern"}""",
            ),
        )
        assertEquals(TlsPolicy.MODERN, withTls.tlsPolicy)
        assertNotEquals(noNetwork, withTls)
        assertEquals(withTls, withTls.copy())
        assertEquals(TlsPolicy.MODERN, withTls.copy().tlsPolicy)
    }

    @Test
    fun invalidUppercaseAndNonStringTlsPolicyValuesAreRejected() {
        val badLiterals = listOf(
            "\"Modern\"",
            "\"MODERN\"",
            "\"Compatible\"",
            "\"strict\"",
            "\"\"",
            "1",
            "true",
            "null",
        )
        for (raw in badLiterals) {
            val diagnostics = TestPacks.parseInvalid(
                TestPacks.manifestJson(
                    network = """{"mode":"patterns","patterns":["example.com"],"tlsPolicy":$raw}""",
                ),
            )
            val diagnostic = diagnostics.single { it.path == "$.network.tlsPolicy" }
            assertEquals("tlsPolicy literal $raw", PackErrorCode.MANIFEST_INVALID, diagnostic.code)
            assertTrue("tlsPolicy literal $raw must be a red card", diagnostic.isRedCard)
        }
        val noneDiagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(network = """{"mode":"none","tlsPolicy":"RESTRICTED"}"""),
        )
        assertTrue(
            noneDiagnostics.any {
                it.code == PackErrorCode.MANIFEST_INVALID && it.path == "$.network.tlsPolicy"
            },
        )
    }

    @Test
    fun duplicateTlsPolicyJsonFieldIsRejected() {
        val diagnostics = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                network = """{"mode":"patterns","patterns":["example.com"],""" +
                    """"tlsPolicy":"modern","tlsPolicy":"restricted"}""",
            ),
        )
        val diagnostic = diagnostics.single { it.path == "$.network.tlsPolicy" }
        assertEquals(PackErrorCode.MANIFEST_INVALID, diagnostic.code)
        assertTrue(diagnostic.message.contains("duplicate"))
    }

    @Test
    fun tlsPolicyIsAllowedWithEveryNetworkModeIncludingNone() {
        val none = TestPacks.parseValid(
            TestPacks.manifestJson(network = """{"mode":"none","tlsPolicy":"restricted"}"""),
        )
        assertTrue(none.network is NetworkPolicy.None)
        assertFalse(none.network.permits("example.com"))
        assertEquals(TlsPolicy.RESTRICTED, none.tlsPolicy)
        assertFalse(none.permissions.requiresOpenNetworkApproval)

        val patterns = TestPacks.parseValid(
            TestPacks.manifestJson(
                network = """{"mode":"patterns","patterns":["example.com"],"tlsPolicy":"compatible"}""",
            ),
        )
        assertTrue(patterns.network is NetworkPolicy.Allowlist)
        assertEquals(TlsPolicy.COMPATIBLE, patterns.tlsPolicy)

        val open = TestPacks.parseValid(
            TestPacks.manifestJson(network = """{"mode":"open","reason":"test","tlsPolicy":"modern"}"""),
        )
        assertTrue(open.network is NetworkPolicy.Open)
        assertEquals(TlsPolicy.MODERN, open.tlsPolicy)
        assertTrue(open.permissions.requiresOpenNetworkApproval)
    }
}