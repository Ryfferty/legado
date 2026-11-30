package io.legado.app.help.pack

import io.legado.pack.api.CommandSpec
import io.legado.pack.api.ComponentSpec
import io.legado.pack.api.HookSpec
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackCapability
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackJsProtocol
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackState
import io.legado.pack.api.RelativePath
import io.legado.pack.api.VersionRange
import io.legado.pack.registry.PackRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 内容 hook 运行器（阅读净化环节挂点）的 JVM 契约：
 * * 无启用且声明 hook 的包时 `contentHook()` 返回 null（净化链零影响）；
 * * 多包按包 id 稳定排序、包内按声明顺序串行链式调用；
 * * 失败＝红牌诊断 + 正文保留原文（不静默吞、不写错误文本进正文）；
 * * 入参/返回固定 `{"content": "..."}`，非法返回结构按 UNSUPPORTED 红牌。
 */
class PackContentHookTest {

    private lateinit var manager: FakePackManager
    private val failures = mutableListOf<Triple<PackId, String, PackDiagnostic>>()
    private val recordedInvocations = mutableListOf<PackInvocation>()

    @Before
    fun setUp() {
        val root = Files.createTempDirectory("pack-content-hook").toFile()
        manager = FakePackManager()
        PackHost.installForTest(
            environment = FakePackHostEnvironment(root),
            manager = manager,
            registry = PackRegistry(reservedToolNames = HostMcpToolNames.RESERVED),
            toolPermissions = PackToolPermissionStore(root.resolve("grants.json")),
        )
        PackContentHook.installFailureSinkForTest { info, hook, diagnostic ->
            failures += Triple(info.ref.id, hook.name, diagnostic)
        }
        manager.resultFactory = { invocation ->
            recordedInvocations += invocation
            val content = Json.parseToJsonElement(invocation.argJson)
                .jsonObject["content"]!!.jsonPrimitive.content
            PackResult.ok(
                "fake",
                buildJsonObject {
                    put("content", "$content-${invocation.expectedRef.id.value}")
                }.toString(),
                1L,
            )
        }
    }

    @After
    fun tearDown() {
        PackContentHook.installFailureSinkForTest(null)
        PackHost.resetForTest()
    }

    @Test
    fun `content hook is null without any declaring pack`() {
        manager.add(PackFixtures.info())
        assertNull(PackContentHook.contentHook())
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `content hook is null without any installed pack`() {
        assertNull(PackContentHook.contentHook())
        // manager 已注入（本进程已构造）时快速路径放行，仅做内存 list()。
        assertEquals(1, manager.listCalls)
    }

    @Test
    fun `no pack directory on disk keeps the manager unconstructed`() {
        // 终局复核第 3 轮问题 2：无包时 contentHook() 不但返回 null，还不得
        // 构造/访问包管理器——DefaultPackManager 构造即创建 packs 根目录并
        // 执行磁盘恢复扫描，扫描异常会进入阅读加载错误路径。不注入 manager、
        // packs 根不存在，模拟冷启动无包进程；根目录未出现即证明 manager
        // 从未被构造（ensureRoot() 是其构造期的第一件事）。
        val root = Files.createTempDirectory("pack-content-hook-absent").toFile()
        val absentPacksRoot = File(root, "packs")
        PackHost.installForTest(
            environment = FakePackHostEnvironment(absentPacksRoot),
            manager = null,
            registry = PackRegistry(reservedToolNames = HostMcpToolNames.RESERVED),
            toolPermissions = PackToolPermissionStore(root.resolve("grants.json")),
        )
        assertNull(PackContentHook.contentHook())
        assertFalse(absentPacksRoot.exists())
    }

    @Test
    fun `an empty packs root still keeps the manager unconstructed`() {
        // 全部卸载后残留的空根目录（只含宿主隐藏目录）同样视为无包。
        val root = Files.createTempDirectory("pack-content-hook-empty").toFile()
        val packsRoot = File(root, "packs").apply { mkdirs() }
        File(packsRoot, ".host").mkdirs()
        PackHost.installForTest(
            environment = FakePackHostEnvironment(packsRoot),
            manager = null,
            registry = PackRegistry(reservedToolNames = HostMcpToolNames.RESERVED),
            toolPermissions = PackToolPermissionStore(root.resolve("grants.json")),
        )
        assertNull(PackContentHook.contentHook())
        assertTrue(
            "宿主隐藏目录之外的包目录不应出现",
            packsRoot.listFiles { file -> !file.name.startsWith(".") }!!.isEmpty(),
        )
    }

    @Test
    fun `applies hooks chained in stable pack id order`() {
        manager.add(hookPackInfo("b.pack", hookName = "clean"))
        manager.add(hookPackInfo("a.pack", hookName = "purify"))

        val result = PackContentHook.contentHook()!!.invoke("正文第一行\n正文第二行")

        assertEquals("正文第一行\n正文第二行-a.pack-b.pack", result)
        assertTrue(failures.isEmpty())

        assertEquals(2, recordedInvocations.size)
        val first = recordedInvocations[0]
        assertEquals(PackId.require("a.pack"), first.expectedRef.id)
        // 调用的是 hook 声明的 command（与 hook 名不同，防混用）。
        assertEquals(PackEntryPoint.DirectCommand("hello"), first.entry)
        assertEquals(PackCaller.Host, first.caller)
        assertNull(first.timeoutMs)
        assertTrue(first.argJson.contains("正文第一行"))
        val second = recordedInvocations[1]
        assertEquals(PackId.require("b.pack"), second.expectedRef.id)
        // 后一个包收到前一个 hook 的输出。
        assertTrue(second.argJson.contains("正文第二行-a.pack"))
    }

    @Test
    fun `a failed hook keeps the original text and later packs still run`() {
        manager.add(hookPackInfo("a.pack", hookName = "purify"))
        manager.add(hookPackInfo("b.pack", hookName = "clean"))
        manager.resultFactory = { invocation ->
            if (invocation.expectedRef.id.value == "a.pack") {
                PackResult.failure(
                    "fake",
                    PackDiagnostic(PackErrorCode.TIMEOUT, "pack call timed out"),
                    1L,
                )
            } else {
                PackResult.ok("fake", """{"content":"净化后正文"}""", 1L)
            }
        }

        val result = PackContentHook.contentHook()!!.invoke("原始正文")

        // a 失败保留原文（b 收到的是原文），b 的处理仍生效。
        assertEquals("净化后正文", result)
        val failure = failures.single()
        assertEquals(PackId.require("a.pack"), failure.first)
        assertEquals("purify", failure.second)
        assertEquals(PackErrorCode.TIMEOUT, failure.third.code)
        assertTrue(failure.third.isRedCard)
    }

    @Test
    fun `a malformed response keeps the original text with a red card`() {
        manager.add(hookPackInfo("demo.pack", hookName = "purify"))
        manager.resultFactory = { PackResult.ok("fake", """{"ok":true}""", 1L) }

        val result = PackContentHook.contentHook()!!.invoke("原始正文")

        assertEquals("原始正文", result)
        assertEquals(PackErrorCode.UNSUPPORTED, failures.single().third.code)
    }

    @Test
    fun `oversize content never reaches the pack and keeps the text`() {
        manager.add(hookPackInfo("demo.pack", hookName = "purify"))
        val content = "x".repeat(PackJsProtocol.MAX_JSON_CHARS)

        val result = PackContentHook.contentHook()!!.invoke(content)

        assertEquals(content, result)
        assertEquals(PackErrorCode.IMPORT_LIMIT_EXCEEDED, failures.single().third.code)
        assertNull(manager.lastBlockingInvocation)
    }

    @Test
    fun `targets exclude disabled and needs-restart packs but admit broken`() {
        val enabled = hookPackInfo("enabled.pack")
        val broken = hookPackInfo("broken.pack", state = PackState.BROKEN)
        val disabled = hookPackInfo("disabled.pack", state = PackState.DISABLED)
        val restart = hookPackInfo("restart.pack", state = PackState.NEEDS_RESTART)
        val plain = PackFixtures.info()

        val targets = PackContentHook.hookTargets(listOf(plain, disabled, restart, broken, enabled))

        assertEquals(
            listOf("broken.pack", "enabled.pack"),
            targets.map { it.ref.id.value },
        )
    }

    @Test
    fun `parse hook content accepts only a non empty content string`() {
        assertEquals("正文", PackContentHook.parseHookContent("""{"content":"正文"}"""))
        assertParseRejected(null)
        assertParseRejected("")
        assertParseRejected("not-json")
        assertParseRejected("""{"text":"正文"}""")
        assertParseRejected("""{"content":123}""")
        assertParseRejected("""{"content":""}""")
        assertParseRejected("\"plain text\"")
    }

    private fun assertParseRejected(dataJson: String?) {
        var rejected = false
        try {
            PackContentHook.parseHookContent(dataJson)
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue("expected rejection for: $dataJson", rejected)
    }

    private fun hookPackInfo(
        packId: String,
        hookName: String = "purify",
        command: String = "hello",
        state: PackState = PackState.ENABLED,
    ) = PackFixtures.info(
        manifest = PackManifest(
            schemaVersion = 1,
            id = PackId.require(packId),
            name = "Hook Pack $packId",
            version = "1.0.0",
            versionCode = 1,
            packLib = VersionRange.ANY,
            components = listOf(
                ComponentSpec.Js("main", RelativePath.require("main.js")),
            ),
            commands = listOf(
                CommandSpec(command, "main"),
            ),
            capabilities = setOf(PackCapability.CONTENT_HOOK),
            hooks = listOf(
                HookSpec(hookName, command),
            ),
        ),
        state = state,
    )
}
