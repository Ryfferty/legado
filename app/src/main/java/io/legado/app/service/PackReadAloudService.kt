package io.legado.app.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.net.Uri
import android.util.Base64
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.config.AppConfig
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.pack.PackHost
import io.legado.app.help.pack.PackTtsAudioPayload
import io.legado.app.help.pack.PackTtsResolution
import io.legado.app.help.pack.PackTtsUnavailableReason
import io.legado.app.help.pack.packTtsDataFile
import io.legado.app.help.pack.parsePackTtsAudioPayload
import io.legado.app.help.pack.parsePackTtsSelection
import io.legado.app.help.pack.resolvePackTtsEngine
import io.legado.app.help.pack.unwrapPackTtsSelection
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.servicePendingIntent
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.TtsEngineSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** 单次合成调用的超时；框架的硬上限是 30s，这里按硬上限申请。 */
private const val PACK_TTS_CALL_TIMEOUT_MS = 30_000L

private const val PACK_TTS_MEDIA_ID_PREFIX = "pack-tts:"

/** 合成结果与包内音频文件的读取上限，防止异常包把整章音频塞进内存。 */
private const val MAX_PACK_TTS_AUDIO_BYTES = 16L * 1024 * 1024

/** 预取上限，避免包 worker 在暂停时无限合成。 */
private const val MAX_PACK_TTS_QUEUE = 12

private data class PackTtsEngineTarget(
    val info: PackInfo,
    val engine: TtsEngineSpec,
)

/**
 * 扩展包朗读服务。
 *
 * 每一段文本都通过宿主直调（`PackCaller.Host` + `PackEntryPoint.DirectCommand`）
 * 执行 manifest `ttsEngines[].command`，命令返回 `audioBase64` 或包内 `data/`
 * 相对路径；宿主把音频落到缓存临时文件，再交给既有的 ExoPlayer 播放链。
 *
 * 引擎缺失/包被停用/合成失败一律显式红牌并暂停朗读，绝不回落系统 TTS。
 */
@SuppressLint("UnsafeOptInUsageError")
class PackReadAloudService : BaseReadAloudService(), Player.Listener {

    private val exoPlayer: ExoPlayer by lazy {
        ExoPlayer.Builder(this).build()
    }
    private val ttsFolderPath: String by lazy {
        cacheDir.absolutePath + File.separator + "packTTS" + File.separator
    }
    private val playbackSessionId = AtomicLong()
    private var playJob: Coroutine<*>? = null
    private var progressJob: Job? = null
    private var speechRate: Int = AppConfig.speechRatePlay + 5
    private var playErrorNo = 0

    /**
     * 生产协程是否已经把本章所有段落入队。合成慢于播放时播放器会先到 STATE_ENDED，
     * 此时不能把它当成“本章读完”，否则会跳过尚未入队的段落。
     */
    @Volatile
    private var producerFinished = false

    override fun onCreate() {
        super.onCreate()
        exoPlayer.addListener(this)
    }

    override fun onDestroy() {
        playStop()
        super.onDestroy()
        exoPlayer.release()
        Coroutine.async {
            val cutoff = System.currentTimeMillis() - 10 * 60 * 1000L
            File(ttsFolderPath).listFiles()?.forEach { file ->
                if (file.lastModified() < cutoff) {
                    file.delete()
                }
            }
        }
    }

    override fun play() {
        if (paragraphMode && paragraphWaitingForChapter) return
        pageChanged = false
        playStop()
        if (!requestFocus()) return
        if (contentList.isEmpty()) {
            AppLog.putDebug("朗读列表为空")
            ReadBook.readAloud()
            return
        }
        super.play()
        val sessionId = startPlaybackSession()
        val startIndex = nowSpeak
        val startPos = paragraphStartPos
        val queuedContent = contentList
        producerFinished = false
        playJob = execute {
            val target = try {
                resolveTarget()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                reportFailure(error.localizedMessage ?: "扩展包朗读引擎不可用")
                return@execute
            }
            try {
                for (index in startIndex until queuedContent.size) {
                    ensureActive()
                    if (!isSessionActive(sessionId)) return@execute
                    val content = queuedContent[index]
                    val text = if (index == startIndex && startPos > 0) {
                        content.substring(startPos.coerceAtMost(content.length))
                    } else {
                        content
                    }
                    val speakText = text.replace(AppPattern.notReadAloudRegex, "")
                    val audioFile = if (speakText.isEmpty()) {
                        silentAudioFile()
                    } else {
                        synthesize(target, speakText)
                    }
                    awaitQueueSlot(sessionId)
                    enqueueMediaItem(sessionId, audioFile, index)
                }
            } finally {
                producerFinished = true
            }
        }.onError {
            if (it !is CancellationException && isSessionActive(sessionId)) {
                reportFailure("扩展包朗读出错\n${it.localizedMessage}")
            }
        }
    }

    override fun playStop() {
        playbackSessionId.incrementAndGet()
        producerFinished = true
        playJob?.cancel()
        playJob = null
        progressJob?.cancel()
        progressJob = null
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
    }

    override fun pauseReadAloud(abandonFocus: Boolean) {
        super.pauseReadAloud(abandonFocus)
        kotlin.runCatching {
            progressJob?.cancel()
            exoPlayer.pause()
        }
    }

    override fun resumeReadAloud() {
        super.resumeReadAloud()
        kotlin.runCatching {
            if (pageChanged) {
                play()
            } else {
                exoPlayer.play()
                upPlayPos()
            }
        }
    }

    override fun upSpeechRate(reset: Boolean) {
        playStop()
        speechRate = AppConfig.speechRatePlay + 5
        if (paragraphMode && paragraphWaitingForChapter) return
        play()
    }

    private fun resolveTarget(): PackTtsEngineTarget {
        val raw = ReadAloud.ttsEngine
        // 持久化值可能是 SelectItem JSON（选择界面保存格式），必须先解包再解析，
        // 与 ReadAloud.getReadAloudClass 的分派判定保持同一入口。
        val selection = parsePackTtsSelection(unwrapPackTtsSelection(raw))
            ?: throw NoStackTraceException("扩展包朗读引擎选择值无效：${raw ?: "null"}")
        // 首次访问 manager 会在包目录上做恢复扫描，必须留在 IO 线程。
        val infos = PackHost.manager.list()
        return when (val resolution = resolvePackTtsEngine(infos, selection)) {
            is PackTtsResolution.Ready -> PackTtsEngineTarget(resolution.info, resolution.engine)
            is PackTtsResolution.Unavailable -> throw NoStackTraceException(
                unavailableMessage(selection.packId, selection.engineName, resolution.reason)
            )
        }
    }

    private fun unavailableMessage(
        packId: String,
        engineName: String,
        reason: PackTtsUnavailableReason,
    ): String = when (reason) {
        PackTtsUnavailableReason.NOT_INSTALLED ->
            "扩展包 $packId 未安装，无法朗读"

        PackTtsUnavailableReason.DISABLED ->
            "扩展包 $packId 已停用，无法朗读"

        PackTtsUnavailableReason.NEEDS_RESTART ->
            "扩展包 $packId 需要重启应用后重新启用"

        PackTtsUnavailableReason.ENGINE_MISSING ->
            "扩展包 $packId 未声明朗读引擎 $engineName"
    }

    private suspend fun synthesize(target: PackTtsEngineTarget, speakText: String): File {
        val cacheFile = cachedAudioFile(target, speakText)
        if (cacheFile.isFile && cacheFile.length() > 0) return cacheFile
        val argJson = buildJsonObject {
            put("text", speakText)
            put("speechRate", speechRate)
        }.toString()
        val invocation = PackInvocation(
            expectedRef = target.info.ref,
            entry = PackEntryPoint.DirectCommand(target.engine.command),
            argJson = argJson,
            caller = PackCaller.Host,
            timeoutMs = PACK_TTS_CALL_TIMEOUT_MS,
        )
        val result = runInterruptible {
            PackHost.manager.invokeBlocking(invocation)
        }
        if (result.isError) {
            throw NoStackTraceException(
                "扩展包朗读合成失败 [${result.code}] ${result.message ?: target.engine.name}"
            )
        }
        val payload = parsePackTtsAudioPayload(result.dataJson)
        writeAudioCache(target, payload, cacheFile)
        return cacheFile
    }

    private fun writeAudioCache(
        target: PackTtsEngineTarget,
        payload: PackTtsAudioPayload,
        cacheFile: File,
    ) {
        cacheFile.parentFile?.mkdirs()
        val temp = File(cacheFile.parentFile, cacheFile.name + ".tmp")
        try {
            when (payload) {
                is PackTtsAudioPayload.Base64 -> {
                    val bytes = try {
                        Base64.decode(payload.data, Base64.DEFAULT)
                    } catch (error: IllegalArgumentException) {
                        throw NoStackTraceException(
                            "扩展包朗读返回的 audioBase64 无法解码：${error.localizedMessage}"
                        )
                    }
                    if (bytes.isEmpty()) {
                        throw NoStackTraceException("扩展包朗读返回了空音频")
                    }
                    if (bytes.size > MAX_PACK_TTS_AUDIO_BYTES) {
                        throw NoStackTraceException("扩展包朗读返回的音频超过 ${MAX_PACK_TTS_AUDIO_BYTES} 字节上限")
                    }
                    temp.writeBytes(bytes)
                }

                is PackTtsAudioPayload.DataFile -> copyDataFile(target, payload.relativePath, temp)
            }
            if (temp.length() <= 0) {
                throw NoStackTraceException("扩展包朗读返回了空音频")
            }
            if (!temp.renameTo(cacheFile)) {
                temp.copyTo(cacheFile, overwrite = true)
                temp.delete()
            }
        } catch (error: Exception) {
            temp.delete()
            throw error
        }
    }

    private fun copyDataFile(target: PackTtsEngineTarget, relativePath: String, dest: File) {
        val source = try {
            packTtsDataFile(PackHost.packsRoot, target.info.ref.id.value, relativePath)
        } catch (error: IllegalArgumentException) {
            throw NoStackTraceException(error.message ?: "扩展包朗读文件路径非法")
        }
        if (!source.isFile || source.length() <= 0) {
            throw NoStackTraceException("扩展包朗读音频文件不存在：$relativePath")
        }
        if (source.length() > MAX_PACK_TTS_AUDIO_BYTES) {
            throw NoStackTraceException("扩展包朗读音频超过 ${MAX_PACK_TTS_AUDIO_BYTES} 字节上限")
        }
        source.inputStream().use { input ->
            dest.outputStream().use { output ->
                input.copyTo(output)
            }
        }
    }

    private fun cachedAudioFile(target: PackTtsEngineTarget, speakText: String): File {
        // revision 参与身份：升级/换引擎后不会复用旧音频。
        val identity = buildString {
            append(target.info.ref.id.value).append('|')
            append(target.engine.name).append('|')
            append(target.info.ref.revision.value).append('|')
            append(speechRate).append('|')
            append(speakText)
        }
        return File("$ttsFolderPath${MD5Utils.md5Encode16(identity)}.audio")
    }

    private fun silentAudioFile(): File {
        val file = File("${ttsFolderPath}silent_500.wav")
        if (!file.isFile || file.length() == 0L) {
            file.parentFile?.mkdirs()
            file.writeBytes(generateSilentWavBytes(500))
        }
        return file
    }

    private suspend fun awaitQueueSlot(sessionId: Long) {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!isSessionActive(sessionId)) {
                throw CancellationException("Pack TTS playback session is no longer current")
            }
            val count = withContext(Main) { exoPlayer.mediaItemCount }
            if (count < MAX_PACK_TTS_QUEUE) return
            delay(80L)
        }
    }

    private suspend fun enqueueMediaItem(sessionId: Long, file: File, index: Int) {
        withContext(Main) {
            if (!isSessionActive(sessionId)) return@withContext
            exoPlayer.addMediaItem(
                MediaItem.Builder()
                    .setUri(Uri.fromFile(file))
                    .setMediaId("$PACK_TTS_MEDIA_ID_PREFIX$sessionId:$index")
                    .build()
            )
            if (exoPlayer.playbackState == Player.STATE_IDLE ||
                exoPlayer.playbackState == Player.STATE_ENDED
            ) {
                exoPlayer.prepare()
            }
        }
    }

    private fun updateNextPos() {
        if (paragraphMode) {
            paragraphFinished(nowSpeak)
            return
        }
        val content = contentList.getOrNull(nowSpeak) ?: return
        readAloudNumber += content.length + 1 - paragraphStartPos
        paragraphStartPos = 0
        if (nowSpeak < contentList.lastIndex) {
            nowSpeak++
        } else {
            nextChapter(auto = true)
        }
    }

    private fun upPlayPos() {
        progressJob?.cancel()
        if (paragraphMode) {
            val index = exoPlayer.currentMediaItem?.mediaId
                ?.substringAfterLast(':')
                ?.toIntOrNull()
            if (!pause && index != null && isCurrentSessionMediaItem(exoPlayer.currentMediaItem)) {
                paragraphStarted(index)
            }
            return
        }
        val chapter = textChapter ?: return
        progressJob = lifecycleScope.launch {
            upTtsProgress(readAloudNumber)
            if (exoPlayer.duration <= 0) {
                return@launch
            }
            val speakTextLength = contentList.getOrNull(nowSpeak)?.length ?: return@launch
            if (speakTextLength <= 0) {
                return@launch
            }
            val sleep = exoPlayer.duration / speakTextLength
            val start = speakTextLength * exoPlayer.currentPosition / exoPlayer.duration
            for (i in start..speakTextLength) {
                if (pageIndex + 1 < chapter.pageSize &&
                    readAloudNumber + i > chapter.getReadLength(pageIndex + 1)
                ) {
                    pageIndex++
                    ReadBook.moveToNextPage(syncReadAloudFollow = true)
                    upTtsProgress(readAloudNumber + i.toInt())
                }
                delay(sleep)
            }
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        when (playbackState) {
            Player.STATE_READY -> {
                if (pause) return
                if (!isCurrentSessionMediaItem(exoPlayer.currentMediaItem)) return
                exoPlayer.play()
                upPlayPos()
            }

            Player.STATE_ENDED -> {
                if (!isCurrentSessionMediaItem(exoPlayer.currentMediaItem)) return
                // 合成尚未完成时队列可能短暂为空；等下一段入队即可继续。
                if (!producerFinished) return
                playErrorNo = 0
                exoPlayer.stop()
                exoPlayer.clearMediaItems()
                updateNextPos()
            }
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) return
        if (!isCurrentSessionMediaItem(mediaItem)) return
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
            playErrorNo = 0
        }
        trimPlayedMediaItems()
        if (!paragraphMode) updateNextPos()
        upPlayPos()
    }

    override fun onPlayerError(error: PlaybackException) {
        val mediaItem = exoPlayer.currentMediaItem ?: return
        if (!isCurrentSessionMediaItem(mediaItem)) return
        contentList.getOrNull(nowSpeak)?.let {
            AppLog.put("朗读错误\n$it", error)
        } ?: AppLog.put("朗读错误", error)
        deleteCurrentAudioFile()
        trimPlayedMediaItems()
        playErrorNo++
        if (playErrorNo >= 5) {
            AppLog.put("朗读连续5次错误, 最后一次错误代码(${error.localizedMessage})", error, true)
            pauseReadAloud()
        } else if (exoPlayer.hasNextMediaItem()) {
            exoPlayer.seekToNextMediaItem()
            exoPlayer.prepare()
        } else {
            exoPlayer.clearMediaItems()
            updateNextPos()
        }
    }

    private fun deleteCurrentAudioFile() {
        val path = exoPlayer.currentMediaItem?.localConfiguration?.uri?.path ?: return
        File(path).delete()
    }

    private fun trimPlayedMediaItems() {
        val currentIndex = exoPlayer.currentMediaItemIndex
        if (currentIndex > 0) {
            exoPlayer.removeMediaItems(0, currentIndex)
        }
    }

    private fun isCurrentSessionMediaItem(mediaItem: MediaItem?): Boolean {
        val mediaId = mediaItem?.mediaId ?: return false
        if (!mediaId.startsWith(PACK_TTS_MEDIA_ID_PREFIX)) return false
        return mediaId.removePrefix(PACK_TTS_MEDIA_ID_PREFIX)
            .substringBefore(':')
            .toLongOrNull() == playbackSessionId.get()
    }

    private fun startPlaybackSession(): Long = playbackSessionId.incrementAndGet()

    private fun isSessionActive(sessionId: Long): Boolean = playbackSessionId.get() == sessionId

    private fun reportFailure(message: String) {
        AppLog.put(message, null, true)
        lifecycleScope.launch(Main) {
            playStop()
            if (!pause) {
                pauseReadAloud()
            }
        }
    }

    override fun aloudServicePendingIntent(actionStr: String): PendingIntent? {
        return servicePendingIntent<PackReadAloudService>(actionStr)
    }
}