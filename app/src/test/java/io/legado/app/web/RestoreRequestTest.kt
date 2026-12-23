package io.legado.app.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLEncoder

/** 移植自上游 f1b17afa0（#1465），并补充 fork 的恢复模式与重启判定。 */
class RestoreRequestTest {

    @Test
    fun `parses raw json body`() {
        val payload = RestoreRequest.parse(
            """{"url":"http://nas/backup.zip","restart":true}"""
        )

        assertNotNull(payload)
        assertEquals("http://nas/backup.zip", payload!!.url)
        assertEquals(true, payload.restart)
    }

    @Test
    fun `parses form encoded postData`() {
        val json = """{"url":"http://a/b.zip"}"""
        val encoded = "postData=" + URLEncoder.encode(json, "UTF-8")

        val payload = RestoreRequest.parse(encoded)

        assertEquals("http://a/b.zip", payload?.url)
        assertNull(payload?.restart)
    }

    @Test
    fun `rejects empty or malformed bodies`() {
        assertNull(RestoreRequest.parse(null))
        assertNull(RestoreRequest.parse("   "))
        assertNull(RestoreRequest.parse("not json"))
        assertNull(RestoreRequest.parse("""{"url":""}"""))
        assertNull(RestoreRequest.parse("""{"restart":true}"""))
    }

    @Test
    fun `parses restore mode`() {
        val lan = RestoreRequest.parse("""{"url":"http://a/b.zip","mode":"lan"}""")
        val full = RestoreRequest.parse("""{"url":"http://a/b.zip","mode":"full"}""")
        val none = RestoreRequest.parse("""{"url":"http://a/b.zip"}""")

        assertEquals("lan", lan?.mode)
        assertEquals("full", full?.mode)
        assertNull(none?.mode)
    }

    @Test
    fun `restart flag accepts only explicit true values`() {
        assertTrue(RestoreRequest.isTrueFlag("1"))
        assertTrue(RestoreRequest.isTrueFlag("true"))
        assertTrue(RestoreRequest.isTrueFlag("TRUE"))
        assertFalse(RestoreRequest.isTrueFlag("0"))
        assertFalse(RestoreRequest.isTrueFlag("yes"))
        assertFalse(RestoreRequest.isTrueFlag(null))
    }

    @Test
    fun `restore mode defaults to lan and rejects unknown values`() {
        assertTrue(RestoreRequest.isLanTransfer(null))
        assertTrue(RestoreRequest.isLanTransfer(""))
        assertTrue(RestoreRequest.isLanTransfer("lan"))
        assertTrue(RestoreRequest.isLanTransfer("LAN"))
        assertFalse(RestoreRequest.isLanTransfer("full"))
        assertThrows(IllegalArgumentException::class.java) {
            RestoreRequest.isLanTransfer("everything")
        }
    }

    @Test
    fun `restart is only scheduled on request, in foreground and without a running mcp service`() {
        // 未显式要求重启：永不调度，也没有“跳过”原因
        assertNull(RestoreRequest.restartSkipReason(false, appForeground = true, mcpServiceRunning = false))
        assertNull(RestoreRequest.restartSkipReason(false, appForeground = false, mcpServiceRunning = true))
        // 显式要求 + 前台 + MCP 未运行：可以调度
        assertNull(RestoreRequest.restartSkipReason(true, appForeground = true, mcpServiceRunning = false))
        // 后台：拉不起界面
        assertEquals(
            "app_in_background",
            RestoreRequest.restartSkipReason(true, appForeground = false, mcpServiceRunning = false),
        )
        // fork 适配：MCP 在线时不结束进程（避免切断 SSE/JSON-RPC 会话与扩展包运行态）
        assertEquals(
            "mcp_service_running",
            RestoreRequest.restartSkipReason(true, appForeground = true, mcpServiceRunning = true),
        )
    }

    @Test
    fun `rollback restores the pre-restore backup with the semantics it was created with`() {
        // 完整的恢复前备份按完整备份语义回滚（Cookie、服务器设置、源/书籍变量也一并写回）
        assertFalse(RestoreRequest.rollbackUsesLan("full"))
        // 局域网恢复的恢复前备份，以及完整备份失败后回退生成的备份，不含这些数据，
        // 必须按局域网语义回滚，否则会把书籍变量等覆盖为空
        assertTrue(RestoreRequest.rollbackUsesLan("lan"))
        assertTrue(RestoreRequest.rollbackUsesLan("lan_fallback"))
        // 未知取值按更保守的局域网语义处理
        assertTrue(RestoreRequest.rollbackUsesLan("FULL"))
        assertTrue(RestoreRequest.rollbackUsesLan(""))
        assertTrue(RestoreRequest.rollbackUsesLan(null))
    }
}
