package io.legado.app.web.mcp

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.request.ApplicationReceivePipeline
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingContext
import io.ktor.utils.io.ByteReadChannel
import io.legado.app.api.controller.BookSourceController
import io.legado.app.help.config.McpAuthSnapshot
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Keep-alive period of the `GET /mcp` event stream (Batch 9 W7 P1-01).
 *
 * The CIO engine only notices that the peer of an idle event stream went away
 * when it writes to the connection: a `GET /mcp` handler that never writes
 * stays parked after the client silently disconnected, so the stream-end
 * observer (`trackMcpSseSessionEnd`) would never release the session's event
 * subscriptions and pending import previews. The SDK heartbeat writes a
 * comment frame on every open stream; once the client is gone the write fails,
 * the stream ends and the observer releases the session. The heartbeat only
 * exists while a stream is open and never touches `McpIdleTracker`.
 */
internal val MCP_SSE_HEARTBEAT_PERIOD: Duration = 15.seconds

/**
 * MCP transport wiring.
 *
 * D-01 request-level authentication proof:
 * - The global token check keeps its exact behavior (401 when protection is
 *   on and the token is missing/wrong, pass-through when protection is off).
 *   It reads one immutable {required, token, generation} snapshot and its
 *   comparison uses that snapshot's token.
 * - Only the required=true + matched branch writes `{authenticated:true,
 *   tokenGeneration:N}` into the per-call Ktor context.
 * - A receive-pipeline transform injects that marker into `params._meta` of
 *   JSON-RPC `tools/call` requests (single or batch array) and unconditionally
 *   strips any client-supplied value of the internal key first. Requests with
 *   no body / no tools/call get no marker injected; GET/DELETE never reach the
 *   receive pipeline.
 *
 * [sseHeartbeatPeriod] is the keep-alive period of `GET /mcp` event streams
 * (see [MCP_SSE_HEARTBEAT_PERIOD]).
 */
fun Application.configureMcp(
    authSnapshotProvider: () -> McpAuthSnapshot,
    unauthorizedMessage: () -> String,
    allowedHosts: List<String>,
    allowedOrigins: List<String>,
    tokenMatcher: suspend (expected: String?, provided: String?) -> Boolean = { expected, provided ->
        BookSourceController.matchesJsSourceApiToken(expected, provided)
    },
    sseHeartbeatPeriod: Duration = MCP_SSE_HEARTBEAT_PERIOD,
    serverFactory: RoutingContext.() -> Server,
) {
    receivePipeline.intercept(ApplicationReceivePipeline.Phases.Before) { subject ->
        if (subject is ByteReadChannel) {
            val marker = context.attributes.getOrNull(McpLayer.REQUEST_AUTH_ATTRIBUTE)
            proceedWith(McpRequestBodyAuth.transform(subject, marker))
        } else {
            proceed()
        }
    }
    intercept(ApplicationCallPipeline.Plugins) {
        context.response.header(HttpHeaders.CacheControl, "no-store")
        val authSnapshot = authSnapshotProvider()
        if (
            authSnapshot.required &&
            !tokenMatcher(
                authSnapshot.token,
                context.request.header(McpAccess.TOKEN_HEADER),
            )
        ) {
            context.respondText(
                text = unauthorizedMessage(),
                status = HttpStatusCode.Unauthorized,
            )
            finish()
        } else if (authSnapshot.required) {
            context.attributes.put(
                McpLayer.REQUEST_AUTH_ATTRIBUTE,
                McpRequestAuthMarker(authSnapshot.generation),
            )
        }
    }
    mcpStreamableHttp(
        path = McpAccess.PATH,
        allowedHosts = allowedHosts,
        allowedOrigins = allowedOrigins,
        eventStore = null,
        sseHeartbeatConfig = { period = sseHeartbeatPeriod },
        block = serverFactory,
    )
}
