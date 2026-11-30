package io.legado.pack.manifest

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.pack.TestPacks
import io.legado.pack.api.PackUiKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 教程示例与严格解析器的一致性（批一复核问题10）：
 * docs/pack-authoring.md §7.4 的 `ui` 示例必须原样通过实际 manifest 解析器
 * （id 形如 demo_button, 不含点号）; 同时点号 id 仍被拒绝——用例固定
 * 严格校验不放宽。
 */
class PackAuthoringDocUiExampleTest {

    private val docCommands = """
        [
            {"name":"ui_button","component":"main"},
            {"name":"ui_bar","component":"main"},
            {"name":"ui_page","component":"main"}
        ]
    """.trimIndent()

    @Test
    fun `ui example from the authoring guide passes the strict parser`() {
        val doc = projectFile("docs/pack-authoring.md").readText()
        val section = doc.substringAfter("### 7.4 `ui` 挂载")
            .substringBefore("完整命令协议")
        val jsonBlock = section.substringAfter("```json")
            .substringBefore("```")
        // modules:pack 只依赖 Gson（见 build.gradle 的 implementation libs.gson），
        // 测试源集沿用同一 JSON 库，不引入 kotlinx-serialization。
        // 文档示例是 manifest 字段片段（无外层大括号），包进 `{}` 才是完整 JSON，
        // 解析取值全部逐字来自文档，不手工转录。
        val uiObject = (JsonParser.parseString("{${jsonBlock.trim()}}") as JsonObject)["ui"]
            ?: error("文档示例缺少 ui 段")

        val manifest = TestPacks.parseValid(
            TestPacks.manifestJson(
                commands = docCommands,
                capabilities = """["UI"]""",
                ui = uiObject.toString(),
            )
        )

        val mounts = manifest.ui.all()
        assertEquals(3, mounts.size)
        assertEquals(
            setOf(PackUiKind.BUTTON, PackUiKind.BAR, PackUiKind.PAGE),
            mounts.map { it.kind }.toSet(),
        )
        // 教程示例 id 均为合法形式（无点号）
        assertTrue(mounts.map { it.id }.all { id -> !id.contains('.') })
    }

    @Test
    fun `dotted ids are still rejected by the strict parser`() {
        val dotted = TestPacks.manifestJson(
            commands = docCommands,
            capabilities = """["UI"]""",
            ui = TestPacks.uiJson(
                buttons = """[{"id":"demo.btn","title":"演示按钮","command":"ui_button"}]""",
            ),
        )
        val result = PackManifestParser(ManifestValidationContext()).parseJson(dotted)
        assertTrue(
            "带点号的 ui id 必须被严格拒绝",
            result is ManifestParseResult.Invalid,
        )
    }

    private fun projectFile(pathFromRepoRoot: String): File {
        return listOf(
            File("../../$pathFromRepoRoot"),
            File("../$pathFromRepoRoot"),
            File(pathFromRepoRoot),
        ).firstOrNull { it.isFile }
            ?: error("Missing project file: $pathFromRepoRoot")
    }
}
