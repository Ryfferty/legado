package io.legado.app.web.mcp

import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSource
import io.legado.app.help.ConcurrentRateLimiter.Companion.concurrentRecordMap
import io.legado.app.help.config.SourceConfig
import io.legado.app.help.source.clearExploreKindsCache
import io.legado.app.model.SharedJsScope
import io.legado.app.model.jsSource.JsSourceUpsert
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject

internal object McpSourceStore {

    /**
     * Persists an already validated declarative source.
     *
     * Parsing and field validation belong to [parseDeclarative] so the MCP
     * handler can report invalid input as `INVALID_REQUEST`; failures from this
     * method (database, source config) stay real internal errors.
     */
    suspend fun saveDeclarative(source: BookSource): BookSource {
        return JsSourceUpsert.withSaveLock {
            val old = appDb.bookSourceDao.getBookSource(source.bookSourceUrl)
            if (!JsSourceUpsert.prepareForSave(source, old) && old != null) {
                return@withSaveLock old
            }

            old?.let {
                if (it.exploreUrl != source.exploreUrl) {
                    it.clearExploreKindsCache()
                }
                if (it.jsLib != source.jsLib) {
                    SharedJsScope.remove(it.jsLib)
                }
                appDb.bookSourceDao.delete(it)
                SourceConfig.removeSource(it.bookSourceUrl)
            }
            appDb.bookSourceDao.insert(source)
            concurrentRecordMap.remove(source.bookSourceUrl)
            source
        }
    }

    /**
     * Parses and validates a declarative (BookSource JSON) payload.
     *
     * Every invalid payload — oversized input, malformed JSON, a non-object
     * document, a missing name/URL or an embedded `mainJs` — throws
     * [IllegalArgumentException] so callers can map it to `INVALID_REQUEST`.
     */
    internal fun parseDeclarative(text: String): BookSource {
        require(text.toByteArray(Charsets.UTF_8).size <= JsSourceUpsert.MAX_SOURCE_BYTES) {
            "书源 JSON 不能超过 1 MiB"
        }
        val json = text.dropWhile { it.isWhitespace() || it == '\uFEFF' }
        val result = GSON.fromJsonObject<BookSource>(json)
        val error = result.exceptionOrNull()
        if (error != null) {
            throw IllegalArgumentException(error.localizedMessage ?: "书源 JSON 解析失败", error)
        }
        val source = result.getOrNull()
            ?: throw IllegalArgumentException("书源 JSON 解析失败：必须是 BookSource 对象")
        require(source.bookSourceName.isNotBlank() && source.bookSourceUrl.isNotBlank()) {
            "源名称和 URL 不能为空"
        }
        require(source.mainJs.isNullOrBlank()) {
            "带 mainJs 的书源必须使用 format=js 提交脚本原文"
        }
        source.mainJs = null
        return source
    }
}
