package io.legado.app.help.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 内容 hook 挂点的源码契约（文字断言，同 ManualReplaceRuleContractTest 手法）：
 * * `ContentProcessor.getContent` 的 `contentHook` 参数默认 null——其余 11 个
 *   调用点不改，未装扩展时净化链行为与原版一致；
 * * hook 调用必须位于特殊样式占位还原之后、标题重加之前（`content != "null"`
 *   块内、`contentReplaceEnabled` 块外——手动替换模式关闭替换链时 hook 仍生效）；
 * * 只有 `ReadBook.processChapterContent` 传入 hook；编辑正文等会写回章节缓存
 *   的出口必须不传，防止把 hook 输出永久化。
 */
class ContentHookMountContractTest {

    @Test
    fun `content processor exposes an optional null-default content hook`() {
        val processor = source("app/src/main/java/io/legado/app/help/book/ContentProcessor.kt")

        assertTrue(processor.contains("contentHook: ((String) -> String)? = null"))
        // 未声明 hook 的包调用方拿到 null，此分支不进入，零额外分配。
        assertTrue(processor.contains("if (contentHook != null"))
    }

    @Test
    fun `hook runs after placeholder restore and before the title is re-added`() {
        val processor = source("app/src/main/java/io/legado/app/help/book/ContentProcessor.kt")

        val replaceBlock = processor.indexOf("if (contentReplaceEnabled)")
        val htmlRestore = processor.indexOf("useHtmlMap.forEach")
        val hookCall = processor.indexOf("contentHook.invoke(mContent)")
        val titleBlock = processor.indexOf("if (includeTitle)")
        val paragraphs = processor.indexOf("processBookParagraphs(mContent")

        assertTrue(replaceBlock > 0)
        assertTrue(htmlRestore > replaceBlock)
        // contentReplaceEnabled 块之外、占位还原之后。
        assertTrue(hookCall > htmlRestore)
        // 标题重加与分段之前：hook 输出随后被加标题、trim 与段落缩进。
        assertTrue(titleBlock > hookCall)
        assertTrue(paragraphs > hookCall)
    }

    @Test
    fun `only the reading pipeline passes the hook`() {
        val reader = source("app/src/main/java/io/legado/app/model/ReadBook.kt")

        val processChapter = reader.indexOf("internal fun processChapterContent")
        val hookPass = reader.indexOf("contentHook = PackContentHook.contentHook()")
        // processChapterContent 之后的首个成员；hook 传参必须落在这两者之间。
        val nextMember = reader.indexOf("fun loadHighlights")

        assertTrue(processChapter > 0)
        assertTrue(hookPass > processChapter)
        assertTrue(nextMember > hookPass)
        // ReadBook 全文只此一处传 hook：替换预览（buildReplacePreview）等
        // 其余 getContent 调用点一律不传。
        assertEquals(1, occurrences(reader, "contentHook = PackContentHook.contentHook()"))
    }

    @Test
    fun `cache-writing outlets never pass the hook`() {
        val editDialog = source("app/src/main/java/io/legado/app/ui/book/read/ContentEditDialog.kt")
        val export = source("app/src/main/java/io/legado/app/service/ExportBookService.kt")
        val bookController = source("app/src/main/java/io/legado/app/api/controller/BookController.kt")
        val changeSource = source(
            "app/src/main/java/io/legado/app/ui/book/changeSource/ChangeBookSourceViewModel.kt"
        )
        val searchContent = source(
            "app/src/main/java/io/legado/app/ui/book/searchContent/SearchContentViewModel.kt"
        )

        // ContentEditDialog.save 会经 BookHelp.saveText 把内容写回章节缓存，
        // 传入 hook 等于把包输出永久化（卸载不可撤），必须排除。
        assertFalse(editDialog.contains("contentHook"))
        assertFalse(export.contains("contentHook"))
        assertFalse(bookController.contains("contentHook"))
        assertFalse(changeSource.contains("contentHook"))
        assertFalse(searchContent.contains("contentHook"))
    }

    private fun occurrences(haystack: String, needle: String): Int {
        var count = 0
        var index = haystack.indexOf(needle)
        while (index >= 0) {
            count++
            index = haystack.indexOf(needle, index + needle.length)
        }
        return count
    }

    private fun source(relativePath: String): String {
        val userDir = requireNotNull(System.getProperty("user.dir"))
        val root = generateSequence(File(userDir)) { it.parentFile }
            .first { File(it, "app/src/main").isDirectory }
        return File(root, relativePath).readText().replace("\r\n", "\n")
    }
}
