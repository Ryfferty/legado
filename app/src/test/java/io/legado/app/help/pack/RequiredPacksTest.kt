package io.legado.app.help.pack

import io.legado.app.data.entities.BookSource
import io.legado.pack.api.PackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RequiredPacksTest {

    @Test
    fun `normalizes declared pack ids and ignores blanks`() {
        val source = BookSource(
            bookSourceUrl = "https://example.com/source",
            requiredPacks = listOf(" demo.pack ", "", "demo.pack", "helper.pack"),
        )

        assertEquals(listOf("demo.pack", "helper.pack"), source.requiredPackIds())
        assertEquals(emptyList<String>(), BookSource().requiredPackIds())
    }

    @Test
    fun `installed packs produce no import hint`() {
        listOf(PackState.ENABLED, PackState.BROKEN).forEach { state ->
            // BROKEN 刻意放行：engineCall 成功即可自愈，不能当缺失提示。
            assertTrue(
                resolveRequiredPackIssues(
                    listOf("demo.pack"),
                    mapOf("demo.pack" to PackFixtures.info(state = state)),
                ).isEmpty()
            )
        }
    }

    @Test
    fun `reports missing disabled and restart required packs`() {
        assertEquals(
            listOf(RequiredPackIssue("demo.pack", RequiredPackAvailability.MISSING)),
            resolveRequiredPackIssues(listOf("demo.pack"), emptyMap()),
        )
        assertEquals(
            listOf(RequiredPackIssue("demo.pack", RequiredPackAvailability.DISABLED)),
            resolveRequiredPackIssues(
                listOf("demo.pack"),
                mapOf("demo.pack" to PackFixtures.info(state = PackState.DISABLED)),
            ),
        )
        assertEquals(
            listOf(RequiredPackIssue("demo.pack", RequiredPackAvailability.NEEDS_RESTART)),
            resolveRequiredPackIssues(
                listOf("demo.pack"),
                mapOf("demo.pack" to PackFixtures.info(state = PackState.NEEDS_RESTART)),
            ),
        )
    }

    @Test
    fun `reports invalid ids and unreadable pack status`() {
        assertEquals(
            listOf(
                RequiredPackIssue("Bad/Id", RequiredPackAvailability.INVALID_ID),
                RequiredPackIssue("", RequiredPackAvailability.INVALID_ID),
            ),
            resolveRequiredPackIssues(listOf("Bad/Id", ""), emptyMap()),
        )

        assertEquals(
            listOf(RequiredPackIssue("demo.pack", RequiredPackAvailability.UNKNOWN)),
            resolveRequiredPackIssues(
                listOf("demo.pack"),
                mapOf("demo.pack" to PackFixtures.info()),
                statusUnavailable = true,
            ),
        )
    }

    @Test
    fun `install hint only applies to declared book source packs`() {
        val declared = BookSource(
            bookSourceUrl = "https://example.com/source",
            requiredPacks = listOf("demo.pack"),
        )
        val undeclared = BookSource(bookSourceUrl = "https://example.com/other")

        assertEquals(REQUIRED_PACK_INSTALL_HINT, declared.requiredPackHint("demo.pack"))
        assertEquals("", declared.requiredPackHint("other.pack"))
        assertEquals("", undeclared.requiredPackHint("demo.pack"))
        assertTrue(REQUIRED_PACK_INSTALL_HINT.contains("扩展包管理"))
    }
}