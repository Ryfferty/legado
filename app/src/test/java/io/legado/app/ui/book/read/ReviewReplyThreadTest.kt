package io.legado.app.ui.book.read

import io.legado.app.model.analyzeRule.ReviewRuleParser.DetailItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ReviewReplyThreadTest {

    private val root = item("root", name = "作者")

    @Test
    fun `explicit ids group replies to same-name authors in source order`() {
        val replies = listOf(
            item("first", "root", name = "读者"),
            item("second", "root", name = "读者"),
            item("answer", "second"),
            item("other", "first"),
            item("follow-up", "other"),
            item("last", "first", replyToName = "书源昵称"),
        )

        val rows = root.copy(replies = replies).repliesForDisplay()

        assertEquals(listOf("first", "other", "follow-up", "last", "second", "answer"), rows.map { it.id })
        assertEquals(listOf("作者", "读者", "other", "书源昵称", "作者", "读者"), rows.map { it.replyToName })
    }

    @Test
    fun `parent from a later page resolves an earlier reply without changing the stored page`() {
        val first = root.copy(replies = listOf(item(null, "late"), item("plain")))
        assertNull(first.repliesForDisplay().first().replyToName)

        val merged = first.copy(replies = first.replies + item("late", name = "小舟"))
        val rows = merged.repliesForDisplay()

        assertEquals(listOf("plain", "late", null), rows.map { it.id })
        assertEquals("小舟", rows.last().replyToName)
        assertNull(merged.replies.first().replyToName)
        assertEquals("late", merged.replies.first().replyToId)
    }

    @Test
    fun `missing self and cyclic targets stay visible without guessed names`() {
        val replies = listOf(
            item("orphan", "unloaded"), item("plain"),
            item("self", "self"), item("a", "b"), item("b", "a"),
            item("c", "a", replyToName = "书源昵称"),
        )
        assertEquals(replies, root.copy(replies = replies).repliesForDisplay())
    }

    @Test
    fun `legacy replies keep names and order without parent ids`() {
        val replies = listOf(item("a", replyToName = "小舟"), item(null))
        assertEquals(replies, root.copy(replies = replies).repliesForDisplay())
    }

    @Test
    fun `deep reply chains display without recursion`() {
        val replies = (2048 downTo 1).map { item(it.toString(), (it - 1).toString()) }
        val rows = root.copy(id = "0", replies = replies).repliesForDisplay()
        assertEquals(replies.size, rows.size)
        assertEquals("作者", rows.first().replyToName)
        assertEquals("2047", rows.last().replyToName)
    }

    // ------------------------------------------------------------------
    // fork 追加（P6-04 富文本与 #1494 回复关系并存）
    // ------------------------------------------------------------------

    @Test
    fun `legacy replies without parent ids reuse the stored list instance`() {
        val replies = listOf(item("a", replyToName = "小舟"), item(null))
        assertSame(replies, root.copy(replies = replies).repliesForDisplay())
    }

    @Test
    fun `inferred target names keep rich text format and never rewrite stored replies`() {
        val rich = item("r2", "r1", contentFormat = "html", content = "<b>回复</b>")
        val target = item("r1", "root", name = "甲")
        val stored = root.copy(replies = listOf(rich, target))

        val rows = stored.repliesForDisplay()

        // 目标评论排在它的回复前面
        assertEquals(listOf("r1", "r2"), rows.map { it.id })
        assertEquals("甲", rows[1].replyToName)
        assertEquals("<b>回复</b>", rows[1].content)
        assertEquals("html", rows[1].contentFormat)
        assertEquals("作者", rows[0].replyToName)
        // 存储的扁平列表不被改写：分页计数与去重仍以它为准
        assertNull(stored.replies[0].replyToName)
        assertEquals("html", stored.replies[0].contentFormat)
        assertNull(stored.replies[1].replyToName)
    }

    @Test
    fun `source provided target name wins over the inferred one`() {
        val replies = listOf(
            item("r2", "r1", name = "乙", replyToName = "书源昵称", contentFormat = "html"),
            item("r1", "root", name = "甲"),
        )
        val rows = root.copy(replies = replies).repliesForDisplay()

        assertEquals(listOf("r1", "r2"), rows.map { it.id })
        assertEquals("书源昵称", rows[1].replyToName)
        assertEquals("html", rows[1].contentFormat)
    }

    @Test
    fun `expand state key uses reply target id only for replies that provide one`() {
        // 有 replyToId 的回复：以 id 标识目标，昵称变化不影响键
        assertEquals(
            "|replyToId:r1",
            replyTargetStateKey(isReply = true, replyToId = " r1 ", replyToName = null)
        )
        assertEquals(
            "|replyToId:r1",
            replyTargetStateKey(isReply = true, replyToId = "r1", replyToName = "甲")
        )
        // 没有 replyToId 的旧回复：沿用原 replyToName 片段
        assertEquals(
            "|replyTo:小舟",
            replyTargetStateKey(isReply = true, replyToId = null, replyToName = "小舟")
        )
        assertEquals(
            "|replyTo:",
            replyTargetStateKey(isReply = true, replyToId = "  ", replyToName = null)
        )
        // 主评论即使带有 replyToId 也不改变原键
        assertEquals(
            "|replyTo:",
            replyTargetStateKey(isReply = false, replyToId = "r1", replyToName = null)
        )
    }

    @Test
    fun `duplicate reply ids are never used to infer target names`() {
        val replies = listOf(
            item("x", "dup", content = "回复"),
            item("dup", "root", name = "第一个", content = "甲"),
            item("dup", "root", name = "第二个", content = "乙"),
        )
        val rows = root.copy(replies = replies).repliesForDisplay()

        assertTrue(rows.any { it.id == "x" && it.replyToName == null })
        assertEquals(3, rows.size)
    }

    private fun item(
        id: String?,
        replyToId: String? = null,
        name: String? = id,
        replyToName: String? = null,
        content: String = "回复",
        contentFormat: String? = null,
    ) = DetailItem(
        id = id, name = name, replyToId = replyToId, replyToName = replyToName,
        avatar = null, badges = emptyList(), content = content, contentFormat = contentFormat,
        imageUrl = null, audioUrl = null, time = null, likeCount = null, replyCount = null,
        replies = emptyList(),
    )
}
