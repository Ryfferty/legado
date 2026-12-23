package io.legado.app.web.mcp

import io.legado.app.help.update.AppReleaseInfo
import io.legado.app.help.update.AppUpdateChecker
import io.legado.app.help.update.UPDATE_CHECK_TIMEOUT_MS
import io.legado.app.help.update.UpdateCheckCode
import io.legado.app.help.update.UpdateCheckOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal data class McpUpdateCurrentInfo(
    val versionName: String,
    val versionCode: Long,
)

internal data class McpUpdateCandidate(
    val versionName: String,
    val versionCode: Long?,
    val fileName: String,
    val downloadUrl: String,
    val assetUrl: String,
    val size: String,
)

internal data class McpUpdateCheckSuccess(
    val checkedAtEpochMs: Long,
    val status: String,
    val current: McpUpdateCurrentInfo,
    val candidate: McpUpdateCandidate?,
    val selectorPolicy: String,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("schemaVersion", 1)
        put("checkedAtEpochMs", checkedAtEpochMs)
        put("status", status)
        putJsonObject("current") {
            put("versionName", current.versionName)
            put("versionCode", current.versionCode)
        }
        put(
            "candidate",
            candidate?.let { item ->
                buildJsonObject {
                    put("versionName", item.versionName)
                    put(
                        "versionCode",
                        item.versionCode?.let { value -> JsonPrimitive(value) } ?: JsonNull,
                    )
                    put("fileName", item.fileName)
                    put("downloadUrl", item.downloadUrl)
                    put("assetUrl", item.assetUrl)
                    put("size", item.size)
                }
            } ?: JsonNull,
        )
        put("selectorPolicy", selectorPolicy)
    }
}

internal sealed interface McpUpdateCheckOutcome {
    data class Success(val result: McpUpdateCheckSuccess) : McpUpdateCheckOutcome
    data class Failure(val failure: McpFailure) : McpUpdateCheckOutcome
}

/**
 * Single facade behind `check_app_update`. Every candidate selection goes
 * through the shared fork update facade [AppUpdateChecker] (stable releases +
 * valid APK asset + ABI + newer version, with the common selection cache and
 * selector policy), so the MCP tool can never run a second selector.
 *
 * The tool never downloads or installs an APK and never mutates sources; the
 * check has a fixed 10 second budget ([UPDATE_CHECK_TIMEOUT_MS]).
 */
internal class McpUpdateFacade(
    private val checkNow: suspend (
        timeoutMs: Long,
        checkedAtEpochMs: Long,
    ) -> UpdateCheckOutcome = { timeoutMs, checkedAtEpochMs ->
        AppUpdateChecker.checkNow(
            timeoutMs = timeoutMs,
            checkedAtEpochMs = checkedAtEpochMs,
        )
    },
    private val currentInfo: () -> McpUpdateCurrentInfo = {
        val info = AndroidMcpDiagnosticsDefaults.appInfo()
        McpUpdateCurrentInfo(
            versionName = info.versionName,
            versionCode = info.versionCode,
        )
    },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val selectorPolicy: () -> String = { AppUpdateChecker.selectorPolicy() },
    private val timeoutMs: Long = UPDATE_CHECK_TIMEOUT_MS,
) {

    suspend fun check(): McpUpdateCheckOutcome {
        val startedAt = clock()
        val outcome = try {
            checkNow(timeoutMs, startedAt)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return McpUpdateCheckOutcome.Failure(
                McpFailure(
                    code = McpControlCodes.INTERNAL,
                    message = boundedMessage(
                        error.localizedMessage ?: "检查更新失败",
                        "检查更新失败",
                    ),
                    reason = UpdateCheckCode.UNEXPECTED_ERROR,
                ),
            )
        }
        val current = try {
            currentInfo()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return McpUpdateCheckOutcome.Failure(
                McpFailure(
                    code = McpControlCodes.INTERNAL,
                    message = boundedMessage(
                        error.localizedMessage ?: "读取当前版本信息失败",
                        "读取当前版本信息失败",
                    ),
                    reason = "CURRENT_INFO_UNAVAILABLE",
                ),
            )
        }
        val policy = runCatching { selectorPolicy() }
            .getOrElse { AppUpdateChecker.SELECTOR_POLICY }
        val safePolicy = McpDiagnosticRedaction.truncateUtf8(policy, 128).first
        return when (outcome) {
            is UpdateCheckOutcome.Available -> McpUpdateCheckOutcome.Success(
                McpUpdateCheckSuccess(
                    checkedAtEpochMs = outcome.atEpochMs,
                    status = "available",
                    current = boundedCurrent(current),
                    candidate = candidateOf(outcome.candidate),
                    selectorPolicy = safePolicy,
                ),
            )

            is UpdateCheckOutcome.Latest -> McpUpdateCheckOutcome.Success(
                McpUpdateCheckSuccess(
                    checkedAtEpochMs = outcome.atEpochMs,
                    status = "latest",
                    current = boundedCurrent(current),
                    candidate = null,
                    selectorPolicy = safePolicy,
                ),
            )

            is UpdateCheckOutcome.Failed -> McpUpdateCheckOutcome.Failure(
                McpFailure(
                    code = wireCodeFor(outcome.code),
                    message = boundedMessage(outcome.message, "检查更新失败"),
                    reason = updateReason(outcome.code),
                    guidance = guidanceFor(outcome.code),
                ),
            )
        }
    }

    private fun candidateOf(candidate: AppReleaseInfo): McpUpdateCandidate =
        McpUpdateCandidate(
            versionName = boundedText(candidate.versionName, 16384),
            versionCode = candidate.versionCode.takeIf { it > 0L },
            fileName = boundedText(candidate.name, 1024),
            downloadUrl = boundedText(candidate.downloadUrl, 16384),
            assetUrl = boundedText(candidate.assetUrl, 16384),
            size = candidate.size.coerceAtLeast(0L).toString(),
        )

    private fun boundedCurrent(current: McpUpdateCurrentInfo): McpUpdateCurrentInfo =
        current.copy(versionName = boundedText(current.versionName, 16384))

    private fun boundedText(value: String, maxBytes: Int): String =
        McpDiagnosticRedaction.truncateUtf8(value, maxBytes).first

    private fun boundedMessage(message: String, fallback: String): String {
        val safe = McpDiagnosticRedaction.redactAndTruncate(
            message.ifBlank { fallback },
            512,
        ).first
        return safe.ifBlank { fallback }
    }

    private fun updateReason(code: String): String =
        code.takeIf { it.isNotBlank() && it.length <= 128 }
            ?: UpdateCheckCode.UNEXPECTED_ERROR

    private fun wireCodeFor(code: String): String = when (code) {
        UpdateCheckCode.TIMEOUT -> McpControlCodes.TIMEOUT
        UpdateCheckCode.NO_COMPATIBLE_ABI -> McpControlCodes.UNSUPPORTED
        UpdateCheckCode.HTTP_ERROR,
        UpdateCheckCode.NETWORK_ERROR,
        UpdateCheckCode.INVALID_RESPONSE -> McpControlCodes.SERVICE_UNAVAILABLE

        else -> McpControlCodes.INTERNAL
    }

    private fun guidanceFor(code: String): String? = when (code) {
        UpdateCheckCode.NO_COMPATIBLE_ABI -> "当前设备没有兼容的安装包；可等待适配版本发布后重试"
        else -> null
    }
}
