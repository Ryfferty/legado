package io.legado.app.web.mcp

import io.legado.app.model.jsSource.JsSourceUpsert
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class McpSourceStoreTest {

    @Test
    fun parsesBomPrefixedDeclarativeSource() {
        val source = McpSourceStore.parseDeclarative(
            "\uFEFF  {\"bookSourceName\":\"test\",\"bookSourceUrl\":\"https://example.test\"}"
        )

        assertEquals("test", source.bookSourceName)
        assertEquals("https://example.test", source.bookSourceUrl)
        assertNull(source.mainJs)
    }

    @Test
    fun rejectsJavaScriptSourceInJsonMode() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            McpSourceStore.parseDeclarative(
                "{\"bookSourceName\":\"test\",\"bookSourceUrl\":\"https://example.test\",\"mainJs\":\"x\"}"
            )
        }

        assertTrue(error.message.orEmpty().contains("format=js"))
    }

    @Test
    fun rejectsOversizedJson() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            McpSourceStore.parseDeclarative("x".repeat(JsSourceUpsert.MAX_SOURCE_BYTES + 1))
        }

        assertTrue(error.message.orEmpty().contains("1 MiB"))
    }

    @Test
    fun rejectsMalformedJsonWithIllegalArgument() {
        // 解析器异常（JsonSyntaxException）与 null 文档都必须在校验边界统一成
        // IllegalArgumentException，MCP 处理器才能把它们映射为 INVALID_REQUEST。
        listOf("{not json", "[]", "null", "{}").forEach { payload ->
            assertThrows(
                payload,
                IllegalArgumentException::class.java,
            ) {
                McpSourceStore.parseDeclarative(payload)
            }
        }
    }
}
