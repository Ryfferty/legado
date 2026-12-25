package io.legado.app.ui.book.read

import io.legado.app.model.analyzeRule.ReviewRuleParser.DetailItem

/**
 * 按书源提供的 replyToId 把同一条主评论下已加载的回复排列成回复链（上游 #1494）。
 *
 * 只在弹窗显示时解析：不改写用于分页计数与去重的扁平 replies 列表；
 * 书源自带的 replyToName 优先，缺省时才按目标 id 补全昵称。
 */
internal fun DetailItem.repliesForDisplay(): List<DetailItem> {
    if (replies.none { it.replyToId != null }) return replies

    val rootId = id?.trim()
    val byId = HashMap<String, Int?>()
    replies.forEachIndexed { index, reply ->
        val replyId = reply.id?.trim()?.takeIf { it.isNotEmpty() } ?: return@forEachIndexed
        byId[replyId] = if (replyId in byId) null else index
    }

    // Push siblings in reverse so the iterative depth-first walk preserves their source order.
    val pending = ArrayDeque<Int>()
    val children = HashMap<Int, MutableList<Int>>()
    for (index in replies.indices.reversed()) {
        val target = replies[index].replyToId
        val parent = if (target == null || target == rootId) null else byId[target]
        if (parent == null) {
            pending.addLast(index)
        } else {
            children.getOrPut(parent) { ArrayList() }.add(index)
        }
    }

    val result = ArrayList<DetailItem>(replies.size)
    val visited = BooleanArray(replies.size)
    while (pending.isNotEmpty()) {
        val index = pending.removeLast()
        visited[index] = true
        val reply = replies[index]
        val targetName = when (val target = reply.replyToId) {
            null -> null
            rootId -> name
            else -> byId[target]?.let { replies[it].name }
        }
        result.add(
            if (reply.replyToName == null && !targetName.isNullOrBlank()) {
                // copy() 保留 fork 的 contentFormat（已净化 HTML 标记），只补全回复目标昵称。
                reply.copy(replyToName = targetName)
            } else reply
        )
        children[index]?.let { pending.addAll(it) }
    }

    // A cycle has no reachable root. Keep its rows visible without inferring any target names.
    replies.forEachIndexed { index, reply -> if (!visited[index]) result.add(reply) }
    return result
}

/**
 * 评论内容展开/收起状态键里标识回复目标的片段（fork P6-04 配套）。
 *
 * 书源提供 replyToId 时按 id 标识目标：按 id 补全的 replyToName 可能随着后续分页加载到
 * 目标评论而变化，不能让已展开的内容因此丢失展开状态。没有 replyToId 的旧回复以及主评论
 * 沿用原有的 replyToName 片段，既有键不变。
 */
internal fun replyTargetStateKey(isReply: Boolean, replyToId: String?, replyToName: String?): String {
    val target = replyToId?.trim().orEmpty()
    return if (isReply && target.isNotEmpty()) {
        "|replyToId:$target"
    } else {
        "|replyTo:${replyToName.orEmpty()}"
    }
}
