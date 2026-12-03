package io.legado.app.help.pack

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 管理页网络/粘贴/扫码三个文本入口的分流单测。
 *
 * 直接断言 [PackImportInput.parse] 的分类结果，不依赖 Android 运行时：
 * * 纯 URL 与三种深链 scheme 都交给受限下载器，深链的 `sha256` 透传；
 * * `content://`/`file://` 直接走既有本地导入管线；
 * * 空文本、缺 `src`、非扩展包路径/协议显式判为无效，不静默回落。
 */
class PackImportInputTest {

    @Test
    fun `plain https url becomes a download without declared hash`() {
        assertEquals(
            PackImportInput.Download("https://example.com/demo.pack.zip", null),
            PackImportInput.parse("  https://example.com/demo.pack.zip  "),
        )
    }

    @Test
    fun `scheme matching is case insensitive and http is left to the downloader policy`() {
        assertEquals(
            PackImportInput.Download("HTTP://127.0.0.1:8080/pack.zip", null),
            PackImportInput.parse("HTTP://127.0.0.1:8080/pack.zip"),
        )
    }

    @Test
    fun `content and file uris go straight to the local import pipeline`() {
        assertEquals(
            PackImportInput.LocalUri("content://com.example.provider/demo.pack"),
            PackImportInput.parse(" content://com.example.provider/demo.pack "),
        )
        assertEquals(
            PackImportInput.LocalUri("file:///sdcard/Download/demo.zip"),
            PackImportInput.parse("file:///sdcard/Download/demo.zip"),
        )
    }

    @Test
    fun `legado deep link decodes src and forwards sha256`() {
        assertEquals(
            PackImportInput.Download("https://example.com/demo.zip", "ABCDEF0123"),
            PackImportInput.parse(
                "legado://import/pack" +
                    "?src=https%3A%2F%2Fexample.com%2Fdemo.zip&sha256=ABCDEF0123"
            ),
        )
    }

    @Test
    fun `fork and yuedu schemes use the same pack link rules`() {
        assertEquals(
            PackImportInput.Download("https://example.com/demo.pack.zip", null),
            PackImportInput.parse(
                "legado-ryz://import/pack?src=https://example.com/demo.pack.zip"
            ),
        )
        assertEquals(
            PackImportInput.Download("https://example.com/demo.zip", "ff00"),
            PackImportInput.parse(
                "yuedu://import/pack?src=https%3A%2F%2Fexample.com%2Fdemo.zip&sha256=ff00"
            ),
        )
    }

    @Test
    fun `deep link src may be a local content uri`() {
        assertEquals(
            PackImportInput.LocalUri("content://com.example.provider/demo.pack"),
            PackImportInput.parse(
                "legado-ryz://import/pack?src=content%3A%2F%2Fcom.example.provider%2Fdemo.pack"
            ),
        )
    }

    @Test
    fun `blank sha256 parameter is treated as absent`() {
        assertEquals(
            PackImportInput.Download("https://example.com/demo.zip", null),
            PackImportInput.parse(
                "legado://import/pack?src=https%3A%2F%2Fexample.com%2Fdemo.zip&sha256="
            ),
        )
    }

    @Test
    fun `duplicate src keeps the first value like uri getQueryParameter`() {
        assertEquals(
            PackImportInput.Download("https://a.example/x.zip", null),
            PackImportInput.parse(
                "legado://import/pack" +
                    "?src=https%3A%2F%2Fa.example%2Fx.zip" +
                    "&src=https%3A%2F%2Fb.example%2Fy.zip"
            ),
        )
    }

    @Test
    fun `blank input is reported as empty`() {
        assertEquals(
            PackImportInput.Invalid(PackImportInput.Reason.EMPTY),
            PackImportInput.parse("   \n\t "),
        )
    }

    @Test
    fun `pack link without src is reported explicitly`() {
        assertEquals(
            PackImportInput.Invalid(PackImportInput.Reason.MISSING_SRC),
            PackImportInput.parse("legado://import/pack?sha256=ff00"),
        )
        assertEquals(
            PackImportInput.Invalid(PackImportInput.Reason.MISSING_SRC),
            PackImportInput.parse("legado://import/pack?src=%20%20"),
        )
    }

    @Test
    fun `deep link to another import path is not a pack source`() {
        assertEquals(
            PackImportInput.Invalid(PackImportInput.Reason.UNSUPPORTED_LINK),
            PackImportInput.parse(
                "legado://import/bookSource?src=https%3A%2F%2Fexample.com%2Fbook.json"
            ),
        )
    }

    @Test
    fun `deep link src with an unsupported scheme is rejected`() {
        assertEquals(
            PackImportInput.Invalid(PackImportInput.Reason.UNSUPPORTED_LINK),
            PackImportInput.parse(
                "legado://import/pack?src=ftp%3A%2F%2Fexample.com%2Fdemo.zip"
            ),
        )
    }

    @Test
    fun `other schemes are not pack sources`() {
        assertEquals(
            PackImportInput.Invalid(PackImportInput.Reason.UNSUPPORTED_LINK),
            PackImportInput.parse("ftp://example.com/demo.zip"),
        )
        assertEquals(
            PackImportInput.Invalid(PackImportInput.Reason.UNSUPPORTED_LINK),
            PackImportInput.parse("docker://example.com/demo.zip"),
        )
    }

    @Test
    fun `overlong pasted text is rejected before parsing`() {
        val text = "https://example.com/" + "a".repeat(20_000)
        assertEquals(
            PackImportInput.Invalid(PackImportInput.Reason.UNSUPPORTED_LINK),
            PackImportInput.parse(text),
        )
    }
}