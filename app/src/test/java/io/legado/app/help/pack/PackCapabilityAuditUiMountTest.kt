package io.legado.app.help.pack

import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackCapability
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackUi
import io.legado.pack.api.PackUiKind
import io.legado.pack.api.PackUiSpec
import io.legado.pack.api.RelativePath
import io.legado.pack.api.RevisionId
import io.legado.pack.registry.PackRegistration
import io.legado.pack.registry.PackRegistry
import io.legado.pack.registry.RegistrationResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * F6-01 capability audit for page construction:
 * * page snapshots/list entries are manifest metadata only and never execute
 *   package code;
 * * entering a page invokes the command bound to the rendered PackRef, and an
 *   old ref (upgrade/uninstall/other pack) is never redirected;
 * * page templates build only on entry and release their observer/WebView on
 *   exit (no resident page component).
 */
class PackCapabilityAuditUiMountTest {

    private lateinit var root: File
    private lateinit var registry: PackRegistry
    private lateinit var manager: FakePackManager

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pack-cap-ui-audit").toFile()
        registry = PackRegistry(reservedToolNames = HostMcpToolNames.RESERVED)
        manager = FakePackManager()
        PackHost.installForTest(
            environment = FakePackHostEnvironment(root),
            manager = manager,
            registry = registry,
            toolPermissions = PackToolPermissionStore(root.resolve("grants.json")),
        )
    }

    @After
    fun tearDown() {
        PackUiMountObserver.resetForTest()
        PackHost.resetForTest()
        root.deleteRecursively()
    }

    private fun pageManifest(id: PackId = PackFixtures.packId): PackManifest {
        val base = PackFixtures.manifest()
        return base.copy(
            id = id,
            capabilities = base.capabilities + PackCapability.UI,
            // Two test packs are registered together; shared tool names would
            // make PackRegistry reject the snapshot as a tool conflict.
            mcpTools = emptyList(),
            ui = PackUi(
                pages = listOf(
                    PackUiSpec.Page("page-form", "账号管理", command = "add"),
                    PackUiSpec.Page("page-web", "说明页", path = RelativePath.require("page/help.html")),
                ),
            ),
        )
    }

    private fun registration(manifest: PackManifest, revisionChar: Char, epoch: Long): PackRegistration =
        PackRegistration(
            PackRef(manifest.id, RevisionId.require(revisionChar.toString().repeat(64)), epoch),
            manifest,
        )

    private fun read(path: String): String =
        sequenceOf(File(path), File("app/$path"))
            .firstOrNull(File::isFile)
            ?.readText()
            ?.replace("\r\n", "\n")
            ?: error("missing project file: $path")

    private fun registerAll(registrations: List<PackRegistration>): RegistrationResult.Applied {
        val result = registry.replaceAll(registrations)
        assertTrue("registry rejected registrations: $result", result is RegistrationResult.Applied)
        return result as RegistrationResult.Applied
    }

    @Test
    fun pageSnapshotIsMetadataOnlyAndDoesNotInvokePackCode() {
        val manifest = pageManifest()
        val applied = registry.replaceAll(listOf(registration(manifest, 'a', 1L))) as RegistrationResult.Applied
        assertEquals(applied.snapshot.version, PackHost.uiRegistry.snapshot().version)

        // Reading the page snapshot through the mount entry point lists metadata only.
        val snapshot = runBlocking { PackUiMounts.awaitSnapshot() }
        assertEquals(
            listOf("page-form", "page-web"),
            snapshot.byKind(PackUiKind.PAGE).map { it.id },
        )
        assertNull("awaiting metadata must not execute pack code", manager.lastInvocation)
        assertNull(manager.lastBlockingInvocation)
        assertEquals(2, PackUiMounts.pages().size)
        assertNull("listing pages must not execute pack code", manager.lastInvocation)

        // Entering the form page triggers the page command with the rendered ref.
        manager.add(PackFixtures.info(manifest = manifest, epoch = 1L))
        val entry = PackUiMounts.findMount(manifest.id.value, "page-form")!!
        val result = runBlocking {
            PackUiMounts.invokeHostCommand(entry, "add", """{"action":"schema"}""")
        }
        assertFalse(result.isError)
        val invocation = manager.lastInvocation
        assertNotNull(invocation)
        assertEquals(entry.ref, invocation!!.expectedRef)
        assertEquals(PackEntryPoint.DirectCommand("add"), invocation.entry)
        assertEquals(PackCaller.Host, invocation.caller)
        assertEquals("""{"action":"schema"}""", invocation.argJson)
    }

    @Test
    fun boundPageCommandUsesEntryRefAndOldRefsAreRejectedAfterUpgradeUninstallOrOtherPack() {
        val manifestA = pageManifest()
        val registrationA1 = registration(manifestA, 'a', 1L)
        manager.add(PackFixtures.info(manifest = manifestA, epoch = 1L))
        registerAll(listOf(registrationA1))
        val entryA1 = PackUiMounts.findMount(manifestA.id.value, "page-form")!!
        val encodedA1 = PackUiMounts.encodeMountRef(entryA1)
        assertEquals(entryA1, PackUiMounts.resolveRenderedMount(encodedA1))

        val firstResult = runBlocking {
            PackUiMounts.invokeHostCommand(entryA1, "add", """{"action":"schema"}""")
        }
        assertFalse(firstResult.isError)
        assertEquals(entryA1.ref, manager.lastInvocation!!.expectedRef)

        // Upgrade the same pack: new revision/epoch, same page id. The old rendered
        // ref is rejected (resolved as null) instead of redirecting to the new ref.
        val revisionB = RevisionId.require("b".repeat(64))
        val upgradedRef = PackRef(manifestA.id, revisionB, 2L)
        val manifestA2 = pageManifest()
        manager.add(PackFixtures.info(manifest = manifestA2, epoch = 2L).copy(ref = upgradedRef))
        registerAll(listOf(PackRegistration(upgradedRef, manifestA2)))
        assertNull(PackUiMounts.resolveRenderedMount(encodedA1))
        val entryA2 = PackUiMounts.findMount(manifestA.id.value, "page-form")!!
        assertEquals(upgradedRef, entryA2.ref)
        assertEquals(entryA2, PackUiMounts.resolveRenderedMount(PackUiMounts.encodeMountRef(entryA2)))

        val staleInvocation = PackInvocation(
            expectedRef = entryA1.ref,
            entry = PackEntryPoint.DirectCommand("add"),
            argJson = """{"action":"schema"}""",
            caller = PackCaller.Host,
        )
        val rejected = runBlocking { PackHost.manager.invokeBlocking(staleInvocation) }
        assertTrue("stale rendered ref must fail admission", rejected.isError)
        assertEquals(entryA1.ref, manager.lastInvocation!!.expectedRef)

        // Another pack declaring the same page id must not satisfy an old ref either.
        val manifestB = pageManifest(PackId.require("other.pack"))
        val registrationB = registration(manifestB, 'c', 1L)
        manager.add(PackFixtures.info(manifest = manifestB, epoch = 1L).copy(ref = registrationB.ref))
        registerAll(listOf(PackRegistration(upgradedRef, manifestA2), registrationB))
        assertNull(PackUiMounts.resolveRenderedMount(encodedA1))
        val entryB = PackUiMounts.findMount("other.pack", "page-form")!!
        assertNotEquals(entryA1.ref, entryB.ref)
        assertEquals(entryB, PackUiMounts.resolveRenderedMount(PackUiMounts.encodeMountRef(entryB)))
        assertNull(PackUiMounts.resolveRenderedMount(encodedA1.replace(manifestA.id.value, "other.pack")))

        // Uninstall A: both its old and current encodings are rejected; B still resolves.
        runBlocking { manager.uninstall(manifestA.id) }
        registerAll(listOf(registrationB))
        assertNull(PackUiMounts.resolveRenderedMount(encodedA1))
        assertNull(PackUiMounts.resolveRenderedMount(PackUiMounts.encodeMountRef(entryA2)))
        assertEquals(entryB, PackUiMounts.resolveRenderedMount(PackUiMounts.encodeMountRef(entryB)))
    }

    @Test
    fun pageTemplatesBuildOnEntryAndReleaseObserverAndWebViewOnExit() {
        val pages = read("src/main/java/io/legado/app/ui/pack/PackPagesActivity.kt")
        val openBlock = pages.substringAfter("fun open(context: Context, mountRef: String) {")
            .substringBefore("fun barTargetMountRef")
        val resolveIndex = openBlock.indexOf("val entry = PackUiMounts.resolveRenderedMount(mountRef)")
        assertTrue("open must resolve the rendered ref first", resolveIndex >= 0)
        assertTrue("resolve must precede both page template branches",
            resolveIndex < openBlock.indexOf("PackFormPageActivity") &&
                resolveIndex < openBlock.indexOf("PackWebPageActivity"))
        assertTrue(openBlock.contains("spec.command != null -> context.startActivity<PackFormPageActivity>"))
        assertTrue(openBlock.contains("spec.path != null -> context.startActivity<PackWebPageActivity>"))
        assertTrue(openBlock.contains("toastOnUi(R.string.pack_ui_mount_missing)"))
        assertTrue(pages.contains("PackUiMounts.awaitSnapshot()"))
        assertFalse("the pages list/open entry must not invoke pack commands itself", pages.contains("invokeHostCommand"))

        val form = read("src/main/java/io/legado/app/ui/pack/PackFormPageActivity.kt")
        val formCreate = form.substringAfter("override fun onActivityCreated(savedInstanceState: Bundle?) {")
            .substringBefore("override fun onResume()")
        val formAwait = formCreate.indexOf("PackUiMounts.awaitSnapshot()")
        val formResolve = formCreate.indexOf("PackUiMounts.resolveRenderedMount")
        val formLoad = formCreate.indexOf("loadSchema(entry, spec)")
        assertTrue("form page waits for registry recovery before resolving",
            formAwait in 0 until formResolve)
        assertTrue("form page builds its schema only when entered", formResolve in 0 until formLoad)
        assertEquals(
            "loadSchema must have exactly the declaration and the page-entry call",
            2,
            Regex("\\bloadSchema\\(").findAll(form).count(),
        )
        val formResume = form.substringAfter("override fun onResume() {").substringBefore("override fun onPause()")
        assertFalse(formResume.contains("loadSchema"))
        assertFalse(formResume.contains("invokeHostCommand"))
        val formPause = form.substringAfter("override fun onPause() {").substringBefore("private fun loadSchema(")
        assertTrue(formPause.contains("PackUiMountObserver.removeListener(mountsChangedListener)"))
        val formListener = form.substringAfter("private val mountsChangedListener = {")
            .substringBefore("override fun onActivityCreated")
        assertTrue(formListener.contains("PackUiMounts.resolveRenderedMount"))
        assertTrue(formListener.contains("finish()"))
        assertFalse("form page must not keep static/resident state", form.contains("companion object"))

        val web = read("src/main/java/io/legado/app/ui/pack/PackWebPageActivity.kt")
        val webCreate = web.substringAfter("override fun onActivityCreated(savedInstanceState: Bundle?) {")
            .substringBefore("override fun onResume()")
        val webAwait = webCreate.indexOf("PackUiMounts.awaitSnapshot()")
        val webResolve = webCreate.indexOf("PackUiMounts.resolveRenderedMount")
        val webLoad = webCreate.indexOf("loadUrl(")
        assertTrue(webAwait in 0 until webResolve)
        assertTrue("WebView page loads only when entered", webResolve in 0 until webLoad)
        val webResume = web.substringAfter("override fun onResume() {").substringBefore("override fun onPause()")
        assertFalse(webResume.contains("loadUrl"))
        val webPause = web.substringAfter("override fun onPause() {").substringBefore("override fun onDestroy()")
        assertTrue(webPause.contains("PackUiMountObserver.removeListener(mountsChangedListener)"))
        val webDestroy = web.substringAfter("override fun onDestroy() {").substringBefore("private fun findEntry()")
        assertTrue("WebView must stop loading on exit", webDestroy.contains("stopLoading()"))
        assertTrue("WebView must be destroyed on exit", webDestroy.contains("destroy()"))
        assertFalse("WebView page must not keep static/resident state", web.contains("companion object"))
    }
}
