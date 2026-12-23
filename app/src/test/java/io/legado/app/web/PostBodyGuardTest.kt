package io.legado.app.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 移植自上游 f1b17afa0（#1465）的 `PostBodyGuardTest`，并补充 fork 的
 * `/saveJsSource`（1 MiB）与 `/restoreBackup`（512MB）边界。
 */
class PostBodyGuardTest {

    @Test
    fun `limits depend on the route`() {
        assertEquals(32L * 1024 * 1024, PostBodyGuard.limitBytes("/saveBook"))
        assertEquals(32L * 1024 * 1024, PostBodyGuard.limitBytes("/saveBookSources"))
        assertEquals(512L * 1024 * 1024, PostBodyGuard.limitBytes("/addLocalBook"))
    }

    @Test
    fun `fork keeps the js source and restore limits in sync with their own guards`() {
        assertEquals(1024L * 1024, PostBodyGuard.limitBytes("/saveJsSource"))
        assertEquals(1024L * 1024, PostBodyGuard.JS_SOURCE_LIMIT_BYTES)
        assertEquals(
            io.legado.app.model.jsSource.JsSourceUpsert.MAX_SOURCE_BYTES.toLong(),
            PostBodyGuard.limitBytes("/saveJsSource"),
        )
        assertEquals(512L * 1024 * 1024, PostBodyGuard.limitBytes("/restoreBackup"))
    }

    @Test
    fun `non numeric content length is rejected without reading the body`() {
        var bodyRead = false

        val error = PostBodyGuard.check("/saveBook", "abc", chunked = false) {
            bodyRead = true
            1L
        }

        assertEquals("Content-Length 无效", error)
        assertFalse(bodyRead)
    }

    @Test
    fun `chunked requests are rejected`() {
        assertEquals(
            "请求不支持 Transfer-Encoding",
            PostBodyGuard.check("/saveBook", null, chunked = true) { 0L },
        )
        // 分块请求即使声明了长度也拒绝，且不读取请求体
        var bodyRead = false
        assertEquals(
            "请求不支持 Transfer-Encoding",
            PostBodyGuard.check("/saveBookSources", "10", chunked = true) {
                bodyRead = true
                0L
            },
        )
        assertFalse(bodyRead)
    }

    @Test
    fun `negative content length is rejected`() {
        assertEquals(
            "Content-Length 无效",
            PostBodyGuard.check("/saveBook", "-1", chunked = false) { 0L },
        )
    }

    @Test
    fun `over limit is rejected per route`() {
        val jsonOver = (32L * 1024 * 1024 + 1).toString()
        val bookOver = (512L * 1024 * 1024 + 1).toString()

        assertEquals(
            "请求体超过 32MB",
            PostBodyGuard.check("/saveBook", jsonOver, chunked = false) { 0L },
        )
        assertEquals(
            "请求体超过 512MB",
            PostBodyGuard.check("/addLocalBook", bookOver, chunked = false) { 0L },
        )
        assertEquals(
            "请求体超过 512MB",
            PostBodyGuard.check("/restoreBackup", bookOver, chunked = false) { 0L },
        )
        assertEquals(
            "请求体超过 1MB",
            PostBodyGuard.check(
                "/saveJsSource",
                (1024L * 1024 + 1).toString(),
                chunked = false,
            ) { 0L },
        )
    }

    @Test
    fun `limit boundaries are inclusive`() {
        assertNull(
            PostBodyGuard.check(
                "/saveBook",
                (32L * 1024 * 1024).toString(),
                chunked = false,
            ) { 0L },
        )
        assertNull(
            PostBodyGuard.check(
                "/addLocalBook",
                (512L * 1024 * 1024).toString(),
                chunked = false,
            ) { 0L },
        )
        assertNull(PostBodyGuard.check("/saveBook", "0", chunked = false) { 1L })
    }

    @Test
    fun `missing content length without body is allowed`() {
        assertNull(PostBodyGuard.check("/saveBook", null, chunked = false) { 0L })
    }

    @Test
    fun `missing content length with body is rejected`() {
        assertEquals(
            "请求必须提供 Content-Length",
            PostBodyGuard.check("/saveBook", null, chunked = false) { 1L },
        )
    }

    @Test
    fun `body size failure is rejected`() {
        assertEquals(
            "请求必须提供 Content-Length",
            PostBodyGuard.check("/saveBook", null, chunked = false) { error("boom") },
        )
    }
}
