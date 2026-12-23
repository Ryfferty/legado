package io.legado.app.web.mcp

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotification
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

internal class RecordingSender(
    private val onSend: (suspend (Int, LoggingMessageNotification) -> Boolean)? = null,
) : McpEventSender {

    val notifications = CopyOnWriteArrayList<LoggingMessageNotification>()
    private val calls = AtomicInteger(0)

    val callCount: Int get() = calls.get()

    override suspend fun send(
        sessionId: String,
        notification: LoggingMessageNotification,
    ): Boolean {
        val index = calls.incrementAndGet()
        val custom = onSend
        if (custom != null) {
            val delivered = custom(index, notification)
            if (delivered) notifications.add(notification)
            return delivered
        }
        notifications.add(notification)
        return true
    }

    fun dataAt(index: Int): JsonObject =
        notifications[index].params.data as JsonObject

    suspend fun awaitCount(expected: Int, timeoutMs: Long = 4_000L) {
        awaitUntil(timeoutMs) { notifications.size >= expected }
    }
}

internal suspend fun awaitUntil(timeoutMs: Long = 4_000L, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (!condition()) {
        check(System.currentTimeMillis() <= deadline) {
            "condition not met within ${timeoutMs}ms"
        }
        delay(5)
    }
}

internal fun CallToolResult.codeName(): String =
    structuredContent!!["code"]!!.jsonPrimitive.content

internal fun CallToolResult.dataJson(): JsonObject =
    structuredContent!!["data"]!!.jsonObject
