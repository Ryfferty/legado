package io.legado.pack.storage

import io.legado.pack.TestPacks
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackImportHint
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackStorageLayout
import io.legado.pack.api.RevisionId
import io.legado.pack.api.TlsPolicy
import io.legado.pack.manager.PackFixtures
import io.legado.pack.manifest.ManifestValidationContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

/**
 * 批九 F3-03 补丁（W3-N B1）：`ManifestJsonCodec` 必须把可选的
 * `network.tlsPolicy` 写入 canonical manifest JSON，否则导入提交的
 * `decode(manifestJson) == preview.manifest` 等值校验会把声明了档位的包
 * 误报为 `MANIFEST_INVALID "staged manifest changed after preview"`，
 * 且重启后 `restricted` 会静默退回默认档位。
 */
class ManifestJsonCodecTlsPolicyTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private fun importer(root: File): PackImporter = PackImporter(
        PackStorageLayout(root),
        PackResourceLimits(),
        ManifestValidationContext(),
    )

    @Test
    fun tlsPolicyRoundTripsForAllPresetsAndNetworkModes() {
        val networkTemplates = listOf(
            "none" to """{"mode":"none","tlsPolicy":"PLACEHOLDER"}""",
            "patterns" to
                """{"mode":"patterns","patterns":["example.com","*.example.org"],"tlsPolicy":"PLACEHOLDER"}""",
            "open" to """{"mode":"open","reason":"preset check","tlsPolicy":"PLACEHOLDER"}""",
        )
        for (policy in TlsPolicy.entries) {
            for ((mode, template) in networkTemplates) {
                val label = "$mode/${policy.wire}"
                val manifest = TestPacks.parseValid(
                    TestPacks.manifestJson(network = template.replace("PLACEHOLDER", policy.wire)),
                )
                assertEquals(label, policy, manifest.tlsPolicy)

                val encoded = ManifestJsonCodec.encode(manifest)
                val expectedNetwork = "\"network\":" + template.replace("PLACEHOLDER", policy.wire)
                assertTrue(
                    "$label canonical network JSON missing tlsPolicy: $encoded",
                    encoded.contains(expectedNetwork),
                )

                val decoded = ManifestJsonCodec.decode(encoded, ManifestValidationContext())
                assertEquals(label, manifest, decoded)
                assertEquals(label, manifest.hashCode(), decoded.hashCode())
                assertEquals(label, policy, decoded.tlsPolicy)
                assertEquals(label, manifest.network, decoded.network)
                assertEquals(label, encoded, ManifestJsonCodec.encode(decoded))
            }
        }
    }

    @Test
    fun manifestWithoutTlsPolicyEncodesByteIdenticallyToLegacyCanonicalJson() {
        val legacyBase =
            """{"schemaVersion":1,"id":"hello-js","name":"Hello JS","version":"1.0.0","versionCode":1,"packLib":">=1.0.0 <2.0.0","description":"","author":"","capabilities":["SOURCE_COMMANDS"],"network":{"mode":"none"},"components":[{"id":"main","type":"js","entry":"main.js"}],"commands":[{"name":"hello","component":"main","description":"","source":true}]}"""

        val noNetwork = TestPacks.parseValid(TestPacks.manifestJson())
        val encodedNone = ManifestJsonCodec.encode(noNetwork)
        assertEquals(legacyBase, encodedNone)
        assertFalse(encodedNone.contains("tlsPolicy"))
        val decodedNone = ManifestJsonCodec.decode(legacyBase, ManifestValidationContext())
        assertNull(decodedNone.tlsPolicy)
        assertEquals(noNetwork, decodedNone)

        val patterns = TestPacks.parseValid(
            TestPacks.manifestJson(network = """{"mode":"patterns","patterns":["example.com"]}"""),
        )
        val legacyPatterns = legacyBase.replace(
            """{"mode":"none"}""",
            """{"mode":"patterns","patterns":["example.com"]}""",
        )
        val encodedPatterns = ManifestJsonCodec.encode(patterns)
        assertEquals(legacyPatterns, encodedPatterns)
        assertFalse(encodedPatterns.contains("tlsPolicy"))
        assertNull(ManifestJsonCodec.decode(legacyPatterns, ManifestValidationContext()).tlsPolicy)

        val open = TestPacks.parseValid(
            TestPacks.manifestJson(network = """{"mode":"open","reason":"legacy"}"""),
        )
        val legacyOpen = legacyBase.replace(
            """{"mode":"none"}""",
            """{"mode":"open","reason":"legacy"}""",
        )
        val encodedOpen = ManifestJsonCodec.encode(open)
        assertEquals(legacyOpen, encodedOpen)
        assertFalse(encodedOpen.contains("tlsPolicy"))
        assertNull(ManifestJsonCodec.decode(legacyOpen, ManifestValidationContext()).tlsPolicy)
    }

    @Test
    fun userscriptImportManifestJsonPreservesTlsPolicyAndMatchesPreview() {
        val root = temp.newFolder("userscript-import")
        val importer = importer(root)
        val source = PackFixtures.userscript(
            id = "tls-userscript-pack",
            network = "patterns:example.com",
            extraHeaders = listOf("@networkTls restricted"),
        )
        val prepared = importer.prepare(
            input = ByteArrayInputStream(source),
            hint = PackImportHint(),
            baseRevision = null,
            baseEpoch = null,
        )
        try {
            assertEquals(TlsPolicy.RESTRICTED, prepared.preview.manifest.tlsPolicy)
            assertTrue(
                "canonical manifest JSON must carry tlsPolicy: ${prepared.manifestJson}",
                prepared.manifestJson.contains("\"tlsPolicy\":\"restricted\""),
            )
            val decoded = ManifestJsonCodec.decode(prepared.manifestJson, ManifestValidationContext())
            assertEquals(prepared.preview.manifest, decoded)
            assertEquals(prepared.preview.manifest.hashCode(), decoded.hashCode())
            assertEquals(TlsPolicy.RESTRICTED, decoded.tlsPolicy)
        } finally {
            importer.discard(prepared)
        }
    }

    @Test
    fun zipImportManifestJsonPreservesTlsPolicyAndMatchesPreview() {
        val root = temp.newFolder("zip-import")
        val importer = importer(root)
        val manifestJson = TestPacks.manifestJson(
            id = "tls-zip-pack",
            network = """{"mode":"patterns","patterns":["example.com"],"tlsPolicy":"compatible"}""",
        )
        val zip = PackFixtures.zip(
            manifestJson,
            mapOf("main.js" to "globalThis.__packExports = { hello: function (arg) { return arg; } };"),
        )
        val prepared = importer.prepare(
            input = ByteArrayInputStream(zip),
            hint = PackImportHint(),
            baseRevision = null,
            baseEpoch = null,
        )
        try {
            assertEquals(TlsPolicy.COMPATIBLE, prepared.preview.manifest.tlsPolicy)
            assertTrue(
                "canonical manifest JSON must carry tlsPolicy: ${prepared.manifestJson}",
                prepared.manifestJson.contains("\"tlsPolicy\":\"compatible\""),
            )
            val decoded = ManifestJsonCodec.decode(prepared.manifestJson, ManifestValidationContext())
            assertEquals(prepared.preview.manifest, decoded)
            assertEquals(prepared.preview.manifest.hashCode(), decoded.hashCode())
            assertEquals(TlsPolicy.COMPATIBLE, decoded.tlsPolicy)
        } finally {
            importer.discard(prepared)
        }
    }

    @Test
    fun storedPackPersistenceAndRestartDecodeKeepRestrictedTlsPolicy() {
        val root = temp.newFolder("store-persistence")
        val layout = PackStorageLayout(root)
        val context = ManifestValidationContext()
        val manifest = TestPacks.parseValid(
            TestPacks.manifestJson(
                id = "tls-store-pack",
                network = """{"mode":"patterns","patterns":["example.com"],"tlsPolicy":"restricted"}""",
            ),
        )
        assertEquals(TlsPolicy.RESTRICTED, manifest.tlsPolicy)
        val revision = RevisionId.require("c".repeat(64))
        val stored = StoredPack(
            schemaVersion = 1,
            id = manifest.id,
            manifest = manifest,
            manifestJson = ManifestJsonCodec.encode(manifest),
            revision = revision,
            contentSha256 = revision,
            epoch = 1L,
            enabled = true,
            installedAtEpochMs = 1L,
            needsRestart = false,
            broken = null,
            grant = PackGrant(permissionHash = manifest.permissions.digest()),
            lastSelfTestRunId = null,
            format = PackFormat.USERSCRIPT,
        )
        assertTrue(
            "stored manifest JSON missing restricted tlsPolicy: ${stored.manifestJson}",
            stored.manifestJson.contains(
                "\"network\":{\"mode\":\"patterns\",\"patterns\":[\"example.com\"],\"tlsPolicy\":\"restricted\"}",
            ),
        )

        val store = PackStore(layout, context)
        store.ensurePackDirectories(stored.id)
        assertTrue(layout.revisionDir(stored.id, revision).mkdirs())
        store.writeMetadata(stored)
        assertTrue(layout.currentFile(stored.id).isFile)

        // Fresh store instance models a process restart: startup recovery
        // decodes current.json through ManifestJsonCodec + the manifest parser.
        val recovered = PackStore(layout, context).scanAndRecover()
        assertTrue("unexpected recovery diagnostics: ${recovered.diagnostics}", recovered.diagnostics.isEmpty())
        val reloaded = recovered.packs.single()
        assertEquals(stored.id, reloaded.id)
        assertEquals(stored.manifestJson, reloaded.manifestJson)
        assertEquals(stored.manifest, reloaded.manifest)
        assertEquals(stored.manifest.hashCode(), reloaded.manifest.hashCode())
        assertEquals(TlsPolicy.RESTRICTED, reloaded.manifest.tlsPolicy)
        assertNotNull(reloaded.manifest.tlsPolicy)
    }
}
