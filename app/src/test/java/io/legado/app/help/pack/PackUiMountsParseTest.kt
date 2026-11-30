package io.legado.app.help.pack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 界面侧挂载协议的纯函数解析: 表单 schema 与发现页栏条目。
 * 非法载荷必须给出用户可见的红牌文本, 不得静默截断或丢弃。
 */
class PackUiMountsParseTest {

    @Test
    fun `form schema parses fields of every supported type`() {
        val dataJson = """
            {
              "fields": [
                {"name": "keyword", "label": "Keyword", "type": "text",
                 "value": "abc", "required": true},
                {"name": "count", "label": "Count", "type": "number", "value": "3"},
                {"name": "on", "label": "Enable", "type": "switch", "value": true}
              ],
              "submitLabel": "Run"
            }
        """.trimIndent()
        val parsed = parsePackUiFormSchema(dataJson)
        assertTrue(parsed is PackUiFormParse.Schema)
        val schema = (parsed as PackUiFormParse.Schema).schema
        assertEquals(3, schema.fields.size)
        assertEquals("Run", schema.submitLabel)

        val keyword = schema.fields[0]
        assertEquals("keyword", keyword.name)
        assertEquals(PackUiFormFieldType.TEXT, keyword.type)
        assertEquals("abc", keyword.valueText)
        assertTrue(keyword.required)

        assertEquals(PackUiFormFieldType.NUMBER, schema.fields[1].type)
        assertFalse(schema.fields[1].required)

        val switch = schema.fields[2]
        assertEquals(PackUiFormFieldType.SWITCH, switch.type)
        assertTrue(switch.valueChecked)
        assertEquals("", switch.valueText)
    }

    @Test
    fun `form schema without submitLabel keeps the default`() {
        val parsed = parsePackUiFormSchema("""{"fields": []}""")
        assertTrue(parsed is PackUiFormParse.Schema)
        assertNull((parsed as PackUiFormParse.Schema).schema.submitLabel)
        assertEquals(0, parsed.schema.fields.size)
    }

    @Test
    fun `form schema rejects malformed payloads with visible errors`() {
        listOf(
            null,
            "",
            "not json",
            """{"entries": []}""",
            """{"fields": {}}""",
            """{"fields": [{"name": "a"}]}""",
            """{"fields": [{"name": "a", "label": "L", "type": "rich"}]}""",
            """{"fields": [{"name": "a", "label": "L"}]}""",
            """{"fields": [{"label": "L", "type": "text"}]}""",
            """[{"name": "a", "label": "L", "type": "text"}]""",
        ).forEach { raw ->
            val parsed = parsePackUiFormSchema(raw)
            assertTrue("expected invalid for: $raw", parsed is PackUiFormParse.Invalid)
            assertTrue(
                "invalid payload must carry a visible message",
                (parsed as PackUiFormParse.Invalid).message.isNotBlank(),
            )
        }
    }

    @Test
    fun `form schema enforces the field count cap`() {
        val fields = (1..PackUiMounts.MAX_FORM_FIELDS + 1).joinToString(",") {
            """{"name": "f$it", "label": "F$it", "type": "text"}"""
        }
        val parsed = parsePackUiFormSchema("""{"fields": [$fields]}""")
        assertTrue(parsed is PackUiFormParse.Invalid)
    }

    @Test
    fun `bar entries parse and keep invalid entries visible`() {
        val dataJson = """
            {
              "entries": [
                {"title": "Entry 1", "page": "form"},
                {"title": "", "page": "form"},
                {"title": "Entry 3"},
                {"page": "only"}
              ]
            }
        """.trimIndent()
        val parsed = parsePackUiBarEntries(dataJson)
        assertTrue(parsed is PackUiBarParse.Entries)
        val entries = (parsed as PackUiBarParse.Entries).entries
        assertEquals(4, entries.size)

        val first = entries[0]
        assertEquals("Entry 1", first.title)
        assertEquals("form", first.page)
        assertTrue(first.valid)

        // 无效条目不静默丢弃: 以禁用态+占位标题呈现
        assertFalse(entries[1].valid)
        assertFalse(entries[2].valid)
        assertFalse(entries[3].valid)
        assertNull(entries[2].page)
    }

    @Test
    fun `bar entries reject malformed payloads and the cap`() {
        listOf(
            null,
            "not json",
            """{"fields": []}""",
            """{"entries": {}}""",
        ).forEach { raw ->
            val parsed = parsePackUiBarEntries(raw)
            assertTrue("expected invalid for: $raw", parsed is PackUiBarParse.Invalid)
            assertTrue(
                (parsed as PackUiBarParse.Invalid).message.isNotBlank(),
            )
        }
        val entries = (1..PackUiMounts.MAX_BAR_ENTRIES + 1).joinToString(",") {
            """{"title": "E$it", "page": "p"}"""
        }
        assertTrue(
            parsePackUiBarEntries("""{"entries": [$entries]}""") is PackUiBarParse.Invalid
        )
    }

    @Test
    fun `result toast text surfaces errors and success messages`() {
        val failure = io.legado.pack.api.PackResult.failure(
            "req-1",
            io.legado.pack.api.PackDiagnostic(
                io.legado.pack.api.PackErrorCode.TIMEOUT,
                "timed out",
            ),
            5L,
        )
        assertEquals("[TIMEOUT] timed out", PackUiMounts.resultToastText(failure))

        val ok = io.legado.pack.api.PackResult.ok(
            "req-2", """{"message": "done"}""", 5L
        )
        assertEquals("done", PackUiMounts.resultToastText(ok))

        val silent = io.legado.pack.api.PackResult.ok("req-3", """{"value": 1}""", 5L)
        assertNull(PackUiMounts.resultToastText(silent))
    }
}
