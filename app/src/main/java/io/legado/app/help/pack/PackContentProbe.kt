package io.legado.app.help.pack

import io.legado.pack.api.PackArchiveSpec
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile

/**
 * 扩展包内容探测：只判断“像不像包”，不复制 manifest 校验。
 *
 * 路由层用它把用户显式打开/分享的文件分流到既有导入确认管线；
 * 合法性（manifest、组件文件、路径包含性等）仍由 `PackImporter` 在
 * `prepareImport` 阶段判定。探测规则与导入器保持一致：
 *
 * * ZIP：前两字节为 `PK`，且 ZIP 根条目 `pack.json` 存在
 *   （对应 `PackImporter.detectFormat` 与 `PackZipArchive` 的根条目要求）；
 * * 单文件 JS：跳过全部空白行后的第一个非空行，去掉行首 BOM 与首尾空白后
 *   等于 `// ==Pack==`（对应 `PackManifestParser.parseUserScript`）。空白行
 *   不限长度，首行也不限长度——导入器会 trim 整行后比较，探测不能因为
 *   “行很长”或“前缀空白很多”就判为确定非包。
 *
 * 扫描仍有总上限 [MAX_HEADER_SCAN_CHARS]：超过上限且仍未得出结论时返回
 * [Kind.AMBIGUOUS]，表示“探测受限、无法确定”，而不是 [Kind.OTHER]。
 * 两者必须区分：导入器可能接受包头位于超限位置的合法包，如果探测把这种
 * 文件判为非包，`.js` 路由会把它交给书源导入，在扩展包确认与授权之前执行
 * 正文。路由层对 [Kind.AMBIGUOUS] 按候选包处理，由导入器给出最终结论。
 */
internal object PackContentProbe {

    const val ZIP_MANIFEST_ENTRY = PackArchiveSpec.ZIP_MANIFEST_ENTRY
    const val USERSCRIPT_HEADER = PackArchiveSpec.USERSCRIPT_HEADER_START
    const val MAX_HEADER_SCAN_CHARS = 64 * 1024

    private const val SIGNATURE_MARK_LIMIT = 4
    private const val HEADER_BOM = '\uFEFF'

    enum class Kind {
        ZIP,

        USERSCRIPT,

        /**
         * 扫描上限内无法判定；文件仍可能是合法单文件包。路由必须按包
         * 处理（进入导入确认管线），不能走书源/书籍导入。
         */
        AMBIGUOUS,

        OTHER,
    }

    /**
     * 流式探测。返回 [Kind.ZIP] 只代表存在 ZIP 签名，是否带根
     * `pack.json` 需要调用方可寻址地检查归档目录（见 [hasRootManifest]）；
     * 内容 URI 由调用方通过归档列表确认。
     *
     * 读取失败返回 [Kind.AMBIGUOUS]：无法确认内容时不把文件判成“确定
     * 不是包”，避免下游按扩展名执行未确认的内容。
     */
    fun probeStream(input: InputStream): Kind {
        val stream = if (input is BufferedInputStream) input else BufferedInputStream(input)
        val first: Int
        val second: Int
        try {
            stream.mark(SIGNATURE_MARK_LIMIT)
            first = stream.read()
            second = stream.read()
            stream.reset()
        } catch (_: IOException) {
            return Kind.AMBIGUOUS
        }
        return if (first == 'P'.code && second == 'K'.code) {
            Kind.ZIP
        } else {
            hasUserScriptHeader(stream)
        }
    }

    /** 本地文件探测：ZIP 会进一步确认根 `pack.json`。 */
    fun probeFile(file: File): Kind = try {
        val kind = file.inputStream().use { probeStream(it) }
        if (kind == Kind.ZIP && !hasRootManifest(file)) Kind.OTHER else kind
    } catch (_: Exception) {
        // 读不了就无法确认；不要据此判定“不是包”。
        Kind.AMBIGUOUS
    }

    /** ZIP 是否包含根条目 `pack.json`；损坏/不可读的归档按“不是包”处理。 */
    fun hasRootManifest(file: File): Boolean = try {
        ZipFile(file).use { zip ->
            zip.getEntry(ZIP_MANIFEST_ENTRY)?.isDirectory == false
        }
    } catch (_: Exception) {
        false
    }

    /**
     * 流式判断第一个非空行是否等于包头。
     *
     * 只把 `\n` 当行分隔符，与 `PackManifestParser` 的 `source.split('\n')`
     * 保持一致；行尾 `\r` 与行内其它空白由同一套 trim 语义处理。匹配过程
     * 只保留常量状态（是否已匹配包头、匹配位置），因此一行有多长都不需要
     * 缓存整行；真正的上限是总扫描字符数。
     *
     * * 第一个非空行去掉空白/BOM 后确定不等于包头 → [Kind.OTHER]；
     * * 确定等于包头 → [Kind.USERSCRIPT]；
     * * 扫描到总上限仍未走完该行或仍只有空白 → [Kind.AMBIGUOUS]。
     */
    private fun hasUserScriptHeader(input: InputStream): Kind {
        val reader = InputStreamReader(input, StandardCharsets.UTF_8)
        val buffer = CharArray(4096)
        var scanned = 0
        var state = LineState.START
        var matchIndex = 0
        while (true) {
            val read = try {
                reader.read(buffer)
            } catch (_: IOException) {
                return Kind.AMBIGUOUS
            }
            if (read < 0) return finishHeaderScan(state)
            for (index in 0 until read) {
                if (scanned >= MAX_HEADER_SCAN_CHARS) return Kind.AMBIGUOUS
                scanned++
                val char = buffer[index]
                when (state) {
                    LineState.START -> when {
                        char == '\n' -> Unit
                        char.isWhitespace() -> Unit
                        char == HEADER_BOM -> state = LineState.AFTER_BOM
                        char == USERSCRIPT_HEADER[0] -> {
                            matchIndex = 1
                            state = LineState.MATCHING
                        }

                        else -> return Kind.OTHER
                    }

                    LineState.AFTER_BOM -> when {
                        char == '\n' -> state = LineState.START
                        char.isWhitespace() -> Unit
                        char == USERSCRIPT_HEADER[0] -> {
                            matchIndex = 1
                            state = LineState.MATCHING
                        }

                        else -> return Kind.OTHER
                    }

                    LineState.MATCHING -> when {
                        // 行在包头匹配完成前结束：该行的 trim 结果不是包头。
                        char == '\n' -> return Kind.OTHER
                        char == USERSCRIPT_HEADER[matchIndex] -> {
                            matchIndex++
                            if (matchIndex == USERSCRIPT_HEADER.length) {
                                state = LineState.TRAILING
                            }
                        }

                        else -> return Kind.OTHER
                    }

                    LineState.TRAILING -> when {
                        // 包头之后直到行尾都必须是空白，才算整行 trim 后等于包头。
                        char == '\n' -> return Kind.USERSCRIPT
                        char.isWhitespace() -> Unit
                        else -> return Kind.OTHER
                    }
                }
            }
        }
    }

    private fun finishHeaderScan(state: LineState): Kind = when (state) {
        // 文件在包头行之后结束，行尾空白不影响 trim 结果。
        LineState.TRAILING -> Kind.USERSCRIPT
        // 只有空白行、只匹配了包头前缀，或 BOM 后没有内容：都不是完整包头。
        LineState.START, LineState.AFTER_BOM, LineState.MATCHING -> Kind.OTHER
    }

    private enum class LineState {
        START,
        AFTER_BOM,
        MATCHING,
        TRAILING,
    }
}