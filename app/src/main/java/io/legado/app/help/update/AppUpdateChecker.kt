package io.legado.app.help.update

import android.os.Build
import io.legado.app.constant.AppConst
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.http.newCallResponse
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.http.text
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.io.IOException

/** Fork release list endpoint. Stable checks only ever request this URL. */
const val FORK_RELEASES_URL =
    "https://api.github.com/repos/Ryfferty/legado/releases?per_page=30"

const val UPDATE_CHECK_TIMEOUT_MS = 10_000L

/** Wire state of the most recent fork update check. */
enum class UpdateCheckState(val wireValue: String) {
    AVAILABLE("available"),
    LATEST("latest"),
    FAILED("failed")
}

/** Stable error classification for failed fork update checks. */
object UpdateCheckCode {
    const val HTTP_ERROR = "HTTP_ERROR"
    const val NETWORK_ERROR = "NETWORK_ERROR"
    const val INVALID_RESPONSE = "INVALID_RESPONSE"
    const val TIMEOUT = "TIMEOUT"
    const val NO_COMPATIBLE_ABI = "NO_COMPATIBLE_ABI"
    const val UNEXPECTED_ERROR = "UNEXPECTED_ERROR"
}

/**
 * Immutable snapshot of the most recent fork update check. Read via
 * [AppUpdateChecker.lastCheck] without touching the network. It is null until
 * a check has completed in this process.
 *
 * For [UpdateCheckState.AVAILABLE], [versionName]/[versionCode] describe the
 * selected candidate (versionCode is null when the asset exposes no positive
 * version code). For [UpdateCheckState.FAILED] with [UpdateCheckCode.NO_COMPATIBLE_ABI]
 * they describe the newest incompatible release when available; other failures
 * leave both null.
 */
data class UpdateCheckCache(
    val atEpochMs: Long,
    val state: UpdateCheckState,
    val versionName: String?,
    val versionCode: Long?,
    val code: String?
)

sealed class UpdateCheckOutcome {
    abstract val atEpochMs: Long

    data class Available(
        override val atEpochMs: Long,
        val candidate: AppReleaseInfo
    ) : UpdateCheckOutcome()

    data class Latest(
        override val atEpochMs: Long
    ) : UpdateCheckOutcome()

    data class Failed(
        override val atEpochMs: Long,
        val code: String,
        val message: String,
        val newerVersionName: String? = null,
        val newerVersionCode: Long? = null
    ) : UpdateCheckOutcome()
}

data class UpdateHttpResponse(
    val code: Int,
    val body: String
) {
    val isSuccessful: Boolean get() = code in 200..299
}

/** Installed-app facts used to evaluate a fork update check. */
data class UpdateDeviceSnapshot(
    val versionName: String,
    val versionCode: Long,
    val supportedAbis: List<String>,
    val appVariant: AppVariant = AppVariant.OFFICIAL
)

/**
 * HTTP seam for the fork release API. Production uses
 * [DefaultUpdateReleaseHttpClient] (existing OkHttp client + fixed GitHub URL).
 * Tests inject a local client that records requested paths and serves mock
 * release JSON without touching real GitHub.
 */
interface UpdateReleaseHttpClient {
    suspend fun get(url: String): UpdateHttpResponse
}

internal object DefaultUpdateReleaseHttpClient : UpdateReleaseHttpClient {
    override suspend fun get(url: String): UpdateHttpResponse {
        val requestUrl = url
        val response = okHttpClient.newCallResponse { url(requestUrl) }
        return UpdateHttpResponse(response.code, response.body.text())
    }
}

/**
 * Single fork update check facade shared by the UI entry points
 * ([AppUpdateGitHub.check] / [AppUpdate.gitHubUpdate] / CheckAppUpdate) and the
 * MCP update tools (W2-B McpUpdateFacade). Candidate selection always goes
 * through [selectUpdateReleaseResult] in AppUpdateSelector.kt.
 */
object AppUpdateChecker {

    /** Fixed semantic description of the selector policy, <= 128 characters. */
    const val SELECTOR_POLICY =
        "fork-stable:stable+apk+abi+newer;version=code-else-name;arm=nonuniv>univ;x86=univ;no-variant-filter"

    fun selectorPolicy(): String = SELECTOR_POLICY

    @Volatile
    private var lastCheckCache: UpdateCheckCache? = null

    @Volatile
    private var releaseHttpClientOverride: UpdateReleaseHttpClient? = null

    @Volatile
    private var deviceSnapshotOverride: UpdateDeviceSnapshot? = null

    /**
     * Read the last completed check snapshot without any network access.
     * Returns null when no check has completed yet.
     */
    fun lastCheck(): UpdateCheckCache? = lastCheckCache

    /**
     * Replace the fork release API transport for deterministic tests. Returns
     * the previous override (pass it back to restore production behavior).
     */
    fun setReleaseHttpClientForTesting(
        client: UpdateReleaseHttpClient?
    ): UpdateReleaseHttpClient? {
        val previous = releaseHttpClientOverride
        releaseHttpClientOverride = client
        return previous
    }

    /**
     * Replace the installed-app facts used when [checkNow] is called without
     * explicit values (for JVM tests that cannot read Android PackageManager).
     * Returns the previous override.
     */
    fun setDeviceSnapshotForTesting(
        snapshot: UpdateDeviceSnapshot?
    ): UpdateDeviceSnapshot? {
        val previous = deviceSnapshotOverride
        deviceSnapshotOverride = snapshot
        return previous
    }

    /** Clear the in-memory snapshot for test isolation. Never touches the network. */
    fun clearLastCheckForTesting() {
        lastCheckCache = null
    }

    fun check(scope: CoroutineScope): Coroutine<UpdateCheckOutcome> {
        return Coroutine.async(scope) {
            checkNow()
        }
    }

    /**
     * Run one stable fork update check, update [lastCheck] and return its
     * classified outcome. Never throws for HTTP/parse/network/timeout/no-ABI
     * failures; those become [UpdateCheckOutcome.Failed] with a stable code.
     */
    suspend fun checkNow(
        currentVersionName: String? = null,
        currentVersionCode: Long? = null,
        supportedAbis: List<String>? = null,
        appVariant: AppVariant? = null,
        timeoutMs: Long = UPDATE_CHECK_TIMEOUT_MS,
        checkedAtEpochMs: Long = System.currentTimeMillis()
    ): UpdateCheckOutcome {
        val snapshot = deviceSnapshotOverride
        val resolvedVersionName =
            currentVersionName ?: snapshot?.versionName ?: AppConst.appInfo.versionName
        val resolvedVersionCode =
            currentVersionCode ?: snapshot?.versionCode ?: AppConst.appInfo.versionCode
        val resolvedAbis =
            supportedAbis ?: snapshot?.supportedAbis ?: Build.SUPPORTED_ABIS.toList()
        val resolvedVariant =
            appVariant ?: snapshot?.appVariant ?: AppConst.appInfo.appVariant
        val outcome = try {
            withTimeout(timeoutMs) {
                val client = releaseHttpClientOverride ?: DefaultUpdateReleaseHttpClient
                val releases = fetchStableReleases(client)
                when (val selection = selectUpdateReleaseResult(
                    releases = releases,
                    appVariant = resolvedVariant,
                    currentVersionName = resolvedVersionName,
                    supportedAbis = resolvedAbis,
                    currentVersionCode = resolvedVersionCode
                )) {
                    is UpdateSelectionResult.Available -> UpdateCheckOutcome.Available(
                        atEpochMs = checkedAtEpochMs,
                        candidate = selection.release
                    )
                    is UpdateSelectionResult.NoCompatibleAbi -> UpdateCheckOutcome.Failed(
                        atEpochMs = checkedAtEpochMs,
                        code = UpdateCheckCode.NO_COMPATIBLE_ABI,
                        message = "发现新版本，但没有适用于当前设备的安装包",
                        newerVersionName = selection.newestVersionName,
                        newerVersionCode = selection.newestVersionCode.takeIf { it > 0L }
                    )
                    UpdateSelectionResult.Latest -> UpdateCheckOutcome.Latest(
                        atEpochMs = checkedAtEpochMs
                    )
                }
            }
        } catch (e: TimeoutCancellationException) {
            UpdateCheckOutcome.Failed(
                atEpochMs = checkedAtEpochMs,
                code = UpdateCheckCode.TIMEOUT,
                message = "检查更新超时"
            )
        } catch (e: UpdateCheckFailure) {
            UpdateCheckOutcome.Failed(
                atEpochMs = checkedAtEpochMs,
                code = e.code,
                message = e.message ?: "获取新版本出错"
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            UpdateCheckOutcome.Failed(
                atEpochMs = checkedAtEpochMs,
                code = UpdateCheckCode.NETWORK_ERROR,
                message = "获取新版本出错 " + (e.localizedMessage ?: "")
            )
        } catch (e: Exception) {
            UpdateCheckOutcome.Failed(
                atEpochMs = checkedAtEpochMs,
                code = UpdateCheckCode.UNEXPECTED_ERROR,
                message = "获取新版本出错 " + (e.localizedMessage ?: "")
            )
        }
        lastCheckCache = outcome.toCache()
        return outcome
    }

    private suspend fun fetchStableReleases(
        client: UpdateReleaseHttpClient
    ): List<AppReleaseInfo> {
        val response = client.get(FORK_RELEASES_URL)
        if (!response.isSuccessful) {
            throw UpdateCheckFailure(
                UpdateCheckCode.HTTP_ERROR,
                "获取新版本出错(${response.code})"
            )
        }
        if (response.body.isBlank()) {
            throw UpdateCheckFailure(UpdateCheckCode.INVALID_RESPONSE, "获取新版本出错")
        }
        val releases = GSON.fromJsonArray<GithubRelease>(response.body).getOrElse {
            throw UpdateCheckFailure(
                UpdateCheckCode.INVALID_RESPONSE,
                "获取新版本出错 " + it.localizedMessage
            )
        }
        return try {
            releases
                .filterNot { it.isPreRelease || it.draft }
                .flatMap { it.gitReleaseToAppReleaseInfo() }
                .sortedByDescending { it.createdAt }
        } catch (e: Exception) {
            throw UpdateCheckFailure(
                UpdateCheckCode.INVALID_RESPONSE,
                "获取新版本出错 " + (e.localizedMessage ?: "")
            )
        }
    }

    private fun UpdateCheckOutcome.toCache(): UpdateCheckCache = when (this) {
        is UpdateCheckOutcome.Available -> UpdateCheckCache(
            atEpochMs = atEpochMs,
            state = UpdateCheckState.AVAILABLE,
            versionName = candidate.versionName,
            versionCode = candidate.versionCode.takeIf { it > 0L },
            code = null
        )
        is UpdateCheckOutcome.Latest -> UpdateCheckCache(
            atEpochMs = atEpochMs,
            state = UpdateCheckState.LATEST,
            versionName = null,
            versionCode = null,
            code = null
        )
        is UpdateCheckOutcome.Failed -> UpdateCheckCache(
            atEpochMs = atEpochMs,
            state = UpdateCheckState.FAILED,
            versionName = newerVersionName,
            versionCode = newerVersionCode,
            code = code
        )
    }
}

private class UpdateCheckFailure(
    val code: String,
    message: String
) : Exception(message)
