package io.legado.app.web.mcp

import io.legado.app.help.pack.PackHost
import io.legado.app.help.pack.PackImportDownloader
import io.legado.app.help.pack.PackJson
import io.legado.pack.api.ComponentKind
import io.legado.pack.api.ImportPreview
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackId
import io.legado.pack.api.PackImportHint
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackState
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.ByteString.Companion.decodeBase64
import splitties.init.appCtx
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale

/**
 * Three-step MCP import control tools (方案 §3.5 导入三工具与导入管理器):
 * `pack_import_prepare`, `pack_import_commit`, `pack_import_discard`.
 *
 * All three are CONTROL-layer tools: the unified [McpToolRegistry] applies the
 * central `CONTROL_LAYER_LOCKED` gate before any handler body runs. This class
 * only implements strict argument validation, preview bookkeeping, confirmation
 * matching and adapters; it never verifies tokens itself and never downcasts
 * the host manager delegate.
 *
 * Security boundaries:
 * * prepare never executes package code, never registers and never grants:
 *   it only downloads (through the existing restricted [PackImportDownloader],
 *   never the global HTTP client), decodes small inline bytes (≤1 MiB) or
 *   stages/validates through [PackManager.prepareImport];
 * * commit requires explicit hash matching and per-risk confirmations, builds
 *   a [PackGrant] without any default write-tool grant, and commits through
 *   the host manager facade (production [PackHost.manager] -> HostPackManager);
 * * discard only removes staging belonging to this preview's token via
 *   [PackManager.discardImport]; it never deletes installed revisions;
 * * the raw [ImportPreview] (whose `toString()` contains the prepare token) is
 *   retained only inside [McpImportPreviewStore]; responses are built from an
 *   explicit projection and never serialize it.
 */
internal class McpPackImportTools(
    private val managerProvider: () -> PackManager = { PackHost.manager },
    private val store: McpImportPreviewStore = McpImportPreviewStore(),
    private val cacheDirProvider: () -> File = {
        File(appCtx.cacheDir, PackImportDownloader.CACHE_DIR_NAME)
    },
    private val downloaderFactory: (File, Boolean) -> PackImportDownloader = { cacheDir, allowLan ->
        PackImportDownloader(cacheDir = cacheDir, allowLanDevelopment = allowLan)
    },
    /**
     * Lazy disconnect witness for pending previews. Production wiring (W3-A)
     * should pass `{ sessionId -> server.sessions.containsKey(sessionId) }`;
     * the default keeps sessions alive and relies on TTL/discard/commit.
     */
    private val sessionPresent: (String) -> Boolean = { true },
) {

    private val prepareAnnotations = ToolAnnotations(
        readOnlyHint = false,
        destructiveHint = false,
        idempotentHint = false,
        openWorldHint = true,
    )
    private val commitAnnotations = ToolAnnotations(
        readOnlyHint = false,
        destructiveHint = true,
        idempotentHint = false,
        openWorldHint = false,
    )
    private val discardAnnotations = ToolAnnotations(
        readOnlyHint = false,
        destructiveHint = false,
        idempotentHint = true,
        openWorldHint = false,
    )

    fun register(registry: McpToolRegistry) {
        registry.registerHostAll(
            listOf(
                McpToolDescriptor(
                    name = TOOL_PREPARE,
                    description = "三步式导入第 1 步：准备预览。URL 来源经受限下载器获取（公网 HTTPS，" +
                        "局域网开发用途须显式确认），bytes 来源仅支持 ≤1 MiB 小包；只暂存校验，" +
                        "不执行包代码、不注册、不授权。",
                    inputSchema = prepareSchema(),
                    toolAnnotations = prepareAnnotations,
                    owner = McpToolOwner.HOST,
                    policy = McpLayerPolicy.CONTROL,
                ) { request ->
                    prepareResult(this.sessionId, request.arguments)
                },
                McpToolDescriptor(
                    name = TOOL_COMMIT,
                    description = "三步式导入第 2 步：按预览哈希与逐项风险确认提交导入。必须匹配同会话未过期预览的 " +
                        "contentSha256/permissionHash；DEX/native 信任、open 网络、升级风险分别显式确认；" +
                        "默认不授权任何写工具；提交只登记元数据，不执行包代码。",
                    inputSchema = commitSchema(),
                    toolAnnotations = commitAnnotations,
                    owner = McpToolOwner.HOST,
                    policy = McpLayerPolicy.CONTROL,
                ) { request ->
                    commitResult(this.sessionId, request.arguments)
                },
                McpToolDescriptor(
                    name = TOOL_DISCARD,
                    description = "三步式导入第 3 步：丢弃未提交的导入预览并清理其暂存。仅可操作本会话预览；" +
                        "重复丢弃返回 discarded=false；他人或过期预览统一 IMPORT_PREVIEW_EXPIRED；" +
                        "不删除任何已安装扩展包。",
                    inputSchema = discardSchema(),
                    toolAnnotations = discardAnnotations,
                    owner = McpToolOwner.HOST,
                    policy = McpLayerPolicy.CONTROL,
                ) { request ->
                    discardResult(this.sessionId, request.arguments)
                },
            )
        )
    }

    // ------------------------------------------------------------------
    // Tool entry points
    // ------------------------------------------------------------------

    internal suspend fun prepareResult(sessionId: String, args: JsonObject?): CallToolResult =
        runTool {
            val request = parsePrepareRequest(args)
            val manager = resolveManager()
            purgeStalePreviews(manager, exceptPreviewId = null)
            when (val capacity = store.checkCapacity(sessionId)) {
                is McpImportCapacityResult.Rejected -> limitFailure(capacity.reason)
                McpImportCapacityResult.Available -> when (request) {
                    is PrepareRequest.Bytes -> prepareBytes(manager, sessionId, request)
                    is PrepareRequest.Url -> prepareFromUrl(manager, sessionId, request)
                }
            }
        }

    internal suspend fun commitResult(sessionId: String, args: JsonObject?): CallToolResult =
        runTool {
            val request = parseCommitRequest(args)
            val manager = resolveManager()
            purgeStalePreviews(manager, exceptPreviewId = request.previewId)
            val peeked = store.peekForCommit(sessionId, request.previewId, store.now())
            val entry = when (peeked) {
                is McpImportTakeResult.Taken -> peeked.entry
                is McpImportTakeResult.Expired -> {
                    cleanupStagingQuietly(manager, peeked.entry)
                    return@runTool previewExpiredFailure("导入预览已过期，请重新 prepare")
                }
                is McpImportTakeResult.ForeignActive ->
                    return@runTool previewExpiredFailure("导入预览不存在或已过期")
                McpImportTakeResult.AlreadyDiscarded ->
                    return@runTool previewExpiredFailure("导入预览已被消费")
                McpImportTakeResult.NotFound ->
                    return@runTool previewExpiredFailure("导入预览不存在或已过期")
            }
            validateCommitAgainstPreview(request, entry)?.let { return@runTool it }
            // Default: never grant write tools. Only entries the caller
            // explicitly set to true enter the grant (same as PackGrantPolicy),
            // so unlisted/false write tools stay ungranted.
            val grant = PackGrant(
                permissionHash = entry.permissionHash,
                networkOpenApproved = request.networkOpenApproved,
                toolPermissions = request.toolPermissions.filterValues { it },
                routePermissions = request.routePermissions.filterValues { it },
            )
            val claimed = when (val result = store.claimForCommit(sessionId, request.previewId, store.now())) {
                is McpImportTakeResult.Taken -> result.entry
                is McpImportTakeResult.Expired -> {
                    cleanupStagingQuietly(manager, result.entry)
                    return@runTool previewExpiredFailure("导入预览已过期，请重新 prepare")
                }
                is McpImportTakeResult.ForeignActive ->
                    return@runTool previewExpiredFailure("导入预览不存在或已过期")
                McpImportTakeResult.AlreadyDiscarded ->
                    return@runTool previewExpiredFailure("导入预览已被消费")
                McpImportTakeResult.NotFound ->
                    return@runTool previewExpiredFailure("导入预览不存在或已过期")
            }
            // The preview is atomically consumed at claim time; any failure or
            // cancellation from the host commit therefore releases it without a
            // leak (commit 结束即释放). Host failures keep the previous install
            // untouched (DefaultPackManager rollback + epoch/base checks), and
            // any host preview token left behind by a rejection path is
            // discarded so its staging cannot leak.
            val info = try {
                withContext(Dispatchers.IO) {
                    manager.commitImport(claimed.previewToken, grant)
                }
            } catch (cancelled: CancellationException) {
                cleanupAfterFailedCommit(manager, claimed)
                throw cancelled
            } catch (failure: PackException) {
                cleanupAfterFailedCommit(manager, claimed)
                return@runTool packFailure(failure.diagnostic)
            } catch (error: Exception) {
                cleanupAfterFailedCommit(manager, claimed)
                return@runTool internalFailure("扩展包导入提交失败")
            }
            PackMcpJson.success(
                buildJsonObject {
                    put("schemaVersion", 1)
                    put("info", PackJson.info(info))
                    put("enabled", info.state != PackState.DISABLED)
                    put("contentSha256", claimed.contentSha256)
                }
            )
        }

    internal suspend fun discardResult(sessionId: String, args: JsonObject?): CallToolResult =
        runTool {
            val previewId = parseDiscardRequest(args)
            val manager = resolveManager()
            purgeStalePreviews(manager, exceptPreviewId = previewId)
            when (val result = store.takeForDiscard(sessionId, previewId, store.now())) {
                is McpImportTakeResult.Taken -> {
                    val cleanupError = cleanupEntry(manager, result.entry)
                    if (cleanupError != null) {
                        cleanupFailure("丢弃预览时清理暂存失败；已安装的扩展包未被删除")
                    } else {
                        PackMcpJson.success(discardData(previewId, discarded = true))
                    }
                }
                is McpImportTakeResult.Expired -> {
                    val sameSession = result.entry.sessionId == sessionId
                    val cleanupError = cleanupEntry(manager, result.entry)
                    if (cleanupError != null && sameSession) {
                        cleanupFailure("预览已过期且清理暂存失败；已安装的扩展包未被删除")
                    } else {
                        previewExpiredFailure("导入预览已过期，请重新 prepare")
                    }
                }
                is McpImportTakeResult.ForeignActive ->
                    previewExpiredFailure("导入预览不存在或已过期")
                McpImportTakeResult.AlreadyDiscarded ->
                    PackMcpJson.success(discardData(previewId, discarded = false))
                McpImportTakeResult.NotFound ->
                    previewExpiredFailure("导入预览不存在或已过期")
            }
        }

    /**
     * Explicit session-release hook (SSE/session disconnect or server close):
     * pending previews are discarded and staging cleanup failures are recorded
     * as red cards. Never throws for cleanup failures.
     *
     * Equivalent to [cleanupDetached] of [detachSession]; the shared runtime
     * lifecycle (Batch 9 W7 P1-01) calls the two halves separately so that the
     * store is emptied synchronously while the host staging cleanup runs later
     * on the snapshot taken at that moment.
     */
    suspend fun releaseSession(sessionId: String) {
        cleanupDetached(detachSession(sessionId))
    }

    /**
     * Synchronous half of a session release: removes every active preview and
     * same-session tombstone of [sessionId] from the store and returns exactly
     * those entries. The returned list is a snapshot: a preview prepared for
     * the same session after this call is not part of it, so a cleanup of the
     * returned entries can never discard a newer preview of the session
     * (Batch 9 W7 P1-01). Does not touch host staging and never suspends.
     */
    fun detachSession(sessionId: String): List<McpImportPreviewEntry> =
        store.releaseSession(sessionId)

    /**
     * Asynchronous half of a session release: runs the host staging cleanup for
     * the entries of a [detachSession] snapshot and records a red card for
     * every entry whose staging could not be discarded. Never throws for
     * cleanup failures; only propagates cancellation of the caller.
     */
    suspend fun cleanupDetached(entries: List<McpImportPreviewEntry>) {
        if (entries.isEmpty()) return
        val manager = try {
            resolveManager()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        entries.forEach { entry ->
            if (manager != null) {
                cleanupStagingQuietly(manager, entry)
            } else {
                store.recordCleanupFailure(
                    previewId = entry.previewId,
                    message = "清理暂存失败: manager unavailable",
                    atEpochMs = store.now(),
                )
            }
        }
    }

    // ------------------------------------------------------------------
    // prepare
    // ------------------------------------------------------------------

    private suspend fun prepareBytes(
        manager: PackManager,
        sessionId: String,
        request: PrepareRequest.Bytes,
    ): CallToolResult {
        val bytes = decodeBase64(request.base64)
        val download = McpImportDownloadSummary(
            initialHost = null,
            finalHost = null,
            bytes = bytes.size.toLong(),
            sha256 = sha256Hex(bytes),
        )
        val preview = ByteArrayInputStream(bytes).use { input ->
            withContext(Dispatchers.IO) {
                manager.prepareImport(input, PackImportHint(fileName = request.fileName))
            }
        }
        return completePreparedPreview(
            manager = manager,
            sessionId = sessionId,
            preview = preview,
            download = download,
            lanDevelopmentUsed = false,
        )
    }

    private suspend fun prepareFromUrl(
        manager: PackManager,
        sessionId: String,
        request: PrepareRequest.Url,
    ): CallToolResult {
        val cacheDir = cacheDirProvider()
        val downloader = downloaderFactory(cacheDir, request.allowLanDevelopment)
        val result = withContext(Dispatchers.IO) {
            downloader.download(request.url, expectedSha256 = request.sha256)
        }
        val download = McpImportDownloadSummary(
            initialHost = hostOf(result.sourceUrl),
            finalHost = hostOf(result.finalUrl),
            bytes = result.sizeBytes,
            sha256 = result.sha256,
        )
        var preview: ImportPreview? = null
        var prepareError: Exception? = null
        try {
            preview = FileInputStream(result.file).use { input ->
                withContext(Dispatchers.IO) {
                    manager.prepareImport(input, PackImportHint(fileName = result.suggestedFileName))
                }
            }
        } catch (cancelled: CancellationException) {
            val cleanupError = deleteDownloadCacheFile(result.file, cacheDir)
            if (cleanupError != null) {
                store.recordCleanupFailure(
                    previewId = "download-cache",
                    message = "清理下载缓存失败: ${cleanupError.javaClass.simpleName}",
                    atEpochMs = store.now(),
                )
            }
            throw cancelled
        } catch (error: Exception) {
            prepareError = error
        }
        // Always delete the downloader-managed cache copy after prepareImport
        // ends (success, failure or cancellation); only the managed file in
        // this operation's cache directory is ever touched.
        val cleanupError = deleteDownloadCacheFile(result.file, cacheDir)
        if (cleanupError != null) {
            store.recordCleanupFailure(
                previewId = "download-cache",
                message = "清理下载缓存失败: ${cleanupError.javaClass.simpleName}",
                atEpochMs = store.now(),
            )
        }
        val prepared = preview
        if (prepareError != null) {
            return prepareExceptionFailure(prepareError)
        }
        if (prepared == null) {
            return internalFailure("扩展包预览暂存失败")
        }
        if (cleanupError != null) {
            cleanupStagingQuietly(manager, "download-cache", prepared.token)
            return cleanupFailure("下载完成后清理下载缓存失败；已安装的扩展包未受影响")
        }
        return completePreparedPreview(
            manager = manager,
            sessionId = sessionId,
            preview = prepared,
            download = download,
            lanDevelopmentUsed = request.allowLanDevelopment,
        )
    }

    private suspend fun completePreparedPreview(
        manager: PackManager,
        sessionId: String,
        preview: ImportPreview,
        download: McpImportDownloadSummary,
        lanDevelopmentUsed: Boolean,
    ): CallToolResult {
        try {
            val manifest = preview.manifest
            val packId = PackId.parse(manifest.id.value)
            if (packId == null) {
                cleanupStagingQuietly(manager, "prepare", preview.token)
                return internalFailure("扩展包清单 id 非法")
            }
            val oldInfo = withContext(Dispatchers.IO) { manager.info(packId) }
            val requirements = McpImportRequirements(
                trustConfirmation = manifest.components.any {
                    it.kind == ComponentKind.DEX || it.kind == ComponentKind.NATIVE
                },
                networkOpenApproval = manifest.permissions.requiresOpenNetworkApproval,
                upgradeConfirmation = oldInfo != null,
            )
            val enabledOnCommit = oldInfo?.let { it.state != PackState.DISABLED } ?: true
            val now = store.now()
            val entry = McpImportPreviewEntry(
                previewId = store.newPreviewId(),
                sessionId = sessionId,
                importPreview = preview,
                download = download,
                oldPackRef = oldInfo?.ref,
                enabledOnCommit = enabledOnCommit,
                requirements = requirements,
                risks = buildRisks(
                    manifest = manifest,
                    upgrade = oldInfo != null,
                    lanDevelopmentUsed = lanDevelopmentUsed,
                ),
                createdAtEpochMs = now,
                expiresAtEpochMs = now + store.ttlMs,
            )
            val data = buildPrepareData(entry)
            return when (val added = store.add(entry)) {
                McpImportCapacityResult.Available -> mcpSuccessResult(data)
                is McpImportCapacityResult.Rejected -> {
                    cleanupStagingQuietly(manager, entry.previewId, preview.token)
                    limitFailure(added.reason)
                }
            }
        } catch (cancelled: CancellationException) {
            cleanupStagingQuietly(manager, "prepare", preview.token)
            throw cancelled
        } catch (error: Exception) {
            cleanupStagingQuietly(manager, "prepare", preview.token)
            throw error
        }
    }

    private fun buildPrepareData(entry: McpImportPreviewEntry): JsonObject {
        val manifest = entry.manifest
        return buildJsonObject {
            put("schemaVersion", 1)
            put("previewId", entry.previewId)
            put("expiresAtEpochMs", entry.expiresAtEpochMs)
            put("pack", entry.oldPackRef?.let(::packRefJson) ?: JsonNull)
            putJsonObject("manifest") {
                put("id", manifest.id.value)
                put("name", manifest.name)
                put("versionName", manifest.version)
                put("versionCode", manifest.versionCode)
                putJsonArray("components") {
                    manifest.components.forEach { component ->
                        add(
                            buildJsonObject {
                                put("id", component.id)
                                put("kind", component.kind.wire)
                            }
                        )
                    }
                }
                putJsonArray("commands") {
                    manifest.commands.forEach { command ->
                        add(
                            buildJsonObject {
                                put("name", command.name)
                                put("component", command.componentId)
                                put("sourceExported", command.sourceExported)
                            }
                        )
                    }
                }
            }
            putJsonObject("download") {
                put("initialHost", entry.download.initialHost?.let { JsonPrimitive(it) } ?: JsonNull)
                put("finalHost", entry.download.finalHost?.let { JsonPrimitive(it) } ?: JsonNull)
                put("bytes", entry.download.bytes.toString())
                put("sha256", entry.download.sha256)
            }
            put("contentSha256", entry.contentSha256)
            put("permissionHash", entry.permissionHash)
            putJsonObject("permissions") {
                putJsonArray("capabilities") {
                    manifest.capabilities.map { it.name }.sorted().forEach { add(JsonPrimitive(it)) }
                }
                put("network", manifest.network.canonical())
                putJsonArray("tools") {
                    manifest.mcpTools.forEach { tool ->
                        add(
                            buildJsonObject {
                                put("name", tool.name)
                                put("isWrite", tool.isWrite)
                            }
                        )
                    }
                }
                putJsonArray("routes") {
                    manifest.apiRoutes.forEach { route -> add(JsonPrimitive(route.name)) }
                }
            }
            putJsonArray("risks") {
                entry.risks.forEach { add(JsonPrimitive(it)) }
            }
            putJsonObject("requires") {
                put("trustConfirmation", entry.requirements.trustConfirmation)
                put("networkOpenApproval", entry.requirements.networkOpenApproval)
                put("upgradeConfirmation", entry.requirements.upgradeConfirmation)
            }
            put("enabledOnCommit", entry.enabledOnCommit)
        }
    }

    private fun buildRisks(
        manifest: PackManifest,
        upgrade: Boolean,
        lanDevelopmentUsed: Boolean,
    ): List<String> = buildList {
        if (manifest.components.any { it.kind == ComponentKind.DEX }) {
            add("包含 DEX 组件：DEX 为进程内可信代码，不具备 JS 沙箱隔离，提交前必须显式确认信任")
        }
        if (manifest.components.any { it.kind == ComponentKind.NATIVE }) {
            add("包含 native 组件：native 为进程内可信代码，可直接加载本机二进制，提交前必须显式确认信任")
        }
        if (manifest.permissions.requiresOpenNetworkApproval) {
            add("网络模式为 open：扩展包可访问任意主机，提交前必须显式批准")
        }
        if (upgrade) {
            add("将升级已安装扩展包：提交后替换当前版本并推进安装 epoch")
        }
        if (manifest.mcpTools.any { it.isWrite }) {
            add("声明了 MCP 写工具：默认不授权任何写工具，需在 commit 的 toolPermissions 中显式勾选")
        }
        if (lanDevelopmentUsed) {
            add("已启用局域网开发用途：本次下载允许明文 HTTP 或私网/回环目标")
        }
    }

    // ------------------------------------------------------------------
    // commit validation
    // ------------------------------------------------------------------

    private fun validateCommitAgainstPreview(
        request: CommitRequest,
        entry: McpImportPreviewEntry,
    ): CallToolResult? {
        if (request.contentSha256 != entry.contentSha256) {
            return mismatchFailure(
                message = "contentSha256 与预览不一致",
                reason = "IMPORT_CONTENT_MISMATCH",
                guidance = "请使用 pack_import_prepare 返回的 contentSha256 原值重试",
            )
        }
        if (request.permissionHash != entry.permissionHash) {
            return mismatchFailure(
                message = "permissionHash 与预览不一致",
                reason = "IMPORT_PERMISSION_MISMATCH",
                guidance = "请使用 pack_import_prepare 返回的 permissionHash 原值重试",
            )
        }
        val manifest = entry.manifest
        val declaredTools = manifest.mcpTools.map { it.name }.toSet()
        val unknownTools = request.toolPermissions.keys.filter { it !in declaredTools }.sorted()
        if (unknownTools.isNotEmpty()) {
            return mismatchFailure(
                message = "toolPermissions 包含预览未声明的工具: ${unknownTools.joinToString(",")}",
                reason = "IMPORT_TOOL_SELECTION_MISMATCH",
                guidance = "仅可对预览 permissions.tools 中声明的工具名设置布尔授权",
            )
        }
        val declaredRoutes = manifest.apiRoutes.map { it.name }.toSet()
        val unknownRoutes = request.routePermissions.keys.filter { it !in declaredRoutes }.sorted()
        if (unknownRoutes.isNotEmpty()) {
            return mismatchFailure(
                message = "routePermissions 包含预览未声明的路由: ${unknownRoutes.joinToString(",")}",
                reason = "IMPORT_ROUTE_SELECTION_MISMATCH",
                guidance = "仅可对预览 permissions.routes 中声明的路由名设置布尔授权",
            )
        }
        if (entry.requirements.trustConfirmation && !request.confirmTrust) {
            return mismatchFailure(
                message = "该扩展包包含 DEX/native 组件（进程内可信代码），必须显式设置 confirmTrust=true",
                reason = "IMPORT_TRUST_CONFIRMATION_REQUIRED",
                guidance = "请阅读预览 risks 并在用户明确确认信任后重试",
            )
        }
        if (entry.requirements.networkOpenApproval && !request.networkOpenApproved) {
            return mismatchFailure(
                message = "该扩展包网络模式为 open，必须显式设置 networkOpenApproved=true",
                reason = "IMPORT_NETWORK_OPEN_APPROVAL_REQUIRED",
                guidance = "请在用户明确同意访问任意主机后重试",
            )
        }
        if (entry.requirements.upgradeConfirmation && !request.confirmUpgrade) {
            return mismatchFailure(
                message = "该扩展包将升级已安装版本，必须显式设置 confirmUpgrade=true",
                reason = "IMPORT_UPGRADE_CONFIRMATION_REQUIRED",
                guidance = "请在用户明确确认接受升级替换当前版本后重试",
            )
        }
        return null
    }

    // ------------------------------------------------------------------
    // cleanup / purge helpers
    // ------------------------------------------------------------------

    private suspend fun purgeStalePreviews(manager: PackManager, exceptPreviewId: String?) {
        val now = store.now()
        val removed = LinkedHashMap<String, McpImportPreviewEntry>()
        store.removeExpired(now, exceptPreviewId).forEach { removed[it.previewId] = it }
        store.removeSessionsAbsent(sessionPresent, exceptPreviewId).forEach {
            removed.putIfAbsent(it.previewId, it)
        }
        removed.values.forEach { entry ->
            if (exceptPreviewId == null || entry.previewId != exceptPreviewId) {
                cleanupStagingQuietly(manager, entry)
            }
        }
    }

    private suspend fun cleanupStagingQuietly(manager: PackManager, entry: McpImportPreviewEntry) {
        cleanupEntry(manager, entry)
    }

    /**
     * After a failed host commit the preview was already claimed (consumed) in
     * the preview store. Ask the host manager to drop the matching preview
     * token/staging so a rejection path that leaves the host preview alive
     * (e.g. "pack changed since preview" before the manager's try block or a
     * grant mismatch) cannot leak staged files; a host that already consumed
     * the token treats this as a no-op. Failures are recorded as red cards and
     * never mask the original commit error.
     */
    private suspend fun cleanupAfterFailedCommit(
        manager: PackManager,
        entry: McpImportPreviewEntry,
    ) {
        withContext(NonCancellable) {
            try {
                withContext(Dispatchers.IO) { manager.discardImport(entry.previewToken) }
            } catch (_: Exception) {
                store.recordCleanupFailure(
                    previewId = entry.previewId,
                    message = "提交失败后清理暂存失败",
                    atEpochMs = store.now(),
                )
            }
        }
    }

    private suspend fun cleanupStagingQuietly(
        manager: PackManager,
        previewId: String,
        previewToken: String,
    ) {
        try {
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) { manager.discardImport(previewToken) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            store.recordCleanupFailure(
                previewId = previewId,
                message = "清理暂存失败: ${error.javaClass.simpleName}",
                atEpochMs = store.now(),
            )
        }
    }

    /** Returns the failure (after recording a red card) or null on success. */
    private suspend fun cleanupEntry(manager: PackManager, entry: McpImportPreviewEntry): Exception? =
        try {
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) { manager.discardImport(entry.previewToken) }
            }
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            store.recordCleanupFailure(
                previewId = entry.previewId,
                message = "清理暂存失败: ${error.javaClass.simpleName}",
                atEpochMs = store.now(),
            )
            error
        }

    private fun deleteDownloadCacheFile(file: File, cacheDir: File): Exception? =
        try {
            when (PackImportDownloader.deleteManagedCacheFile(file, cacheDir)) {
                PackImportDownloader.CacheFileDeleteResult.DELETED,
                PackImportDownloader.CacheFileDeleteResult.ALREADY_MISSING -> null

                PackImportDownloader.CacheFileDeleteResult.NOT_MANAGED ->
                    IllegalStateException("download cache file is not managed by this downloader")

                PackImportDownloader.CacheFileDeleteResult.FAILED ->
                    IllegalStateException("download cache file delete failed")
            }
        } catch (error: Exception) {
            error
        }

    // ------------------------------------------------------------------
    // error mapping
    // ------------------------------------------------------------------

    private class ImportToolFailure(val failure: McpFailure) : Exception(failure.message)

    private suspend fun runTool(block: suspend () -> CallToolResult): CallToolResult = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: ImportToolFailure) {
        mcpFailureResult(failure.failure)
    } catch (failure: PackException) {
        packFailure(failure.diagnostic)
    } catch (_: Exception) {
        internalFailure("扩展包导入操作失败")
    }

    private suspend fun resolveManager(): PackManager = try {
        withContext(Dispatchers.IO) { managerProvider() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: PackException) {
        throw failure
    } catch (_: Exception) {
        throw ImportToolFailure(
            McpFailure(
                code = "SERVICE_UNAVAILABLE",
                message = "扩展包管理器不可用",
                reason = "PACK_MANAGER_UNAVAILABLE",
                guidance = "请确认应用私有存储可访问后重试",
            )
        )
    }

    private fun previewExceptionFailure(error: Exception): CallToolResult = when (error) {
        is PackException -> packFailure(error.diagnostic)
        else -> internalFailure("扩展包预览暂存失败")
    }

    private fun prepareExceptionFailure(error: Exception): CallToolResult = previewExceptionFailure(error)

    private fun packFailure(diagnostic: PackDiagnostic, guidance: String? = null): CallToolResult {
        val code = diagnostic.code.wire
        val reason = if (code.isNotBlank() && code.length <= 128) code else "PACK_ERROR"
        return failure(
            code = code,
            message = diagnostic.message.ifBlank { code },
            reason = reason,
            guidance = guidance ?: guidanceForDiagnostic(diagnostic),
        )
    }

    private fun guidanceForDiagnostic(diagnostic: PackDiagnostic): String? = when {
        diagnostic.code == PackErrorCode.PERMISSION_DENIED && diagnostic.path == DOWNLOAD_PATH ->
            "扩展包下载默认仅允许公网 HTTPS；如确需局域网开发用途（明文 HTTP 或私网/回环目标），" +
                "请在 source 中同时设置 allowLanDevelopment=true 与 allowLanDevelopmentConfirmed=true 后重新 prepare"

        diagnostic.code == PackErrorCode.TIMEOUT && diagnostic.path == DOWNLOAD_PATH ->
            "下载受连接 15s、读取 30s、总时限 120s 约束，请稍后重试或更换来源"

        diagnostic.code == PackErrorCode.IMPORT_LIMIT_EXCEEDED && diagnostic.path == DOWNLOAD_PATH ->
            "URL 下载上限 64 MiB；仅小包可使用 bytes 来源（解码后上限 1 MiB）"

        diagnostic.code == PackErrorCode.IO_FAILED && diagnostic.path == DOWNLOAD_PATH ->
            "请检查来源地址、网络与 sha256 期望值后重试"

        diagnostic.code == PackErrorCode.INVALID_REQUEST && diagnostic.path == DOWNLOAD_PATH ->
            "请检查 URL（绝对 http(s) 地址、无凭据/fragment、不超过 16384 UTF-8 字节）与重定向次数（最多 5 跳）"

        else -> null
    }

    private fun failure(
        code: String,
        message: String,
        reason: String,
        guidance: String?,
    ): CallToolResult = McpLayer.failure(
        code = code,
        message = message,
        reason = reason,
        guidance = guidance,
    )

    private fun internalFailure(message: String): CallToolResult = failure(
        code = PackErrorCode.INTERNAL.wire,
        message = message,
        reason = "INTERNAL",
        guidance = null,
    )

    private fun cleanupFailure(message: String): CallToolResult = failure(
        code = PackErrorCode.IO_FAILED.wire,
        message = message,
        reason = "IMPORT_CLEANUP_FAILED",
        guidance = "暂存或缓存清理失败，可能残留临时文件；已安装的扩展包未被删除或修改，请检查应用私有目录后重试",
    )

    private fun limitFailure(reason: String): CallToolResult {
        val (message, guidance) = when (reason) {
            McpImportPreviewStore.REASON_SESSION_LIMIT ->
                "当前会话未提交的导入预览已达上限 2 个" to "请先 commit 或 discard 当前会话中的未提交预览后重试"

            McpImportPreviewStore.REASON_SERVICE_LIMIT ->
                "全服务未提交的导入预览已达上限 8 个" to "请先 commit 或 discard 其他未提交预览（或等待预览过期）后重试"

            else -> "无法分配导入预览标识" to "请重试"
        }
        return failure(
            code = PackErrorCode.IMPORT_LIMIT_EXCEEDED.wire,
            message = message,
            reason = reason,
            guidance = guidance,
        )
    }

    private fun mismatchFailure(
        message: String,
        reason: String,
        guidance: String?,
    ): CallToolResult = failure(
        code = CODE_IMPORT_CONFIRMATION_MISMATCH,
        message = message,
        reason = reason,
        guidance = guidance,
    )

    private fun previewExpiredFailure(message: String): CallToolResult = failure(
        code = CODE_IMPORT_PREVIEW_EXPIRED,
        message = message,
        reason = CODE_IMPORT_PREVIEW_EXPIRED,
        guidance = "请重新调用 pack_import_prepare 获取新的预览",
    )

    // ------------------------------------------------------------------
    // argument parsing (strict whitelist, nested objects included)
    // ------------------------------------------------------------------

    private sealed interface PrepareRequest {
        data class Url(
            val url: String,
            val sha256: String?,
            val allowLanDevelopment: Boolean,
        ) : PrepareRequest

        data class Bytes(
            val fileName: String,
            val base64: String,
        ) : PrepareRequest
    }

    private class CommitRequest(
        val previewId: String,
        val contentSha256: String,
        val permissionHash: String,
        val confirmTrust: Boolean,
        val confirmUpgrade: Boolean,
        val networkOpenApproved: Boolean,
        val toolPermissions: Map<String, Boolean>,
        val routePermissions: Map<String, Boolean>,
    )

    private fun parsePrepareRequest(args: JsonObject?): PrepareRequest {
        val obj = args ?: importInvalid("缺少参数对象")
        rejectUnknownKeys(obj, TOP_PREPARE_KEYS)
        val lanConfirmed = obj.optBoolean("allowLanDevelopmentConfirmed") ?: false
        val sourceElement = obj["source"] ?: importInvalid("缺少参数：source")
        val source = sourceElement as? JsonObject ?: importInvalid("参数 source 必须为对象")
        return when (val kind = source.reqString("kind", 16)) {
            "url" -> {
                rejectUnknownKeys(source, SOURCE_URL_KEYS)
                val url = source.reqString("url", MAX_URL_BYTES)
                val sha256 = source.optString("sha256", 64)?.let { raw ->
                    if (!HEX_64_ANY_CASE.matches(raw)) {
                        importInvalid("参数 source.sha256 必须为 64 位十六进制字符串")
                    }
                    raw.lowercase(Locale.ROOT)
                }
                val allowLan = source.optBoolean("allowLanDevelopment") ?: false
                if (allowLan && !lanConfirmed) {
                    throw ImportToolFailure(
                        McpFailure(
                            code = PackErrorCode.INVALID_REQUEST.wire,
                            message = "source.allowLanDevelopment=true 时必须同时设置 " +
                                "allowLanDevelopmentConfirmed=true 以确认局域网开发用途风险",
                            reason = "lan-development-confirmation-required",
                            guidance = "局域网开发用途允许明文 HTTP 或私网/回环目标；" +
                                "请在用户明确确认后同时传入两个参数",
                        )
                    )
                }
                validateUrlStructure(url)
                PrepareRequest.Url(url, sha256, allowLan)
            }

            "bytes" -> {
                rejectUnknownKeys(source, SOURCE_BYTES_KEYS)
                val fileName = source.reqString("fileName", MAX_FILE_NAME_BYTES)
                validateFileName(fileName)
                val base64 = source.reqString("base64", MAX_BASE64_BYTES)
                PrepareRequest.Bytes(fileName, base64)
            }

            else -> importInvalid("参数 source.kind 必须为 url 或 bytes")
        }
    }

    private fun parseCommitRequest(args: JsonObject?): CommitRequest {
        val obj = args ?: importInvalid("缺少参数对象")
        rejectUnknownKeys(obj, TOP_COMMIT_KEYS)
        val previewId = obj.reqString("previewId", McpImportPreviewStore.MAX_PREVIEW_ID_BYTES)
        val contentSha256 = obj.reqString("contentSha256", 64)
        if (!HEX_64_LOWER.matches(contentSha256)) {
            importInvalid("参数 contentSha256 必须为 64 位小写十六进制字符串")
        }
        val permissionHash = obj.reqString("permissionHash", 64)
        if (!HEX_64_LOWER.matches(permissionHash)) {
            importInvalid("参数 permissionHash 必须为 64 位小写十六进制字符串")
        }
        val confirmTrust = obj.reqBoolean("confirmTrust")
        val confirmUpgrade = obj.reqBoolean("confirmUpgrade")
        val networkOpenApproved = obj.reqBoolean("networkOpenApproved")
        val toolPermissions = obj.reqBoolMap("toolPermissions")
        val routePermissions = obj.reqBoolMap("routePermissions")
        return CommitRequest(
            previewId = previewId,
            contentSha256 = contentSha256,
            permissionHash = permissionHash,
            confirmTrust = confirmTrust,
            confirmUpgrade = confirmUpgrade,
            networkOpenApproved = networkOpenApproved,
            toolPermissions = toolPermissions,
            routePermissions = routePermissions,
        )
    }

    private fun parseDiscardRequest(args: JsonObject?): String {
        val obj = args ?: importInvalid("缺少参数对象")
        rejectUnknownKeys(obj, TOP_DISCARD_KEYS)
        return obj.reqString("previewId", McpImportPreviewStore.MAX_PREVIEW_ID_BYTES)
    }

    private fun validateUrlStructure(rawUrl: String) {
        val parsed = rawUrl.toHttpUrlOrNull()
            ?: importInvalid("参数 source.url 必须为绝对 http(s) 地址")
        if (parsed.scheme != "https" && parsed.scheme != "http") {
            importInvalid("参数 source.url 必须为绝对 http(s) 地址")
        }
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
            throw ImportToolFailure(
                McpFailure(
                    code = PackErrorCode.INVALID_REQUEST.wire,
                    message = "参数 source.url 不允许携带用户名或密码",
                    reason = "url-userinfo-not-allowed",
                    guidance = "请移除 URL 中的凭据信息后重试",
                )
            )
        }
        if (parsed.fragment != null) {
            importInvalid("参数 source.url 不允许携带 fragment")
        }
    }

    private fun validateFileName(fileName: String) {
        if (fileName.toByteArray(Charsets.UTF_8).size > MAX_FILE_NAME_BYTES) {
            importInvalid("参数 source.fileName 超过长度上限 $MAX_FILE_NAME_BYTES 字节", "argument-too-long")
        }
        if (fileName.any { it == '/' || it == '\\' || it.isISOControl() }) {
            importInvalid("参数 source.fileName 不能包含路径分隔符或控制字符")
        }
    }

    private fun rejectUnknownKeys(obj: JsonObject, allowed: Set<String>) {
        val unknown = obj.keys.filter { it !in allowed }.sorted()
        if (unknown.isNotEmpty()) {
            importInvalid("未知参数: ${unknown.joinToString(",")}")
        }
    }

    private fun JsonObject.optBoolean(key: String): Boolean? {
        if (!containsKey(key)) return null
        val element = getValue(key)
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive.isString) importInvalid("参数 $key 必须为布尔值")
        return primitive.booleanOrNull ?: importInvalid("参数 $key 必须为布尔值")
    }

    private fun JsonObject.reqBoolean(key: String): Boolean =
        optBoolean(key) ?: importInvalid("缺少参数：$key")

    private fun JsonObject.optString(key: String, maxBytes: Int): String? {
        if (!containsKey(key)) return null
        val element = getValue(key)
        val primitive = element as? JsonPrimitive
        if (primitive == null || !primitive.isString) importInvalid("参数 $key 必须为字符串")
        val value = primitive.content
        if (value.isEmpty()) importInvalid("参数 $key 不能为空")
        if (value.toByteArray(Charsets.UTF_8).size > maxBytes) {
            importInvalid("参数 $key 超过长度上限 $maxBytes 字节", "argument-too-long")
        }
        return value
    }

    private fun JsonObject.reqString(key: String, maxBytes: Int): String =
        optString(key, maxBytes) ?: importInvalid("缺少参数：$key")

    private fun JsonObject.reqBoolMap(key: String): Map<String, Boolean> {
        val element = this[key] ?: importInvalid("缺少参数：$key")
        val map = element as? JsonObject ?: importInvalid("参数 $key 必须为对象")
        val result = LinkedHashMap<String, Boolean>()
        map.entries.forEach { (name, value) ->
            if (name.isEmpty() || name.toByteArray(Charsets.UTF_8).size > 128) {
                importInvalid("参数 $key 的键名非法")
            }
            val primitive = value as? JsonPrimitive
            if (primitive == null || primitive.isString) {
                importInvalid("参数 $key.$name 必须为布尔值")
            }
            val bool = primitive.booleanOrNull ?: importInvalid("参数 $key.$name 必须为布尔值")
            result[name] = bool
        }
        return result
    }

    private fun importInvalid(message: String, reason: String = "invalid-argument"): Nothing =
        throw ImportToolFailure(
            McpFailure(
                code = PackErrorCode.INVALID_REQUEST.wire,
                message = message,
                reason = reason,
                guidance = null,
            )
        )

    // ------------------------------------------------------------------
    // output helpers
    // ------------------------------------------------------------------

    private fun discardData(previewId: String, discarded: Boolean): JsonObject = buildJsonObject {
        put("schemaVersion", 1)
        put("previewId", previewId)
        put("discarded", discarded)
    }

    private fun packRefJson(ref: PackRef): JsonObject = buildJsonObject {
        put("id", ref.id.value)
        put("revision", ref.revision.value)
        put("epoch", ref.epoch.toString())
    }

    private fun decodeBase64(raw: String): ByteArray {
        val decoded = try {
            raw.decodeBase64()
        } catch (_: Exception) {
            null
        } ?: importInvalid("参数 source.base64 不是合法的 Base64 字符串", "invalid-base64")
        val bytes = decoded.toByteArray()
        if (bytes.size > MAX_BYTES_DECODED) {
            throw ImportToolFailure(
                McpFailure(
                    code = PackErrorCode.IMPORT_LIMIT_EXCEEDED.wire,
                    message = "bytes 来源解码后为 ${bytes.size} 字节，超过 $MAX_BYTES_DECODED 字节上限（仅支持小包）",
                    reason = "BYTES_DECODED_LIMIT_EXCEEDED",
                    guidance = "较大的扩展包请改用 source.kind=url 经受限下载器获取",
                )
            )
        }
        return bytes
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return buildString(digest.size * 2) {
            digest.forEach { byte ->
                val value = byte.toInt() and 0xff
                append(HEX_ALPHABET[value ushr 4])
                append(HEX_ALPHABET[value and 0x0f])
            }
        }
    }

    private fun hostOf(url: String): String? = url.toHttpUrlOrNull()?.host

    // ------------------------------------------------------------------
    // tool schemas
    // ------------------------------------------------------------------

    private fun prepareSchema(): ToolSchema = ToolSchema(
        properties = buildJsonObject {
            putJsonObject("source") {
                put("type", "object")
                put("description", "扩展包来源：kind=url 经受限下载器获取；kind=bytes 仅支持 ≤1 MiB 小包")
                put("additionalProperties", false)
                putJsonObject("properties") {
                    put(
                        "kind",
                        buildJsonObject {
                            put("type", "string")
                            putJsonArray("enum") {
                                add(JsonPrimitive("url"))
                                add(JsonPrimitive("bytes"))
                            }
                        },
                    )
                    put(
                        "url",
                        buildJsonObject {
                            put("type", "string")
                            put("maxLength", MAX_URL_BYTES)
                            put("description", "绝对 http(s) 地址，≤16384 UTF-8 字节，不允许 userinfo")
                        },
                    )
                    put(
                        "sha256",
                        buildJsonObject {
                            put("type", "string")
                            put("pattern", "^[0-9a-fA-F]{64}$")
                            put("description", "可选：原始下载字节的 SHA-256 期望值")
                        },
                    )
                    put(
                        "allowLanDevelopment",
                        buildJsonObject {
                            put("type", "boolean")
                            put("description", "局域网开发用途（明文 HTTP/私网回环）；必须同时设置 allowLanDevelopmentConfirmed=true")
                        },
                    )
                    put(
                        "fileName",
                        buildJsonObject {
                            put("type", "string")
                            put("maxLength", MAX_FILE_NAME_BYTES)
                            put("description", "bytes 来源文件名提示（≤255 字节，不含路径分隔符/控制字符）")
                        },
                    )
                    put(
                        "base64",
                        buildJsonObject {
                            put("type", "string")
                            put("maxLength", MAX_BASE64_BYTES)
                            put("description", "bytes 来源 Base64 内容（解码后 ≤1 MiB）")
                        },
                    )
                }
                putJsonArray("required") { add(JsonPrimitive("kind")) }
            }
            put(
                "allowLanDevelopmentConfirmed",
                buildJsonObject {
                    put("type", "boolean")
                    put("description", "确认局域网开发用途风险；source.allowLanDevelopment=true 时必须为 true")
                },
            )
        },
        required = listOf("source"),
    )

    private fun commitSchema(): ToolSchema = ToolSchema(
        properties = buildJsonObject {
            put("previewId", stringProp("prepare 返回的预览 id"))
            put("contentSha256", stringProp("预览返回的 contentSha256（64 位小写 hex）"))
            put("permissionHash", stringProp("预览返回的 permissionHash（64 位小写 hex）"))
            put("confirmTrust", boolProp("DEX/native 信任确认（requires.trustConfirmation=true 时必须为 true）"))
            put("confirmUpgrade", boolProp("升级风险确认（requires.upgradeConfirmation=true 时必须为 true）"))
            put("networkOpenApproved", boolProp("open 网络批准（requires.networkOpenApproval=true 时必须为 true）"))
            put(
                "toolPermissions",
                buildJsonObject {
                    put("type", "object")
                    put("description", "声明工具名 -> 是否授权；默认不授权任何写工具")
                    put("additionalProperties", buildJsonObject { put("type", "boolean") })
                },
            )
            put(
                "routePermissions",
                buildJsonObject {
                    put("type", "object")
                    put("description", "声明路由名 -> 是否授权")
                    put("additionalProperties", buildJsonObject { put("type", "boolean") })
                },
            )
        },
        required = listOf(
            "previewId",
            "contentSha256",
            "permissionHash",
            "confirmTrust",
            "confirmUpgrade",
            "networkOpenApproved",
            "toolPermissions",
            "routePermissions",
        ),
    )

    private fun discardSchema(): ToolSchema = ToolSchema(
        properties = buildJsonObject {
            put("previewId", stringProp("prepare 返回的预览 id"))
        },
        required = listOf("previewId"),
    )

    private fun stringProp(description: String): JsonObject = buildJsonObject {
        put("type", "string")
        put("description", description)
    }

    private fun boolProp(description: String): JsonObject = buildJsonObject {
        put("type", "boolean")
        put("description", description)
    }

    companion object {
        const val TOOL_PREPARE = "pack_import_prepare"
        const val TOOL_COMMIT = "pack_import_commit"
        const val TOOL_DISCARD = "pack_import_discard"

        const val CODE_IMPORT_PREVIEW_EXPIRED = "IMPORT_PREVIEW_EXPIRED"
        const val CODE_IMPORT_CONFIRMATION_MISMATCH = "IMPORT_CONFIRMATION_MISMATCH"

        const val MAX_URL_BYTES = 16_384
        const val MAX_FILE_NAME_BYTES = 255
        const val MAX_BASE64_BYTES = 1_398_104
        const val MAX_BYTES_DECODED = 1_048_576

        private const val DOWNLOAD_PATH = "import.download"
        private const val HEX_ALPHABET = "0123456789abcdef"
        private val HEX_64_LOWER = Regex("[0-9a-f]{64}")
        private val HEX_64_ANY_CASE = Regex("[0-9a-fA-F]{64}")

        private val TOP_PREPARE_KEYS = setOf("source", "allowLanDevelopmentConfirmed")
        private val SOURCE_URL_KEYS = setOf("kind", "url", "sha256", "allowLanDevelopment")
        private val SOURCE_BYTES_KEYS = setOf("kind", "fileName", "base64")
        private val TOP_COMMIT_KEYS = setOf(
            "previewId",
            "contentSha256",
            "permissionHash",
            "confirmTrust",
            "confirmUpgrade",
            "networkOpenApproved",
            "toolPermissions",
            "routePermissions",
        )
        private val TOP_DISCARD_KEYS = setOf("previewId")
    }
}
