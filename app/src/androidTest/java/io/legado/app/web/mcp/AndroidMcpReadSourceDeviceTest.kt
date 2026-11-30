package io.legado.app.web.mcp

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * Device coverage for the production [AndroidMcpReadSource] wiring: when a
 * local book file and its chapter cache file are both absent, the read must
 * report a cache miss instead of falling back to LocalBook, which may restore
 * the file from WebDAV or extract it from an archive.
 */
@RunWith(AndroidJUnit4::class)
class AndroidMcpReadSourceDeviceTest {

    @Test
    fun cachedContentReturnsNullWhenLocalFileAndCacheAreMissing() {
        val book = Book(
            bookUrl = "file:///legado-mcp-cache-miss/${UUID.randomUUID()}.txt",
            name = "缓存未命中${UUID.randomUUID()}",
            author = "test",
            origin = BookType.localTag,
            originName = "missing.txt",
            type = BookType.text or BookType.local,
        )
        val chapter = BookChapter(
            bookUrl = book.bookUrl,
            index = 0,
            title = "第一章",
        )

        assertNull(AndroidMcpReadSource().cachedContent(book, chapter))
    }
}
