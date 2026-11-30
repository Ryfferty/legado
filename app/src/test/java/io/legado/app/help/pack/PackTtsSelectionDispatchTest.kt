package io.legado.app.help.pack

import io.legado.app.lib.dialogs.SelectItem
import io.legado.app.utils.GSON
import io.legado.pack.api.PackCapability
import io.legado.pack.api.PackState
import io.legado.pack.api.TtsEngineSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 扩展包 TTS 选择链路回归（批一复核问题2）：选择界面保存的是 SelectItem JSON，
 * 分派与目标解析必须统一解包后再判定，否则 JSON 包装的选择值会被错分派到
 * 系统 TTS 服务（initTts 拒绝 pack 值），最终无法朗读。
 * 这里覆盖 保存格式 → 解包 → 分派判定 → 目标解析 的完整链路与源码接线。
 */
class PackTtsSelectionDispatchTest {

    /** SpeakEngineDialog.kt upTts 的保存格式。 */
    private val savedSelection = GSON.toJson(SelectItem("Demo Pack · local", "pack:demo.pack:local"))

    @Test
    fun `unwrap handles saved json and bare values`() {
        assertEquals("pack:demo.pack:local", unwrapPackTtsSelection(savedSelection))
        assertEquals("pack:demo.pack:local", unwrapPackTtsSelection("pack:demo.pack:local"))

        assertNull(unwrapPackTtsSelection(null))
        assertNull(unwrapPackTtsSelection(""))
        assertNull(unwrapPackTtsSelection("42"))
        assertNull(unwrapPackTtsSelection("not-json"))
        assertNull(unwrapPackTtsSelection(GSON.toJson(SelectItem("Device engine", "package.name"))))
        assertNull(unwrapPackTtsSelection(GSON.toJson(SelectItem("系统默认", ""))))
    }

    @Test
    fun `saved json selection dispatches to pack service`() {
        // ReadAloud.getReadAloudClass 的分派条件：JSON 包装与裸值都必须命中。
        assertTrue(isPackReadAloudEngine(savedSelection))
        assertTrue(isPackReadAloudEngine("pack:demo.pack:local"))

        // 系统引擎 JSON、数字 id 与空值不得被分派给扩展包服务。
        assertFalse(isPackReadAloudEngine(GSON.toJson(SelectItem("Device engine", "package.name"))))
        assertFalse(isPackReadAloudEngine("42"))
        assertFalse(isPackReadAloudEngine(null))
        assertFalse(isPackReadAloudEngine(""))
    }

    @Test
    fun `saved json selection resolves to the declared engine`() {
        val infos = listOf(
            PackFixtures.info(
                manifest = ttsManifest(),
                state = PackState.ENABLED,
            ),
        )
        // PackReadAloudService.resolveTarget 的目标解析链路：解包 → 严格解析 → 准入。
        val selection = parsePackTtsSelection(unwrapPackTtsSelection(savedSelection))
        assertEquals("demo.pack", selection?.packId)
        assertEquals("local", selection?.engineName)

        val resolution = resolvePackTtsEngine(infos, selection!!)
        assertTrue(resolution is PackTtsResolution.Ready)
        assertEquals("demo.pack", (resolution as PackTtsResolution.Ready).info.ref.id.value)
        assertEquals("local", resolution.engine.name)
    }

    @Test
    fun `dispatch and target resolution use the unwrap entry point in source`() {
        val readAloud = projectFile("src/main/java/io/legado/app/model/ReadAloud.kt").readText()
        val dispatchBlock = readAloud.substringAfter("private fun getReadAloudClass(): Class<*> {")
            .substringBefore("fun upReadAloudClass()")
        assertTrue(dispatchBlock.contains("isPackReadAloudEngine(ttsEngine)"))

        val packService = projectFile(
            "src/main/java/io/legado/app/service/PackReadAloudService.kt"
        ).readText()
        val resolveBlock = packService.substringAfter("private fun resolveTarget(): PackTtsEngineTarget {")
            .substringBefore("private fun unavailableMessage(")
        assertTrue(resolveBlock.contains("parsePackTtsSelection(unwrapPackTtsSelection(raw))"))
    }

    private fun ttsManifest() = PackFixtures.manifest().copy(
        capabilities = PackFixtures.manifest().capabilities + PackCapability.TTS,
        ttsEngines = listOf(TtsEngineSpec("local", "add", "Local synthesis")),
    )

    private fun projectFile(pathInApp: String): File {
        return listOf(File(pathInApp), File("app/$pathInApp"))
            .firstOrNull { it.isFile }
            ?: error("Missing project file: $pathInApp")
    }
}
