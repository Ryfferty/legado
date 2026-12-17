package io.legado.pack.api

/**
 * 只读、进程内、point-in-time 的单包计量快照（X3 live 面）。
 *
 * 与 SelfTestReport.metrics（自检差量，api/PackResults.kt:88 PackMetrics）是两个口径：
 * 本快照是当前 record 的 live 累计读，不进入自检差量、不持久化。
 * 各子项在各自锁/文件系统下分别读取，非全局原子；计数仅覆盖框架中介路径。
 */
class PackMetricsSnapshot(
    val schemaVersion: Int,
    val ref: PackRef,
    /** 管理器作用域内 record 替换代数；进程重启归零。 */
    val recordGeneration: Long,
    val counters: Counters,
    val kv: KvUsage,
    val worker: WorkerState,
    val httpCache: HttpCacheSnapshot,
    val jsCache: JsCacheSnapshot?,
    val dexCache: DexCacheSnapshot?,
    notes: List<String>,
    limitations: List<String>,
) {
    val notes: List<String> = immutableList(notes)
    val limitations: List<String> = immutableList(limitations)

    init {
        require(schemaVersion >= 1) { "schemaVersion must be >= 1" }
        require(recordGeneration >= 0L) { "recordGeneration must be >= 0" }
    }

    class Counters(
        val elapsedMs: Long,
        val workerCpuMs: Long?,
        /** workerCpuMs 为 null 时的原因；非 null 时必须为 null。 */
        val workerCpuReason: String?,
        val networkBytesIn: Long,
        val networkBytesOut: Long,
        val logBytes: Long,
        val queueRejectedCount: Long,
        val timeoutCount: Long,
        val overflow: Boolean,
    ) {
        init {
            require(elapsedMs >= 0L) { "elapsedMs must be >= 0" }
            require(workerCpuMs == null || workerCpuMs >= 0L) { "workerCpuMs must be >= 0" }
            require(workerCpuMs == null || workerCpuReason == null) {
                "workerCpuReason must be null when workerCpuMs is present"
            }
            require(networkBytesIn >= 0L) { "networkBytesIn must be >= 0" }
            require(networkBytesOut >= 0L) { "networkBytesOut must be >= 0" }
            require(logBytes >= 0L) { "logBytes must be >= 0" }
            require(queueRejectedCount >= 0L) { "queueRejectedCount must be >= 0" }
            require(timeoutCount >= 0L) { "timeoutCount must be >= 0" }
        }
    }

    /** usedBytes 权威口径＝已提交 `.kv` 文件总长（含 key/格式头），不含 tmp/bak。 */
    class KvUsage(val usedBytes: Long, val limitBytes: Long, val basis: String) {
        init {
            require(usedBytes >= 0L) { "usedBytes must be >= 0" }
            require(limitBytes >= 0L) { "limitBytes must be >= 0" }
            require(basis.isNotBlank()) { "basis must not be blank" }
        }
    }

    class WorkerState(
        val queueDepth: Int,
        val queueCapacity: Int,
        val running: Boolean,
        val quarantined: Boolean,
    ) {
        init {
            require(queueDepth >= 0) { "queueDepth must be >= 0" }
            require(queueCapacity >= 0) { "queueCapacity must be >= 0" }
        }
    }

    /** HTTP 客户端缓存属于当前 (id, revision, epoch) 的 scope。 */
    class HttpCacheSnapshot(
        val scope: String,               // 固定 "pack-epoch"
        val proxyClientCount: Int,
        val proxyClientLimit: Int,       // 32（PackHttpClientImpl.MaxProxyClients）
        val directClientCreated: Boolean,
        val namedJarCount: Int,
        /** 数值全 0 且 reason="scope-not-initialized" 表示该包 scope 尚未创建（known empty，非伪装）。 */
        val reason: String?,
    ) {
        init {
            require(scope.isNotBlank()) { "scope must not be blank" }
            require(proxyClientCount >= 0) { "proxyClientCount must be >= 0" }
            require(proxyClientLimit >= 0) { "proxyClientLimit must be >= 0" }
            require(namedJarCount >= 0) { "namedJarCount must be >= 0" }
        }
    }

    /** JS 编译缓存是宿主级共享 provider 的进程内占用，不归属此包。 */
    class JsCacheSnapshot(
        val scope: String,               // 固定 "host-provider"
        val entries: Int,
        val sourceChars: Long,
        val maxEntries: Int,             // 32
        val maxSourceChars: Long,        // 8_388_608
        /** known-empty（provider 未初始化）时 reason="provider-not-initialized"。 */
        val reason: String?,
    ) {
        init {
            require(scope.isNotBlank()) { "scope must not be blank" }
            require(entries >= 0) { "entries must be >= 0" }
            require(sourceChars >= 0L) { "sourceChars must be >= 0" }
            require(maxEntries >= 0) { "maxEntries must be >= 0" }
            require(maxSourceChars >= 0L) { "maxSourceChars must be >= 0" }
        }
    }

    class DexCacheSnapshot(
        val scope: String,               // 固定 "host-provider"
        val loaders: Int,
        val maxLoaders: Int,             // 32
        val evictable: Boolean,          // 固定 false
        val reason: String?,
    ) {
        init {
            require(scope.isNotBlank()) { "scope must not be blank" }
            require(loaders >= 0) { "loaders must be >= 0" }
            require(maxLoaders >= 0) { "maxLoaders must be >= 0" }
        }
    }
}

/**
 * 只读窄接口（沿 PackDiagnosticsReader 的先例，api/PackDiagnostics.kt:16）：
 * 不执行包代码、不加载 runtime、不起 worker、不触发恢复、不写任何状态。
 * 返回 null 仅表示「包不存在」；读取失败抛 PackException(IO_FAILED)；读取期间
 * 包换代抛 PackException(CANCELLED)。禁止像旧 metrics(id) 那样对不存在包回空 0。
 */
interface PackMetricsReader {
    fun readMetrics(id: PackId): PackMetricsSnapshot?
}

/**
 * 可选宿主源：让宿主环境在「不触发 provider 惰性初始化」的前提下只读已初始化
 * provider 的缓存快照。AndroidPackHostEnvironment 实现；未实现的环境（JVM 测试
 * FakeEnvironment 等）由 manager 兜底为 null＋原因，不强迫任何现有实现改动。
 */
interface PackHostRuntimeMetricsSource {
    fun jsCacheMetrics(): PackMetricsSnapshot.JsCacheSnapshot
    fun dexCacheMetrics(): PackMetricsSnapshot.DexCacheSnapshot
}