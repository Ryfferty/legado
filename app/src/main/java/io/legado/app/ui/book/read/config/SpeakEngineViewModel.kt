package io.legado.app.ui.book.read.config

import android.app.Application
import android.speech.tts.TextToSpeech
import io.legado.app.base.BaseViewModel
import io.legado.app.help.DefaultData
import io.legado.app.help.pack.PackHost
import io.legado.app.help.pack.PackTtsEngineOption
import io.legado.app.help.pack.packTtsEngineOptions

class SpeakEngineViewModel(application: Application) : BaseViewModel(application) {

    val sysEngines: List<TextToSpeech.EngineInfo> by lazy {
        val tts = TextToSpeech(context, null)
        val engines = tts.engines
        tts.shutdown()
        engines
    }

    /**
     * 必须在 IO 线程调用：首次访问 PackHost.manager 会扫描 packs 目录，
     * 不能沿用 [sysEngines] 那种在主线程上的 by lazy 模式。
     */
    fun loadPackTtsEngines(): List<PackTtsEngineOption> =
        packTtsEngineOptions(PackHost.manager.list())

    fun importDefault() {
        execute {
            DefaultData.importDefaultHttpTTS()
        }
    }

}