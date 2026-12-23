package io.legado.pack.registry

import io.legado.pack.TestPacks
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackUiKind
import io.legado.pack.api.PackUiSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F6-01 capability audit for the `ui` declaration: the three parse states
 * (declared / undeclared / broken reference) and the registration-snapshot
 * revocation contract for enable/disable/uninstall/upgrade.
 */
class PackCapabilityAuditUiDeclarationTest {

    private val formPage = """[{"id":"page-form","title":"账号管理","command":"hello"}]"""
    private val twoPages =
        """[{"id":"page-form","title":"账号管理","command":"hello"},""" +
            """{"id":"page-web","title":"说明","path":"page/help.html"}]"""

    private fun manifestWithPages(id: String, pages: String?): PackManifest =
        TestPacks.parseValid(
            TestPacks.manifestJson(
                id = id,
                capabilities = TestPacks.UI_CAPABILITIES,
                ui = pages?.let { TestPacks.uiJson(pages = it) },
            ),
        )

    private fun registration(
        id: String,
        revisionChar: Char,
        epoch: Long,
        pages: String?,
    ): PackRegistration = PackRegistration(
        TestPacks.ref(id, revisionChar, epoch),
        manifestWithPages(id, pages),
    )

    @Test
    fun declaredUiPublishesPageMountsForOnlyDeclaringPacks() {
        val registry = PackRegistry()
        val uiRegistry = PackUiRegistry()
        try {
            uiRegistry.attachTo(registry)
            val packA = registration("ui-pack-a", 'a', 1L, twoPages)
            val packB = registration("ui-pack-b", 'b', 1L, null)
            val applied = registry.replaceAll(listOf(packA, packB)) as RegistrationResult.Applied
            assertEquals(applied.snapshot.version, uiRegistry.snapshot().version)

            val pages = uiRegistry.snapshot().byKind(PackUiKind.PAGE)
            assertEquals(2, pages.size)
            assertEquals(setOf("ui-pack-a"), pages.map { it.packId.value }.toSet())
            assertTrue(uiRegistry.snapshot().byPack(packB.ref.id).isEmpty())
            val form = pages.first { it.id == "page-form" }
            assertEquals(packA.ref, form.ref)
            assertEquals("hello", (form.spec as PackUiSpec.Page).command)
            val web = pages.first { it.id == "page-web" }
            assertEquals(packA.ref, web.ref)
            assertEquals("page/help.html", (web.spec as PackUiSpec.Page).path!!.value)
            assertNull(uiRegistry.snapshot().find(packB.ref.id, "page-form"))
        } finally {
            uiRegistry.close()
            registry.close()
        }
    }

    @Test
    fun undeclaredUiPublishesNoMountsAndInvalidReferencesAreRejected() {
        // Undeclared: manifest has no ui section and contributes no mounts.
        val undeclared = TestPacks.parseValid(TestPacks.manifestJson(id = "ui-none"))
        assertTrue(undeclared.ui.isEmpty)
        val registry = PackRegistry()
        val uiRegistry = PackUiRegistry()
        try {
            uiRegistry.attachTo(registry)
            registry.replaceAll(
                listOf(PackRegistration(TestPacks.ref("ui-none", 'a', 1L), undeclared)),
            )
            assertTrue(uiRegistry.snapshot().entries.isEmpty())
        } finally {
            uiRegistry.close()
            registry.close()
        }

        // Broken reference: a page command that is not declared is a parser red card.
        val missingCommand = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                id = "ui-missing-command",
                capabilities = TestPacks.UI_CAPABILITIES,
                ui = TestPacks.uiJson(
                    pages = """[{"id":"page-form","title":"账号管理","command":"missing"}]""",
                ),
            ),
        )
        assertTrue(
            "missing UI command diagnostics: ${TestPacks.describe(missingCommand)}",
            missingCommand.any { it.path == "$.ui.pages[0].command" && it.message.contains("missing") },
        )
        // Widgets without the UI capability are also rejected.
        val missingCapability = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                id = "ui-missing-capability",
                capabilities = TestPacks.DEFAULT_CAPABILITIES,
                ui = TestPacks.uiJson(
                    pages = """[{"id":"page-form","title":"账号管理","command":"hello"}]""",
                ),
            ),
        )
        assertTrue(
            missingCapability.any { it.path == "$.capabilities" && it.message.contains("UI") },
        )
        // A page must declare exactly one of command/path.
        val invalidShape = TestPacks.parseInvalid(
            TestPacks.manifestJson(
                id = "ui-both",
                capabilities = TestPacks.UI_CAPABILITIES,
                ui = TestPacks.uiJson(
                    pages = """[{"id":"page","title":"页","command":"hello","path":"page/help.html"}]""",
                ),
            ),
        )
        assertTrue(invalidShape.any { it.path == "$.ui.pages[0]" && it.message.contains("not both") })
    }

    @Test
    fun disableUninstallAndUpgradeRevokeOrReplaceUiRegistrations() {
        val registry = PackRegistry()
        val uiRegistry = PackUiRegistry()
        try {
            uiRegistry.attachTo(registry)
            val original = registration("ui-life-pack", 'a', 1L, formPage)
            registry.replaceAll(listOf(original))
            val first = uiRegistry.snapshot().byKind(PackUiKind.PAGE).single()
            assertEquals(original.ref, first.ref)

            // Upgrade: same pack id with new revision/epoch replaces the mount's ref.
            val upgraded = registration("ui-life-pack", 'b', 2L, twoPages)
            registry.replaceAll(listOf(upgraded))
            val afterUpgrade = uiRegistry.snapshot().byKind(PackUiKind.PAGE)
            assertEquals(2, afterUpgrade.size)
            assertEquals(setOf(upgraded.ref), afterUpgrade.map { it.ref }.toSet())
            assertTrue(afterUpgrade.none { it.ref == original.ref })
            assertEquals(upgraded.ref, uiRegistry.snapshot().find(original.ref.id, "page-form")!!.ref)

            // Disable: pack disappears from the registration snapshot, so do its mounts.
            registry.replaceAll(emptyList())
            assertTrue(uiRegistry.snapshot().entries.isEmpty())
            assertNull(uiRegistry.snapshot().find(original.ref.id, "page-form"))

            // Re-enable then uninstall: mounts appear with the new ref and vanish atomically.
            val reenabled = registration("ui-life-pack", 'c', 3L, formPage)
            registry.replaceAll(listOf(reenabled))
            assertEquals(reenabled.ref, uiRegistry.snapshot().byKind(PackUiKind.PAGE).single().ref)
            val disabledVersion = uiRegistry.snapshot().version
            registry.replaceAll(emptyList())
            assertTrue(uiRegistry.snapshot().entries.isEmpty())
            assertTrue(uiRegistry.snapshot().version > disabledVersion)
        } finally {
            uiRegistry.close()
            registry.close()
        }
    }
}
