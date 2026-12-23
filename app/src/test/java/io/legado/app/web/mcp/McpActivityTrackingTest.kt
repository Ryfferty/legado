package io.legado.app.web.mcp

import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class McpActivityTrackingTest {

    @Volatile
    private var nowNanos = 1_000_000_000L

    private fun tracker() = McpIdleTracker { nowNanos }

    @Test
    fun `authenticated requests refresh the idle timer while rejected requests do not`() =
        testApplication {
            val tracker = tracker()
            application { testMcpApplication(tracker) }
            tracker.reset()
            advanceMinutes(10)

            val rejected = client.request(McpAccess.PATH) {
                method = HttpMethod.Post
                header(HttpHeaders.Host, "localhost")
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                header(McpAccess.TOKEN_HEADER, "wrong")
                contentType(ContentType.Application.Json)
                setBody("not-json")
            }
            assertEquals(HttpStatusCode.Unauthorized, rejected.status)
            assertTrue(tracker.isIdleFor(ONE_MINUTE_MILLIS))

            advanceMinutes(10)
            val accepted = client.request(McpAccess.PATH) {
                method = HttpMethod.Post
                header(HttpHeaders.Host, "localhost")
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                header(McpAccess.TOKEN_HEADER, "secret")
                contentType(ContentType.Application.Json)
                setBody("not-json")
            }
            assertEquals(HttpStatusCode.BadRequest, accepted.status)
            awaitNoActiveRequests(tracker)
            assertFalse(tracker.isIdleFor(ONE_MINUTE_MILLIS))
            advanceMinutes(1)
            assertTrue(tracker.isIdleFor(ONE_MINUTE_MILLIS))
        }

    @Test
    fun `tracked request stays active until the handler returns`() = testApplication {
        val tracker = tracker()
        val activeDuringHandler = AtomicBoolean(false)
        val idleDuringHandler = AtomicBoolean(true)
        application {
            trackMcpActivity(tracker)
            routing {
                post("/probe") {
                    advanceMinutes(120)
                    activeDuringHandler.set(tracker.hasActiveRequests())
                    idleDuringHandler.set(tracker.isIdleFor(ONE_MINUTE_MILLIS))
                    call.respondText("ok")
                }
            }
        }
        tracker.reset()

        val response = client.request("/probe") {
            method = HttpMethod.Post
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(activeDuringHandler.get())
        assertFalse(idleDuringHandler.get())
        awaitNoActiveRequests(tracker)
        assertFalse(tracker.isIdleFor(ONE_MINUTE_MILLIS))
        advanceMinutes(1)
        assertTrue(tracker.isIdleFor(ONE_MINUTE_MILLIS))
    }

    @Test
    fun `GET stream refreshes activity without counting as active work`() = testApplication {
        val tracker = tracker()
        val activeDuringHandler = AtomicBoolean(true)
        val idleDuringHandler = AtomicBoolean(true)
        application {
            trackMcpActivity(tracker)
            routing {
                get("/stream") {
                    advanceMinutes(1)
                    activeDuringHandler.set(tracker.hasActiveRequests())
                    idleDuringHandler.set(tracker.isIdleFor(THIRTY_MINUTES_MILLIS))
                    call.respondText("ok")
                }
            }
        }
        tracker.reset()
        advanceMinutes(29)

        val response = client.request("/stream") {
            method = HttpMethod.Get
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertFalse(activeDuringHandler.get())
        assertFalse(idleDuringHandler.get())
        advanceMinutes(30)
        assertTrue(tracker.isIdleFor(THIRTY_MINUTES_MILLIS))
    }

    private fun Application.testMcpApplication(tracker: McpIdleTracker) {
        configureMcp(
            authSnapshotProvider = {
                io.legado.app.help.config.McpAuthSnapshot(
                    required = true,
                    token = "secret",
                    generation = 1L,
                )
            },
            unauthorizedMessage = { "unauthorized" },
            allowedHosts = listOf("localhost"),
            allowedOrigins = listOf("http://localhost"),
        ) {
            Server(
                serverInfo = Implementation(name = "test", version = "1"),
                options = ServerOptions(capabilities = ServerCapabilities()),
            )
        }
        trackMcpActivity(tracker)
    }

    private suspend fun awaitNoActiveRequests(tracker: McpIdleTracker) {
        withTimeout(5_000L) {
            while (tracker.hasActiveRequests()) {
                delay(10L)
            }
        }
    }

    private fun advanceMinutes(minutes: Int) {
        nowNanos += minutes * NANOS_PER_MINUTE
    }

    companion object {
        private const val ONE_MINUTE_MILLIS = 60L * 1_000
        private const val THIRTY_MINUTES_MILLIS = 30L * 60 * 1_000
        private const val NANOS_PER_MINUTE = 60L * 1_000_000_000L
    }
}