package io.legado.app.help.pack

import io.legado.app.data.entities.BookSource
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackId
import io.legado.pack.api.PackState
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PackUrlRouterTest {

    private lateinit var manager: FakePackManager
    private lateinit var source: BookSource

    @Before
    fun setUp() {
        val root = Files.createTempDirectory("pack-url-router").toFile()
        manager = FakePackManager(listOf(PackFixtures.info()))
        PackHost.installForTest(
            environment = FakePackHostEnvironment(root),
            manager = manager,
            registry = PackRegistry(reservedToolNames = HostMcpToolNames.RESERVED),
            toolPermissions = PackToolPermissionStore(root.resolve("grants.json")),
        )
        PackUrlRouter.installSwitchForTest { true }
        source = BookSource(
            bookSourceUrl = "https://example.com/book",
            bookSourceName = "Example",
        )
    }

    @After
    fun tearDown() {
        PackUrlRouter.installSwitchForTest(null)
        PackHost.resetForTest()
    }

    @Test
    fun `parses pack id command and percent encoded arg`() {
        val route = PackUrlRouter.parse(
            "pack://demo.pack/source_echo?arg=%7B%22value%22%3A%22hello%22%7D"
        ) as PackRoute.Command

        assertEquals(PackId.require("demo.pack"), route.packId)
        assertEquals("source_echo", route.command)
        assertEquals("""{"value":"hello"}""", route.argJson)
    }

    @Test
    fun `parses urls without or with empty arg`() {
        assertEquals("", (PackUrlRouter.parse("pack://demo.pack/source_echo") as PackRoute.Command).argJson)
        assertEquals("", (PackUrlRouter.parse("pack://demo.pack/source_echo?") as PackRoute.Command).argJson)
        assertEquals("", (PackUrlRouter.parse("pack://demo.pack/source_echo?arg=") as PackRoute.Command).argJson)

        val upperScheme = PackUrlRouter.parse("PACK://demo.pack/source_echo") as PackRoute.Command
        assertEquals("source_echo", upperScheme.command)
    }

    @Test
    fun `keeps unencoded json and plus signs as literal arg text`() {
        val route = PackUrlRouter.parse(
            """pack://demo.pack/source_echo?arg={"query":"a+b"}"""
        ) as PackRoute.Command

        assertEquals("""{"query":"a+b"}""", route.argJson)
    }

    @Test
    fun `rejects malformed pack urls with typed messages`() {
        val cases = mapOf(
            "https://example.com/x" to "pack://",
            "pack://demo.pack" to "<包id>/<命令>",
            "pack://demo.pack/source_echo/extra" to "<包id>/<命令>",
            "pack://Demo.Pack/source_echo" to "无效的扩展包 id",
            "pack://demo.pack/SourceEcho" to "无效的命令名",
            "pack://demo.pack/source_echo#frag" to "fragment",
            "pack://demo.pack/source_echo?foo=1" to "仅支持 arg 参数",
            "pack://demo.pack/source_echo?arg=1&arg=2" to "arg 参数最多出现一次",
            "pack://demo.pack/source_echo?arg" to "arg=<URL编码的JSON>",
            "pack://demo.pack/source_echo?arg=%7" to "百分号编码不完整",
            "pack://demo.pack/source_echo?arg=%ZZ" to "非法的百分号编码",
            "pack://demo.pack/source_echo?arg=%FF" to "UTF-8",
        )
        cases.forEach { (url, expectedFragment) ->
            val route = PackUrlRouter.parse(url)
            assertTrue("URL 应判非法: $url", route is PackRoute.Invalid)
            val invalid = route as PackRoute.Invalid
            assertTrue(
                "错误说明应含 '$expectedFragment': ${invalid.message}",
                invalid.message.contains(expectedFragment)
            )
        }

        val optionSuffix = PackUrlRouter.parse(
            "pack://demo.pack/source_echo",
            hasUrlOptionSuffix = true,
        )
        assertTrue(optionSuffix is PackRoute.Invalid)
        assertTrue((optionSuffix as PackRoute.Invalid).message.contains("URL 选项后缀"))
    }

    @Test
    fun `dispatch rejects disabled switch invalid routes and missing source context`() {
        PackUrlRouter.installSwitchForTest { false }
        val route = PackUrlRouter.parse("pack://demo.pack/source_echo") as PackRoute.Command
        val disabledError = assertThrows(IllegalStateException::class.java) {
            runBlocking { PackUrlRouter.dispatch(route, source) }
        }
        assertTrue(disabledError.message!!.contains("[PACK_ROUTE_DISABLED]"))

        PackUrlRouter.installSwitchForTest { true }
        val invalidError = assertThrows(IllegalStateException::class.java) {
            runBlocking { PackUrlRouter.dispatch(PackRoute.Invalid("格式错误"), source) }
        }
        assertTrue(invalidError.message!!.contains("[PACK_ROUTE_INVALID]"))
        assertTrue(invalidError.message!!.contains("格式错误"))

        val sourceError = assertThrows(IllegalStateException::class.java) {
            runBlocking { PackUrlRouter.dispatch(route, null) }
        }
        assertTrue(sourceError.message!!.contains("书源或订阅源"))
    }

    @Test
    fun `dispatch admits and invokes through the shared source bridge`() {
        val route = PackUrlRouter.parse(
            "pack://demo.pack/source_echo?arg=%7B%22value%22%3A1%7D"
        ) as PackRoute.Command
        val data = runBlocking { PackUrlRouter.dispatch(route, source) }

        assertEquals("{\"ok\":true}", data)
        val invocation = manager.lastInvocation!!
        assertEquals(PackEntryPoint.SourceCommand("source_echo"), invocation.entry)
        assertEquals("""{"value":1}""", invocation.argJson)
        val caller = invocation.caller as PackCaller.Source
        assertEquals(PackSourceIdentity.of(source), caller.sourceKey)
    }

    @Test
    fun `dispatch keeps the engineCall admission semantics`() {
        val notExported = PackUrlRouter.parse("pack://demo.pack/add?arg=%7B%7D") as PackRoute.Command
        val permissionError = assertThrows(IllegalStateException::class.java) {
            runBlocking { PackUrlRouter.dispatch(notExported, source) }
        }
        assertTrue(permissionError.message!!.contains("[PERMISSION_DENIED]"))
        assertNull(manager.lastInvocation)

        manager.add(PackFixtures.info(state = PackState.DISABLED))
        val disabledPack = PackUrlRouter.parse("pack://demo.pack/source_echo") as PackRoute.Command
        val packDisabledError = assertThrows(IllegalStateException::class.java) {
            runBlocking { PackUrlRouter.dispatch(disabledPack, source) }
        }
        assertTrue(packDisabledError.message!!.contains("[PACK_DISABLED]"))

        val broken = PackUrlRouter.parse("pack://demo.pack/source_echo") as PackRoute.Command
        val nonJsonArg = PackUrlRouter.parse(
            "pack://demo.pack/source_echo?arg=not-json"
        ) as PackRoute.Command
        manager.add(PackFixtures.info(state = PackState.BROKEN))
        val argError = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { PackUrlRouter.dispatch(nonJsonArg, source) }
        }
        assertTrue(argError.message!!.contains("必须是 JSON 字符串"))
        assertNull(manager.lastInvocation)

        // BROKEN 放行自愈：合法参数下调用成功
        val data = runBlocking { PackUrlRouter.dispatch(broken, source) }
        assertEquals("{\"ok\":true}", data)
    }

    @Test
    fun `route switch defaults to off in config and preference xml`() {
        val appConfig = projectFile("app/src/main/java/io/legado/app/help/config/AppConfig.kt")
        assertTrue(appConfig.contains("appCtx.getPrefBoolean(PreferKey.packUrlRouteEnabled, false)"))

        val preferKey = projectFile("app/src/main/java/io/legado/app/constant/PreferKey.kt")
        assertTrue(preferKey.contains("const val packUrlRouteEnabled = \"packUrlRouteEnabled\""))

        val otherPrefs = projectFile("app/src/main/res/xml/pref_config_other.xml")
        val switchStart = otherPrefs.indexOf("android:key=\"packUrlRouteEnabled\"")
        assertTrue(switchStart > 0)
        val switchBlock = otherPrefs.substring(switchStart - 200, switchStart + 300)
        assertTrue(switchBlock.contains("android:defaultValue=\"false\""))
    }

    private fun projectFile(path: String): String = projectPath(path).readText()

    private fun projectPath(path: String): File {
        var root = File(requireNotNull(System.getProperty("user.dir")))
        repeat(6) {
            val candidate = File(root, path)
            if (candidate.exists()) return candidate
            root = root.parentFile ?: error("Project root not found for: $path")
        }
        error("Project path not found: $path")
    }
}
