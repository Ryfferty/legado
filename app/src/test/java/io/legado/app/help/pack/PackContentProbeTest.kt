package io.legado.app.help.pack

import io.legado.pack.manifest.ManifestParseResult
import io.legado.pack.manifest.PackManifestParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 扩展包内容探测的 JVM 单测：只验证“路由提示”的判定规则，不涉及
 * Android 文件提供者或导入器；合法性仍由 pack 模块的导入器测试覆盖。
 * 另外用宿主的 `PackManifestParser` 钉住一致性：探测判为“确定非包”的输入，
 * 宿主解析器也必须拒绝；宿主接受的包，探测不得判为 OTHER。
 */
class PackContentProbeTest {

    @Test
    fun `userscript header on first line is a pack`() {
        assertEquals(
            PackContentProbe.Kind.USERSCRIPT,
            PackContentProbe.probeStream(stream("// ==Pack==\n// @id demo\n")),
        )
        assertEquals(
            PackContentProbe.Kind.USERSCRIPT,
            PackContentProbe.probeStream(stream("// ==Pack==")),
        )
    }

    @Test
    fun `bom blank lines and crlf before the header are accepted`() {
        val text = "\uFEFF  \r\n\r\n   \r\n// ==Pack==\r\n// @id demo\r\n"
        assertEquals(PackContentProbe.Kind.USERSCRIPT, PackContentProbe.probeStream(stream(text)))
    }

    @Test
    fun `ordinary javascript book sources are not packs`() {
        val bookSource = """
            var bookSource = {
                bookSourceUrl: "https://example.com",
                bookSourceName: "示例书源"
            };
            // ==Pack==
        """.trimIndent()
        assertEquals(PackContentProbe.Kind.OTHER, PackContentProbe.probeStream(stream(bookSource)))
        assertEquals(
            PackContentProbe.Kind.OTHER,
            PackContentProbe.probeStream(stream("function search() { return []; }\n")),
        )
    }

    @Test
    fun `header after a non blank first line is not a pack`() {
        val text = "/* exported for tests */\n// ==Pack==\nfunction hello() {}"
        assertEquals(PackContentProbe.Kind.OTHER, PackContentProbe.probeStream(stream(text)))
    }

    @Test
    fun `empty or blank content is not a pack`() {
        assertEquals(PackContentProbe.Kind.OTHER, PackContentProbe.probeStream(stream("")))
        assertEquals(PackContentProbe.Kind.OTHER, PackContentProbe.probeStream(stream("\r\n \n\t\n")))
    }

    @Test
    fun `scan limit is ambiguous rather than a definite non pack`() {
        val blankPrefix = "\n".repeat(PackContentProbe.MAX_HEADER_SCAN_CHARS + 1)
        assertEquals(
            PackContentProbe.Kind.AMBIGUOUS,
            PackContentProbe.probeStream(stream(blankPrefix + "// ==Pack==\n")),
        )
        // 非空首行确定不等于包头：长行可以直接判为非包。
        val longLine = "x".repeat(4 * 1024 + 1)
        assertEquals(
            PackContentProbe.Kind.OTHER,
            PackContentProbe.probeStream(stream(longLine + "\n// ==Pack==\n")),
        )
    }

    @Test
    fun `whitespace padded header line is accepted like the host parser`() {
        // 导入器对首行做 trim 后再比较；行首大量空白不能成为“非包”的理由。
        val padded = " ".repeat(4 * 1024 + 512) + "// ==Pack=="
        assertEquals(
            PackContentProbe.Kind.USERSCRIPT,
            PackContentProbe.probeStream(stream(userscript(headerLine = padded))),
        )
        assertEquals(
            PackContentProbe.Kind.USERSCRIPT,
            PackContentProbe.probeStream(stream(" ".repeat(5_000) + "\n" + userscript())),
        )
    }

    @Test
    fun `probe never calls a host accepted pack a definite non pack`() {
        val oversizedPrefix = "\n".repeat(PackContentProbe.MAX_HEADER_SCAN_CHARS + 1)
        val paddedHeader = " ".repeat(4 * 1024 + 512) + "// ==Pack=="
        listOf(
            userscript(),
            oversizedPrefix + userscript(),
            userscript(headerLine = paddedHeader),
        ).forEach { text ->
            val parsed = PackManifestParser().parseUserScript(text)
            assertTrue("host parser rejected fixture: $parsed", parsed is ManifestParseResult.Valid)
            assertNotEquals(
                "probe must not classify a host-accepted pack as other",
                PackContentProbe.Kind.OTHER,
                PackContentProbe.probeStream(stream(text)),
            )
        }
    }

    @Test
    fun `definite non pack verdicts agree with the host parser`() {
        listOf(
            "",
            "\r\n \n\t\n",
            "function search() { return []; }\n",
            "x".repeat(4 * 1024 + 1) + "\n// ==Pack==\n",
        ).forEach { text ->
            assertEquals(PackContentProbe.Kind.OTHER, PackContentProbe.probeStream(stream(text)))
            assertTrue(
                "host parser accepted content the probe called non-pack: $text",
                PackManifestParser().parseUserScript(text) is ManifestParseResult.Invalid,
            )
        }
    }

    @Test
    fun `zip signature alone is reported as zip by the stream probe`() {
        assertEquals(
            PackContentProbe.Kind.ZIP,
            PackContentProbe.probeStream(stream("PK\u0003\u0004not really a zip")),
        )
    }

    @Test
    fun `zip with a root pack json is a pack`() {
        val file = zipFile("pack.json" to "{}", "main.js" to "function hello() {}")
        try {
            assertEquals(PackContentProbe.Kind.ZIP, PackContentProbe.probeFile(file))
            assertTrue(PackContentProbe.hasRootManifest(file))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `zip without a root pack json is not a pack`() {
        val nested = zipFile("nested/pack.json" to "{}", "main.js" to "")
        val plain = zipFile("main.js" to "", "readme.md" to "")
        try {
            assertEquals(PackContentProbe.Kind.OTHER, PackContentProbe.probeFile(nested))
            assertFalse(PackContentProbe.hasRootManifest(nested))
            assertEquals(PackContentProbe.Kind.OTHER, PackContentProbe.probeFile(plain))
        } finally {
            nested.delete()
            plain.delete()
        }
    }

    @Test
    fun `corrupt zip like file is not a pack`() {
        val file = Files.createTempFile("pack-probe-bad", ".zip").toFile()
        try {
            file.writeText("PK not a real zip")
            assertEquals(PackContentProbe.Kind.OTHER, PackContentProbe.probeFile(file))
        } finally {
            file.delete()
        }
    }

    /** 与 `PackManifestParser.parseUserScript` 兼容的最小单文件包。 */
    private fun userscript(headerLine: String = "// ==Pack=="): String = buildString {
        append(headerLine).append('\n')
        append("// @id probe-consistency\n")
        append("// @name Probe Consistency\n")
        append("// @version 1.0.0\n")
        append("// @versionCode 1\n")
        append("// @packLib >=1.0.0 <2.0.0\n")
        append("// @command hello\n")
        append("// ==/Pack==\n")
        append("globalThis.__packExports = { hello: function () { return 1; } };\n")
    }

    private fun stream(text: String): ByteArrayInputStream =
        ByteArrayInputStream(text.toByteArray(StandardCharsets.UTF_8))

    private fun zipFile(vararg entries: Pair<String, String>): File {
        val file = Files.createTempFile("pack-probe", ".zip").toFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray(StandardCharsets.UTF_8))
                zip.closeEntry()
            }
        }
        return file
    }
}