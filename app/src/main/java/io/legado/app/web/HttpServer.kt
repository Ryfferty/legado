package io.legado.app.web

import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import fi.iki.elonen.NanoHTTPD
import io.legado.app.api.ReturnData
import io.legado.app.api.controller.BookController
import io.legado.app.api.controller.BookSourceController
import io.legado.app.api.controller.BookSourceImport
import io.legado.app.api.controller.BookSourceCheckController
import io.legado.app.api.controller.HttpLogController
import io.legado.app.api.controller.PackController
import io.legado.app.api.controller.ReplaceRuleController
import io.legado.app.api.controller.ReviewController
import io.legado.app.api.controller.RssSourceController
import io.legado.app.api.controller.SearchController
import io.legado.app.constant.AppLog
import io.legado.app.help.LifecycleHelp
import io.legado.app.help.config.AppConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.pack.PackHost
import io.legado.app.help.storage.Backup
import io.legado.app.help.storage.LanBackupTransfer
import io.legado.app.help.storage.Restore
import io.legado.app.service.McpService
import io.legado.app.service.WebService
import io.legado.app.utils.GSON
import io.legado.app.utils.LogUtils
import io.legado.app.utils.restart
import io.legado.app.utils.stackTraceStr
import io.legado.app.web.utils.AssetsWeb
import io.legado.pack.api.PackRoutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okio.Pipe
import okio.buffer
import splitties.init.appCtx
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.UUID

class HttpServer(port: Int) : NanoHTTPD(port) {
    private val assetsWeb = AssetsWeb("web")

    override fun serve(session: IHTTPSession): Response {
        WebService.serve()
        var returnData: ReturnData? = null
        var shouldCloseConnection = false
        val ct = ContentType(session.headers["content-type"]).tryUTF8()
        session.headers["content-type"] = ct.contentTypeHeader
        var uri = session.uri
        val logQuery = if (uri == "/legacyReviewPage") "<redacted>" else session.queryParameterString

        val startAt = System.currentTimeMillis()
        LogUtils.d(TAG) {
            "${session.method.name} - $uri - $logQuery - Start($startAt)"
        }

        try {
            if (session.method != Method.OPTIONS && PackRoutes.isPackPath(uri)) {
                // Pack routes own the whole /packs/ prefix: authenticate and
                // dispatch here, before the generic POST path can read a body
                // and before AssetsWeb could turn an unknown pack path into a
                // static asset response.
                return servePackRequest(session)
            }
            when (session.method) {
                Method.OPTIONS -> {
                    val response = newFixedLengthResponse(
                        Response.Status.OK,
                        "text/plain; charset=utf-8",
                        ""
                    )
                    response.addHeader("Access-Control-Allow-Methods", "GET, POST")
                    response.addHeader("Access-Control-Allow-Headers", "content-type, x-legado-token")
                    response.addWebHeaders(session.headers["origin"], uri)
                    //response.addHeader("Access-Control-Max-Age", "3600");
                    return response
                }

                Method.POST -> {
                    val files = HashMap<String, String>()
                    // ① 不依赖请求体的校验先于读取请求体：JS 书源边界 → 危险路由严格令牌 + 危险开关 → 常规令牌
                    val requestError = when {
                        uri == "/saveJsSource" -> {
                            BookSourceController.validateJsSourceRequest(session.headers)
                        }

                        uri in WebDangerousOps.dangerousPostRoutes -> {
                            WebDangerousOps.dangerousRouteError(
                                tokenValid = hasValidTokenStrict(session.headers),
                                dangerousOpsEnabled = AppConfig.webDangerousOps,
                            )
                        }

                        uri in PROTECTED_SOURCE_WRITE_ROUTES &&
                            !BookSourceController.hasValidJsSourceApiToken(session.headers) -> {
                            ReturnData().setErrorMsg("Web 书源访问令牌未配置或不正确")
                        }

                        else -> null
                    } ?: if (uri == "/restoreBackup") {
                        // 原始 zip 由 restoreFromUpload 直接按 Content-Length 读流，不走 parseBody
                        postBodyGuardError(uri, session)
                    } else {
                        preparePostBody(uri, session, files)
                    }
                    if (requestError != null) {
                        returnData = requestError
                        shouldCloseConnection = true
                    } else {
                        returnData = runBlocking {
                            if (uri == "/restoreBackup") {
                                // 恢复是一次性重操作：无论成败都关闭连接，避免残留请求体混入下一个请求
                                shouldCloseConnection = true
                                restoreFromUpload(session)
                            } else {
                                val postData = files["postData"]
                                // ② 依赖请求体的覆盖式导入守卫：mode 可来自 query 或表单字段
                                val replaceImport = uri == "/saveBookSources" &&
                                    isReplaceImport(session)
                                postGuardError(session.headers, replaceImport)
                                    ?: when (uri) {
                                        "/saveBookSource" -> BookSourceController.saveSource(postData)
                                        "/startBookSourceCheck" -> BookSourceCheckController.start(postData)
                                        "/stopBookSourceCheck" -> BookSourceCheckController.stop(postData)
                                        "/saveBookSources" -> BookSourceController.saveSources(
                                            postData,
                                            replaceImport,
                                        )
                                        "/saveJsSource" -> BookSourceController.saveJsSource(
                                            postData,
                                            session.parameters["openedSourceUrl"]?.firstOrNull(),
                                        )
                                        "/deleteBookSources" -> BookSourceController.deleteSources(postData)
                                        "/saveBook" -> BookController.saveBook(postData)
                                        "/deleteBook" -> BookController.deleteBook(postData)
                                        "/saveBookProgress" -> BookController.saveBookProgress(postData)
                                        "/addLocalBook" -> BookController.addLocalBook(
                                            session.parameters,
                                            files,
                                        )
                                        "/saveReadConfig" -> BookController.saveWebReadConfig(postData)
                                        "/openLegacyReview" -> ReviewController.openLegacyReview(
                                            postData,
                                            session.headers["origin"],
                                        )
                                        "/runLegacyReview" -> ReviewController.runLegacyReview(postData)
                                        "/saveRssSource" -> RssSourceController.saveSource(postData)
                                        "/saveRssSources" -> RssSourceController.saveSources(postData)
                                        "/deleteRssSources" -> RssSourceController.deleteSources(postData)
                                        "/saveReplaceRule" -> ReplaceRuleController.saveRule(postData)
                                        "/deleteReplaceRule" -> ReplaceRuleController.delete(postData)
                                        "/testReplaceRule" -> ReplaceRuleController.testRule(postData)
                                        "/restoreBackupFromUrl" -> restoreFromUrl(postData)
                                        else -> null
                                    }
                            }
                        }
                    }
                }

                Method.GET -> {
                    // 上游 f1b17afa0（#1465）新增接口：说明文档、同步搜索、备份导出。
                    // 它们在读取书架等既有 GET 路由之前直接返回，不改变既有只读接口的保护范围。
                    if (uri == "/llms.txt") {
                        return llmsTxtResponse(session.headers["origin"], uri)
                    }
                    if (uri == "/searchBook") {
                        return searchBookResponse(session)
                    }
                    if (uri == "/backup") {
                        return backupResponse(session)
                    }
                    val parameters = session.parameters
                    if (uri == "/legacyReviewPage") {
                        return legacyReviewPageResponse(
                            ReviewController.getLegacyReviewPage(parameters),
                            session.headers["origin"],
                        )
                    }
                    val requestError = if (
                        uri in PROTECTED_HTTP_LOG_READ_ROUTES &&
                        !BookSourceController.hasValidJsSourceApiToken(session.headers)
                    ) {
                        ReturnData().setErrorMsg("Web 书源访问令牌未配置或不正确")
                    } else {
                        null
                    }
                    if (requestError != null) {
                        returnData = requestError
                        shouldCloseConnection = true
                    } else {
                        returnData = when (uri) {
                            "/getBookSource" -> BookSourceController.getSource(parameters)
                            "/getBookSources" -> BookSourceController.sources
                            "/getBookSourcesForManagement" -> BookSourceCheckController.sources(parameters)
                            "/getBookSourceCheckStates" -> BookSourceCheckController.states()
                            "/getJsSourceApiTokenRequired" ->
                                BookSourceController.isJsSourceApiTokenRequired
                            "/getHttpLogs" -> HttpLogController.getLogs(parameters)
                            "/getHttpLog" -> HttpLogController.getLog(parameters)
                            "/getBookshelf" -> BookController.bookshelf
                            "/getChapterList" -> BookController.getChapterList(parameters)
                            "/refreshToc" -> BookController.refreshToc(parameters)
                            "/getBookContent" -> BookController.getBookContent(parameters)
                            "/getReviewSummary" -> ReviewController.getSummary(parameters)
                            "/getReviewDetail" -> ReviewController.getDetail(parameters)
                            "/getReviewReplies" -> ReviewController.getReplies(parameters)
                            "/cover" -> BookController.getCover(parameters)
                            "/image" -> BookController.getImg(parameters)
                            "/getReadConfig" -> BookController.getWebReadConfig()
                            "/getRssSource" -> RssSourceController.getSource(parameters)
                            "/getRssSources" -> RssSourceController.sources
                            "/getReplaceRules" -> ReplaceRuleController.allRules
                            else -> null
                        }
                    }
                }

                else -> Unit
            }

            if (returnData == null) {
                if (uri.endsWith("/"))
                    uri += "index.html"
                return assetsWeb.getResponse(uri).apply {
                    addWebHeaders(session.headers["origin"], uri)
                }
            }

            val response = if (returnData.data is Bitmap) {
                val outputStream = ByteArrayOutputStream()
                (returnData.data as Bitmap).compress(Bitmap.CompressFormat.PNG, 100, outputStream)
                val byteArray = outputStream.toByteArray()
                outputStream.close()
                val inputStream = ByteArrayInputStream(byteArray)
                newFixedLengthResponse(
                    Response.Status.OK,
                    "image/png",
                    inputStream,
                    byteArray.size.toLong()
                )
            } else {
                val data = returnData.data
                if (data is List<*> && data.size > 3000) {
                    val pipe = Pipe(16 * 1024)
                    Coroutine.async {
                        pipe.sink.buffer().outputStream().bufferedWriter(Charsets.UTF_8).use {
                            GSON.toJson(returnData, it)
                        }
                    }
                    newChunkedResponse(
                        Response.Status.OK,
                        JSON_MIME,
                        pipe.source.buffer().inputStream()
                    )
                } else {
                    newFixedLengthResponse(
                        Response.Status.OK,
                        JSON_MIME,
                        GSON.toJson(returnData)
                    )
                }
            }
            response.addHeader("Access-Control-Allow-Methods", "GET, POST")
            response.addWebHeaders(session.headers["origin"], uri)
            if (shouldCloseConnection) {
                response.closeConnection(true)
            }
            LogUtils.d(TAG) {
                "${session.method.name} - $uri - $logQuery - End($startAt)"
            }
            return response
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogUtils.d(TAG) {
                "${session.method.name} - $uri - $logQuery - Error End($startAt)\n$e\n${e.stackTraceStr}"
            }
            return newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR,
                "text/plain; charset=utf-8",
                e.message ?: "Internal server error"
            ).apply {
                addWebHeaders(session.headers["origin"], uri)
                closeConnection(true)
            }
        }

    }

    private fun servePackRequest(session: IHTTPSession): Response {
        val result = runBlocking {
            PackController.handle(
                method = session.method.name,
                uri = session.uri,
                headers = session.headers,
                remoteAddress = session.remoteIpAddress,
                readBody = {
                    val files = HashMap<String, String>()
                    session.parseBody(files)
                    files["postData"]
                },
            )
        }
        val status = object : Response.IStatus {
            override fun getRequestStatus(): Int = result.statusCode

            override fun getDescription(): String = when (result.statusCode) {
                200 -> "OK"
                400 -> "Bad Request"
                401 -> "Unauthorized"
                403 -> "Forbidden"
                404 -> "Not Found"
                405 -> "Method Not Allowed"
                408 -> "Request Timeout"
                409 -> "Conflict"
                411 -> "Length Required"
                413 -> "Payload Too Large"
                500 -> "Internal Server Error"
                503 -> "Service Unavailable"
                504 -> "Gateway Timeout"
                else -> "Pack API"
            }
        }
        return newFixedLengthResponse(
            status,
            result.contentType,
            result.body,
        ).apply {
            result.headers.forEach { (name, value) -> addHeader(name, value) }
            addWebHeaders(session.headers["origin"], session.uri)
            if (result.closeConnection) {
                closeConnection(true)
            }
        }
    }

    /** 危险操作与备份导出无条件要求令牌：不受「访问令牌保护」开关影响。 */
    private fun hasValidTokenStrict(headers: Map<String, String>): Boolean =
        BookSourceController.hasValidJsSourceApiToken(
            headers,
            AppConfig.jsSourceApiToken,
            true,
        )

    /**
     * 请求体边界（不读取请求体）：拒绝 Transfer-Encoding、非法或超限的 Content-Length，
     * 以及没有 Content-Length 却已经带上了 body 的请求。
     */
    private fun postBodyGuardError(uri: String, session: NanoHTTPD.IHTTPSession): ReturnData? {
        val error = PostBodyGuard.check(
            uri,
            session.headers["content-length"],
            session.headers["transfer-encoding"] != null,
        ) {
            // 无 Content-Length 时，NanoHTTPD 2.3.1 的 getBodySize() 返回已随请求头
            // 缓冲到的 body 字节数；拿不到会话实现时按“有 body”处理（失败即拒）。
            (session as? NanoHTTPD.HTTPSession)?.bodySize ?: 1L
        }
        return error?.let { ReturnData().setErrorMsg(it) }
    }

    /**
     * 解析 POST body，并统一限制大小。
     * `/addLocalBook` 是文件上传，单独放宽；其余 JSON 接口统一 32MB。
     */
    private fun preparePostBody(
        uri: String,
        session: NanoHTTPD.IHTTPSession,
        files: MutableMap<String, String>,
    ): ReturnData? {
        val guardError = postBodyGuardError(uri, session)
        if (guardError != null) {
            return guardError
        }
        val length = session.headers["content-length"]?.trim()?.toLongOrNull() ?: 0L
        if (length > 0L) {
            session.parseBody(files)
        }
        return null
    }

    /** 依赖 body 中 mode 的覆盖式导入守卫 */
    private fun postGuardError(
        headers: Map<String, String>,
        replaceImport: Boolean,
    ): ReturnData? {
        if (!replaceImport) return null
        return WebDangerousOps.replaceImportError(
            tokenValid = hasValidTokenStrict(headers),
            dangerousOpsEnabled = AppConfig.webDangerousOps,
        )
    }

    /** 覆盖式导入（mode=replace）需要严格令牌与危险操作开关 */
    private fun isReplaceImport(session: NanoHTTPD.IHTTPSession): Boolean =
        BookSourceImport.isReplace(session.parameters["mode"]?.firstOrNull())

    private fun jsonResponse(
        returnData: ReturnData,
        origin: String?,
        uri: String,
        closeConnection: Boolean = false,
    ): Response = newFixedLengthResponse(
        Response.Status.OK,
        JSON_MIME,
        GSON.toJson(returnData),
    ).apply {
        addWebHeaders(origin, uri)
        addHeader("Cache-Control", "no-store")
        if (closeConnection) {
            closeConnection(true)
        }
    }

    /** `GET /llms.txt`：按 fork 真实端口、MCP 工具清单与稳定令牌生成接口说明 */
    private fun llmsTxtResponse(origin: String?, uri: String): Response =
        newFixedLengthResponse(
            Response.Status.OK,
            "text/plain; charset=utf-8",
            ApiRoutes.renderLlmsTxt(
                tokenRequired = AppConfig.jsSourceApiTokenRequired,
                webPort = AppConfig.webPort,
                mcpPort = AppConfig.mcpPort,
                mcpIdleTimeoutMinutes = AppConfig.mcpIdleTimeoutMinutes,
                packTools = packMcpToolDocs(),
            ),
        ).apply {
            addWebHeaders(origin, uri)
            addHeader("Cache-Control", "no-store")
        }

    /** 动态扩展包 MCP 工具：只读注册表快照，不执行任何包代码 */
    private fun packMcpToolDocs(): List<ApiRoutes.PackToolDoc> = runCatching {
        PackHost.registry.snapshot().registrations.values.flatMap { registration ->
            registration.manifest.mcpTools.map { tool ->
                ApiRoutes.PackToolDoc(
                    packId = registration.manifest.id.value,
                    name = tool.name,
                    description = tool.description,
                    isWrite = tool.isWrite,
                )
            }
        }
    }.getOrDefault(emptyList())

    /** `GET /searchBook`：与网页端 WebSocket 搜索同一套引擎，同步等待结果 */
    private fun searchBookResponse(session: NanoHTTPD.IHTTPSession): Response {
        if (!BookSourceController.hasValidJsSourceApiToken(session.headers)) {
            return jsonResponse(
                ReturnData().setErrorMsg("Web 书源访问令牌未配置或不正确"),
                session.headers["origin"],
                session.uri,
                closeConnection = true,
            )
        }
        val parameters = session.parameters
        return try {
            val result = runBlocking {
                SearchController.search(
                    key = parameters["key"]?.firstOrNull(),
                    limit = parameters["limit"]?.firstOrNull()?.toIntOrNull(),
                    timeoutSec = parameters["timeoutSec"]?.firstOrNull()?.toIntOrNull(),
                    threadCount = parameters["threadCount"]?.firstOrNull()?.toIntOrNull(),
                )
            }
            jsonResponse(result, session.headers["origin"], session.uri)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            jsonResponse(
                ReturnData().setErrorMsg(e.localizedMessage ?: "搜索失败"),
                session.headers["origin"],
                session.uri,
            )
        }
    }

    /** `GET /backup`：导出局域网语义的备份包；严格令牌 + 危险开关 */
    private fun backupResponse(session: NanoHTTPD.IHTTPSession): Response {
        val guardError = WebDangerousOps.backupExportError(
            tokenValid = hasValidTokenStrict(session.headers),
            dangerousOpsEnabled = AppConfig.webDangerousOps,
        )
        if (guardError != null) {
            return jsonResponse(guardError, session.headers["origin"], session.uri, closeConnection = true)
        }
        return try {
            // 备份包含凭据：清理超过 1 小时仍未删除的历史导出目录，正常情况下发送完即删
            File(appCtx.cacheDir, LAN_BACKUP_SEND_DIR).listFiles()
                ?.filter { System.currentTimeMillis() - it.lastModified() > STALE_EXPORT_DIR_MILLIS }
                ?.forEach { it.deleteRecursively() }
            val zip = runBlocking { Backup.backupForLanTransferLocked(appCtx) }
            newFixedLengthResponse(
                Response.Status.OK,
                "application/zip",
                DeleteDirectoryOnCloseInputStream(zip),
                zip.length(),
            ).apply {
                addHeader("Content-Disposition", "attachment; filename=\"${zip.name}\"")
                addHeader("Cache-Control", "no-store")
                addWebHeaders(session.headers["origin"], session.uri)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            jsonResponse(
                ReturnData().setErrorMsg(e.localizedMessage ?: "生成备份失败"),
                session.headers["origin"],
                session.uri,
            )
        }
    }

    /** 响应发送完毕后 NanoHTTPD 会关闭数据流；此时立即删除含凭据的临时备份目录 */
    private class DeleteDirectoryOnCloseInputStream(target: File) :
        FilterInputStream(target.inputStream()) {

        private val directory = target.parentFile

        override fun close() {
            try {
                super.close()
            } finally {
                directory?.deleteRecursively()
            }
        }
    }

    private fun newRestoreTempFile(prefix: String): File =
        File(File(appCtx.cacheDir, RESTORE_TMP_DIR).apply { mkdirs() }, "$prefix-${UUID.randomUUID()}.zip")

    /** `POST /restoreBackup`：按 Content-Length 把上传的原始 zip 写入缓存，再走 [restoreZip] */
    private suspend fun restoreFromUpload(session: NanoHTTPD.IHTTPSession): ReturnData {
        val contentLength = session.headers["content-length"]?.trim()?.toLongOrNull() ?: 0L
        if (contentLength <= 0L) {
            return ReturnData().setErrorMsg("请求体为空，请上传 zip")
        }
        val restart = RestoreRequest.isTrueFlag(session.parameters["restart"]?.firstOrNull())
        val lanTransfer = try {
            RestoreRequest.isLanTransfer(session.parameters["mode"]?.firstOrNull())
        } catch (e: IllegalArgumentException) {
            return ReturnData().setErrorMsg(e.message ?: "mode 不合法")
        }
        val zip = newRestoreTempFile("upload")
        return try {
            // 不能关闭 session.inputStream：它就是 socket 流，关掉后响应发不出去
            val input = session.inputStream
            withContext(Dispatchers.IO) {
                zip.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var remaining = contentLength
                    while (remaining > 0L) {
                        val read = input.read(
                            buffer,
                            0,
                            minOf(buffer.size.toLong(), remaining).toInt(),
                        )
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        remaining -= read
                    }
                }
            }
            if (isIncompleteUpload(zip, contentLength)) {
                ReturnData().setErrorMsg("上传不完整")
            } else {
                restoreZip(zip, restart, lanTransfer)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ReturnData().setErrorMsg("${e.javaClass.simpleName}: ${e.localizedMessage ?: "恢复失败"}")
        } finally {
            zip.delete()
        }
    }

    private fun isIncompleteUpload(zip: File, expected: Long): Boolean = zip.length() != expected

    /** `POST /restoreBackupFromUrl`：让设备从 http(s) URL 拉取 zip 再恢复 */
    private suspend fun restoreFromUrl(postData: String?): ReturnData {
        val request = RestoreRequest.parse(postData)
            ?: return ReturnData().setErrorMsg("参数需为 {\"url\":\"http://.../backup.zip\"}")
        val url = request.url ?: return ReturnData().setErrorMsg("URL 不能为空")
        val parsed = runCatching { URI(url) }.getOrNull()
            ?: return ReturnData().setErrorMsg("URL 不合法")
        if (parsed.scheme !in setOf("http", "https")) {
            return ReturnData().setErrorMsg("只支持 http/https")
        }
        val lanTransfer = try {
            RestoreRequest.isLanTransfer(request.mode)
        } catch (e: IllegalArgumentException) {
            return ReturnData().setErrorMsg(e.message ?: "mode 不合法")
        }
        val zip = newRestoreTempFile("download")
        return try {
            withContext(Dispatchers.IO) { downloadZip(url, zip) }
            restoreZip(zip, request.restart == true, lanTransfer)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ReturnData().setErrorMsg(e.localizedMessage ?: "下载或恢复失败")
        } finally {
            zip.delete()
        }
    }

    /**
     * 恢复流程（fork 适配，顺序不可调换）：
     * 1. 先校验压缩包（zip 结构、条目数、解压后大小、路径穿越）与剩余空间——不通过时不触碰任何现有数据；
     * 2. 再生成恢复前备份（保留最近 [PRE_RESTORE_KEEP] 份）——生成失败则中止恢复；
     * 3. 与应用内恢复共用同一把 backupRestoreMutex 与同一套 Restore 逻辑执行恢复；
     *    进入恢复后不再响应取消。媒体、配置文件与偏好先应用并登记快照，随后全部数据表
     *    （含封面规则、自动任务规则）在同一个数据库事务内写入：事务提交之前出错或被取消时，
     *    数据库保持恢复前的状态，已应用的媒体与配置由快照还原；事务提交之后只剩尽力执行的收尾；
     * 4. 恢复执行出错时自动用恢复前备份回滚（见 [rollbackFailedRestore]），失败不得破坏现有数据。
     *
     * fork 的私有数据不会被他机备份覆盖：访问令牌存于独立偏好文件且不进备份，
     * `jsSourceApiTokenRequired` / `webDangerousOps` 在 `BackupConfig.ignorePrefKeys` 中，
     * 扩展包目录 `files/packs` 与 MCP 权限文件 `files/mcp` 既不进备份也不在恢复写入范围内。
     */
    private suspend fun restoreZip(zip: File, restart: Boolean, lanTransfer: Boolean): ReturnData {
        val uncompressedBytes = try {
            withContext(Dispatchers.IO) {
                LanBackupTransfer.validateBackupArchive(
                    zip,
                    maxEntries = WEB_RESTORE_MAX_ENTRIES,
                    maxBytes = WEB_RESTORE_MAX_UNCOMPRESSED_BYTES,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ReturnData().setErrorMsg(
                "备份文件校验失败，未执行恢复：${e.localizedMessage ?: "不是有效的备份包"}"
            )
        }
        try {
            LanBackupTransfer.requireRestoreSpace(appCtx, uncompressedBytes)
        } catch (e: IllegalArgumentException) {
            return ReturnData().setErrorMsg("恢复空间不足，未执行恢复")
        }
        val preDir = File(appCtx.filesDir, "$RESTORE_TMP_DIR/pre").apply { mkdirs() }
        val preRestore = try {
            createPreRestoreBackup(preDir, lanTransfer)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ReturnData().setErrorMsg(
                "恢复前备份失败，已取消恢复：${e.localizedMessage ?: "生成备份失败"}"
            )
        }
        // 清理旧备份时排除本次生成的这一份：它是恢复失败后自动回滚的唯一依据
        preDir.listFiles()
            ?.filter { it != preRestore.file }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(PRE_RESTORE_KEEP - 1)
            ?.forEach { it.delete() }
        try {
            Restore.restoreOrThrow(appCtx, Uri.fromFile(zip), lanTransfer = lanTransfer, uncancellable = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return rollbackFailedRestore(preRestore, e)
        }
        // 默认不重启；只有调用方显式要求、应用在前台且 MCP 服务未运行时才尽力拉起
        val skipReason = RestoreRequest.restartSkipReason(
            requested = restart,
            appForeground = LifecycleHelp.getTopActivity() != null,
            mcpServiceRunning = McpService.isRun,
        )
        val restartScheduled = restart && skipReason == null && scheduleRestart()
        val data = mutableMapOf<String, Any>(
            "restored" to true,
            "needRestart" to true,
            "restartScheduled" to restartScheduled,
            "mode" to if (lanTransfer) "lan" else "full",
            "preRestoreMode" to preRestore.mode,
            "preRestoreBackupDir" to preDir.absolutePath,
        )
        if (restart && !restartScheduled) {
            data["restartSkipped"] = skipReason ?: "unknown"
        }
        return ReturnData().setData(data)
    }

    /** 恢复前备份：[file] 是备份包，[lanMode] 表示回滚时应按局域网语义恢复 */
    private class PreRestoreBackup(val file: File, val mode: String) {
        val lanMode: Boolean get() = RestoreRequest.rollbackUsesLan(mode)
    }

    /**
     * 恢复执行出错后的自动回滚（v2 D3：失败不得破坏现有数据）。
     *
     * Restore 自身已经保证出错时的状态：数据表在同一个数据库事务内写入，提交之前出错或被取消时
     * 保持恢复前的状态；已应用的媒体、配置文件与偏好由恢复过程中登记的快照还原。
     * 因此走到这里时数据已经是恢复前的状态，这里再用恢复前备份按恢复流程把同样的内容重新写一遍，
     * 作为第二道保险。它是合并写入，恢复前备份里没有的条目不会被删除，
     * 覆盖范围与边界见 api.md「备份与恢复」。
     * 回滚失败时保留恢复前备份并在错误信息中给出其路径，由调用方手动恢复。
     */
    private suspend fun rollbackFailedRestore(preRestore: PreRestoreBackup, cause: Exception): ReturnData {
        val causeText = cause.localizedMessage ?: "未知错误"
        val rollbackError = try {
            // 等待锁与执行回滚都不响应取消：客户端断开后回滚仍要完成
            withContext(NonCancellable) {
                Restore.rollbackOrThrow(
                    appCtx,
                    Uri.fromFile(preRestore.file),
                    lanTransfer = preRestore.lanMode,
                )
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.put("恢复失败后自动回滚出错\n${e.localizedMessage}", e)
            e.localizedMessage ?: "未知错误"
        }
        return if (rollbackError == null) {
            ReturnData().setErrorMsg(
                "恢复出错：$causeText；已用恢复前备份回滚，数据表为整体事务写入，回滚范围见接口文档" +
                    "（恢复前备份位于 ${preRestore.file.parentFile?.absolutePath}）"
            )
        } else {
            ReturnData().setErrorMsg(
                "恢复出错：$causeText；自动回滚未完成：$rollbackError，" +
                    "请立即用恢复前备份手动恢复：${preRestore.file.absolutePath}"
            )
        }
    }

    /** 生成 pre-restore 备份；full 模式失败（如未设置备份密码）时回退到局域网语义 */
    private suspend fun createPreRestoreBackup(preDir: File, lanTransfer: Boolean): PreRestoreBackup {
        val target = File(preDir, "pre-restore-${System.currentTimeMillis()}.zip")
        if (lanTransfer) {
            copyLanBackup(target)
            return PreRestoreBackup(target, "lan")
        }
        val tmpDir = File(appCtx.cacheDir, "$RESTORE_TMP_DIR/full-${UUID.randomUUID()}")
            .apply { mkdirs() }
        return try {
            Backup.backupLocked(appCtx, tmpDir.absolutePath, uploadWebDav = false)
            val produced = tmpDir.listFiles()
                ?.firstOrNull { it.isFile && it.extension.equals("zip", true) }
                ?: error("生成完整备份失败")
            produced.copyTo(target, overwrite = true)
            PreRestoreBackup(target, "full")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            copyLanBackup(target)
            PreRestoreBackup(target, "lan_fallback")
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private suspend fun copyLanBackup(target: File) {
        val pre = Backup.backupForLanTransferLocked(appCtx)
        try {
            pre.copyTo(target, overwrite = true)
        } finally {
            pre.parentFile?.deleteRecursively()
        }
    }

    private fun downloadZip(url: String, target: File) {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 60_000
            connection.instanceFollowRedirects = true
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        check(total <= MAX_RESTORE_BYTES) { "备份文件超过 512MB" }
                        output.write(buffer, 0, read)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    /** 恢复后尽力重启：延迟 3 秒后复用应用既有的重启流程；期间退到后台或 MCP 被拉起则放弃 */
    private fun scheduleRestart(): Boolean {
        Handler(Looper.getMainLooper()).postDelayed({
            // 这 3 秒内被切到后台或 MCP 服务又被拉起就不重启，避免“杀了拉不起来”或切断会话
            if (LifecycleHelp.getTopActivity() == null || McpService.isRun) return@postDelayed
            appCtx.restart()
        }, RESTART_DELAY_MS)
        return true
    }

    companion object {
        private const val TAG = "HttpServer"
        private const val JSON_MIME = "application/json; charset=utf-8"
        private const val RESTORE_TMP_DIR = "web_restore"
        private const val LAN_BACKUP_SEND_DIR = "lan_backup/send"
        private const val PRE_RESTORE_KEEP = 3
        private const val MAX_RESTORE_BYTES = 512L * 1024 * 1024
        private const val STALE_EXPORT_DIR_MILLIS = 3_600_000L
        private const val RESTART_DELAY_MS = 3_000L
        /** Web 恢复的压缩包上限：条目数与解压后总字节数（防压缩炸弹；比局域网直传放宽，避免误拒大型书库） */
        private const val WEB_RESTORE_MAX_ENTRIES = 50_000
        private const val WEB_RESTORE_MAX_UNCOMPRESSED_BYTES = 2L * 1024 * 1024 * 1024
        private const val VUE_CONTENT_SECURITY_POLICY =
            "default-src 'self' data: blob:; " +
                "script-src 'self'; style-src 'self' 'unsafe-inline'; " +
                "img-src * data: blob:; font-src 'self' data: http: https:; " +
                "connect-src * ws: wss:; frame-src 'self' http: https:; " +
                "object-src 'none'; base-uri 'self'"
        private const val LEGACY_REVIEW_RESOURCE_POLICY =
            "default-src 'none'; " +
                "script-src 'unsafe-inline' 'unsafe-eval'; " +
                "style-src 'unsafe-inline'; img-src http: https: data: blob:; " +
                "media-src http: https: data: blob:; font-src http: https: data:; " +
                "connect-src 'none'; object-src 'none'; base-uri http: https:; " +
                "form-action 'none'"
        private val PROTECTED_SOURCE_WRITE_ROUTES = setOf(
            "/startBookSourceCheck",
            "/stopBookSourceCheck",
            "/saveBookSource",
            "/saveBookSources",
            "/deleteBookSources",
            "/saveRssSource",
            "/saveRssSources",
            "/deleteRssSources",
            "/saveReplaceRule",
            "/deleteReplaceRule",
            "/testReplaceRule",
            "/openLegacyReview",
            "/runLegacyReview",
        )
        private val PROTECTED_HTTP_LOG_READ_ROUTES = setOf(
            "/getBookSourceCheckStates",
            "/getBookSourcesForManagement",
            "/getHttpLogs",
            "/getHttpLog",
        )
    }

    private fun Response.addWebHeaders(origin: String?, uri: String) {
        addHeader("X-Content-Type-Options", "nosniff")
        origin?.let { addHeader("Access-Control-Allow-Origin", it) }
        if (
            uri in PROTECTED_HTTP_LOG_READ_ROUTES ||
            uri == "/getJsSourceApiTokenRequired" ||
            ApiRoutes.requiresToken(uri) ||
            PackRoutes.isPackPath(uri)
        ) {
            addHeader("Cache-Control", "no-store")
        }
        if (uri.startsWith("/vue/") && uri.endsWith(".html")) {
            addHeader("Cache-Control", "no-cache")
            addHeader("Content-Security-Policy", VUE_CONTENT_SECURITY_POLICY)
        }
    }

    private fun legacyReviewPageResponse(
        page: ReviewController.LegacyReviewWebPage?,
        origin: String?,
    ): Response {
        val protectedHtml = page?.html?.let {
            val meta = "<meta http-equiv=\"Content-Security-Policy\" " +
                "content=\"$LEGACY_REVIEW_RESOURCE_POLICY\">"
            val head = it.indexOf("<head", ignoreCase = true)
            val headEnd = if (head >= 0) it.indexOf('>', head) else -1
            if (headEnd >= 0) it.substring(0, headEnd + 1) + meta + it.substring(headEnd + 1)
            else meta + it
        }
        return if (protectedHtml == null) {
            newFixedLengthResponse(
                Response.Status.NOT_FOUND,
                "text/plain; charset=utf-8",
                "旧评论会话无效或已过期"
            )
        } else {
            newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", protectedHtml)
        }.apply {
            addWebHeaders(origin, "/legacyReviewPage")
            addHeader("Cache-Control", "no-store")
            addHeader("Referrer-Policy", "no-referrer")
            addHeader(
                "Content-Security-Policy",
                "sandbox allow-scripts allow-modals; $LEGACY_REVIEW_RESOURCE_POLICY; " +
                    "frame-ancestors ${allowedFrameAncestor(page?.frameOrigin)}"
            )
        }
    }

    private fun allowedFrameAncestor(origin: String?): String {
        val uri = origin?.let { runCatching { URI(it) }.getOrNull() } ?: return "'self'"
        if (uri.scheme !in setOf("http", "https") ||
            uri.rawAuthority.isNullOrBlank() ||
            !uri.rawUserInfo.isNullOrBlank() ||
            !uri.rawPath.isNullOrBlank() ||
            uri.rawQuery != null ||
            uri.rawFragment != null
        ) {
            return "'self'"
        }
        return "${uri.scheme}://${uri.rawAuthority}"
    }

}
