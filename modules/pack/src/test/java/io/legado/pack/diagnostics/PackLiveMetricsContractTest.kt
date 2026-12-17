package io.legado.pack.diagnostics

import io.legado.pack.api.ComponentKind
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackExecutionPolicy
import io.legado.pack.api.PackHostEnvironment
import io.legado.pack.api.PackHostRuntimeMetricsSource
import io.legado.pack.api.PackId
import io.legado.pack.api.PackMetricsSnapshot
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackStorageLayout
import io.legado.pack.manager.DefaultPackManager
import io.legado.pack.manager.FakeEnvironment
import io.legado.pack.manager.FakeInstance
import io.legado.pack.manager.FakeRuntimeProvider
import io.legado.pack.manager.PackFixtures
import io.legado.pack.primitives.PackEpochGuard
import io.legado.pack.primitives.PackKeyValueStoreImpl
import io.legado.pack.registry.PackRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * X3 live 计量（readMetrics）的 JVM 契约：
 * 不存在包不伪装空 0、KV usedBytes＝committed 文件 stat、未调用不建线程、
 * 缓存未初始化显式 known-empty、读期间卸载→CANCELLED、读失败 IO_FAILED。
 */
class PackLiveMetricsContractTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var registry: PackRegistry
    private var manager: DefaultPackManager? = null

    @Before
    fun setUp() {
        root = temp.newFolder("packs")
        registry = PackRegistry()
    }

    @After
    fun tearDown() {
        manager?.close()
        registry.close()
    }

    private fun newManager(
        provider: FakeRuntimeProvider = FakeRuntimeProvider(),
        environment: PackHostEnvironment? = null,
        queueCapacity: Int = 2,
    ): DefaultPackManager {
        val env = environment ?: FakeEnvironment(root, mapOf(ComponentKind.JS to provider))
        val created = DefaultPackManager(
            env,
            registry,
            executionPolicy = PackExecutionPolicy(
                defaultTimeoutMs = 1_000,
                hardTimeoutMs = 5_000,
                queueCapacity = queueCapacity,
                closeTimeoutMs = 120,
            ),
        )
        manager = created
        return created
    }

    private fun store(
        id: PackId,
        limits: PackResourceLimits = PackResourceLimits(),
    ): PackKeyValueStoreImpl = PackKeyValueStoreImpl(
        layout = PackStorageLayout(root),
        id = id,
        limits = limits,
        guard = PackEpochGuard { true },
    )

    private fun manifestSums(kvDir: File): Long =
        kvDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".kv") }
            .sumOf { it.length() }

    @Test(timeout = 30_000)
    fun unknownPackReturnsNull() = runBlocking<Unit> {
        val created = newManager()
        assertNull(created.readMetrics(PackId.require("missing-pack")))
    }

    @Test(timeout = 30_000)
    fun emptyKvReportsZeroWithoutCreatingDirectory() = runBlocking<Unit> {
        val provider = FakeRuntimeProvider()
        val created = newManager(provider)
        val id = PackId.require("metrics-empty")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))
        val kvDir = File(File(root, id.value), "kv")
        // Install creates the pack skeleton; the metrics read itself must never mkdir.
        kvDir.deleteRecursively()
        assertFalse(kvDir.exists())

        val snapshot = created.readMetrics(id)!!

        assertEquals(0L, snapshot.kv.usedBytes)
        assertEquals(PackKeyValueStoreImpl.MAX_TOTAL_KV_BYTES, snapshot.kv.limitBytes)
        assertEquals("committed-kv-file-bytes", snapshot.kv.basis)
        assertFalse("readMetrics must never mkdir the kv directory", kvDir.exists())
        assertEquals("a metrics read must not load the runtime provider", 0, provider.loadCount.get())
    }

    @Test(timeout = 60_000)
    fun kvUsedBytesMatchesCommittedStatAcrossOverwriteDeleteAndInstances() = runBlocking<Unit> {
        val created = newManager()
        val id = PackId.require("metrics-kv")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))
        val kvDir = File(File(root, id.value), "kv")
        val warm = store(id)

        warm.put("键", "值 with UTF-8 ✓")
        warm.put("beta", "bb")
        assertEquals(manifestSums(kvDir), created.readMetrics(id)!!.kv.usedBytes)

        // Same-value overwrite: the atomically replaced file keeps its length.
        val beforeOverwrite = created.readMetrics(id)!!.kv.usedBytes
        warm.put("beta", "bb")
        assertEquals(beforeOverwrite, created.readMetrics(id)!!.kv.usedBytes)
        assertEquals(manifestSums(kvDir), created.readMetrics(id)!!.kv.usedBytes)

        // A second store instance on the same pack: live reads stay stat-authoritative.
        val second = store(id)
        second.put("gamma", "第三")
        assertEquals(manifestSums(kvDir), created.readMetrics(id)!!.kv.usedBytes)

        second.remove("键")
        assertEquals(manifestSums(kvDir), created.readMetrics(id)!!.kv.usedBytes)
        assertEquals(0L, PackKeyValueStoreImpl.readCommittedBytes(File(File(root, "absent"), "kv")))
    }

    @Test(timeout = 120_000)
    fun kvTotalQuotaBoundaryIsEnforcedAndLimitReported() = runBlocking<Unit> {
        val created = newManager()
        val id = PackId.require("metrics-quota")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))
        val thirtyThreeMiB = 33 * 1024 * 1024
        val store = store(id, PackResourceLimits(maxKvValueBytes = thirtyThreeMiB))

        store.put("first", "x".repeat(thirtyThreeMiB))
        val snapshot = created.readMetrics(id)!!
        assertEquals(64L * 1024 * 1024, snapshot.kv.limitBytes)
        assertEquals(manifestSums(File(File(root, id.value), "kv")), snapshot.kv.usedBytes)
        assertTrue(snapshot.kv.usedBytes > thirtyThreeMiB.toLong() - 8)

        val failure = assertThrows(PackException::class.java) {
            store.put("second", "y".repeat(thirtyThreeMiB))
        }
        assertEquals(PackErrorCode.IMPORT_LIMIT_EXCEEDED, failure.diagnostic.code)
        // The rejected write never reached disk.
        assertEquals(1, File(File(root, id.value), "kv").listFiles()!!.count { it.name.endsWith(".kv") })
    }

    @Test(timeout = 30_000)
    fun committedBytesReadFailsClosedWhenListingFails() {
        val nullListing = object : File("kv-null-listing") {
            override fun isDirectory(): Boolean = true
            override fun listFiles(): Array<File>? = null
        }
        val nullFailure = assertThrows(PackException::class.java) {
            PackKeyValueStoreImpl.readCommittedBytes(nullListing)
        }
        assertEquals(PackErrorCode.IO_FAILED, nullFailure.diagnostic.code)

        val securityFailure = assertThrows(PackException::class.java) {
            PackKeyValueStoreImpl.readCommittedBytes(object : File("kv-security") {
                override fun isDirectory(): Boolean = true
                override fun listFiles(): Array<File>? = throw SecurityException("injected")
            })
        }
        assertEquals(PackErrorCode.IO_FAILED, securityFailure.diagnostic.code)
    }

    @Test(timeout = 30_000)
    fun workerAbsentReportsZeroWithoutCreatingThread() = runBlocking<Unit> {
        val created = newManager()
        val id = PackId.require("metrics-worker")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))
        val threadNamesBefore = Thread.getAllStackTraces().keys.map { it.name }.toSet()

        val snapshot = created.readMetrics(id)!!

        assertEquals(0, snapshot.worker.queueDepth)
        assertEquals(0, snapshot.worker.queueCapacity)
        assertFalse(snapshot.worker.running)
        assertFalse(snapshot.worker.quarantined)
        val newThreads = Thread.getAllStackTraces().keys.map { it.name }.toSet() - threadNamesBefore
        assertTrue("metrics read must not create a worker thread, got $newThreads", newThreads.isEmpty())
    }

    @Test(timeout = 60_000)
    fun workerStateReflectsRunningAndQueuedCall() = runBlocking<Unit> {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val provider = FakeRuntimeProvider(
            loader = { ref, component, _, _ ->
                FakeInstance(
                    ref = ref,
                    componentId = component.id,
                    invoker = { _, _, _ ->
                        entered.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        "{}"
                    },
                )
            },
        )
        val created = newManager(provider, queueCapacity = 2)
        val id = PackId.require("metrics-running")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))

        val first = async(Dispatchers.IO) {
            created.invokeBlocking(id, "hello", "{}", io.legado.pack.api.PackCaller.Host, timeoutMs = 5_000)
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val second = async(Dispatchers.IO) {
            created.invokeBlocking(id, "hello", "{}", io.legado.pack.api.PackCaller.Host, timeoutMs = 5_000)
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        var snapshot: PackMetricsSnapshot
        do {
            snapshot = created.readMetrics(id)!!
            if (snapshot.worker.queueDepth == 1) break
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        assertEquals(1, snapshot.worker.queueDepth)
        assertEquals(2, snapshot.worker.queueCapacity)
        assertTrue(snapshot.worker.running)
        assertFalse(snapshot.worker.quarantined)

        release.countDown()
        first.await()
        second.await()
    }

    @Test(timeout = 30_000)
    fun httpScopeNotInitializedIsKnownEmpty() = runBlocking<Unit> {
        val created = newManager()
        val id = PackId.require("metrics-http")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))

        val http = created.readMetrics(id)!!.httpCache

        assertEquals("pack-epoch", http.scope)
        assertEquals(0, http.proxyClientCount)
        assertEquals(PackHttpLimit, http.proxyClientLimit)
        assertFalse(http.directClientCreated)
        assertEquals(0, http.namedJarCount)
        assertEquals("scope-not-initialized", http.reason)
    }

    @Test(timeout = 30_000)
    fun plainEnvironmentReportsNullProviderCachesWithLimitations() = runBlocking<Unit> {
        val created = newManager()
        val id = PackId.require("metrics-caches")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))

        val snapshot = created.readMetrics(id)!!

        assertNull(snapshot.jsCache)
        assertNull(snapshot.dexCache)
        assertTrue(snapshot.limitations.contains("caches.js=null: host-runtime-metrics-unavailable"))
        assertTrue(snapshot.limitations.contains("caches.dex=null: host-runtime-metrics-unavailable"))
        assertEquals(4 + 2, snapshot.limitations.size)
    }

    @Test(timeout = 60_000)
    fun uninstallDuringReadYieldsCancelled() = runBlocking<Unit> {
        val provider = FakeRuntimeProvider()
        val blocking = object : PackHostEnvironment by FakeEnvironment(
            root,
            mapOf(ComponentKind.JS to provider),
        ), PackHostRuntimeMetricsSource {
            val entered = CountDownLatch(1)
            val proceed = CountDownLatch(1)

            override fun jsCacheMetrics(): PackMetricsSnapshot.JsCacheSnapshot {
                entered.countDown()
                proceed.await(5, TimeUnit.SECONDS)
                return PackMetricsSnapshot.JsCacheSnapshot(
                    scope = "host-provider",
                    entries = 0,
                    sourceChars = 0L,
                    maxEntries = 32,
                    maxSourceChars = 8_388_608L,
                    reason = "provider-not-initialized",
                )
            }

            override fun dexCacheMetrics(): PackMetricsSnapshot.DexCacheSnapshot =
                PackMetricsSnapshot.DexCacheSnapshot(
                    scope = "host-provider",
                    loaders = 0,
                    maxLoaders = 32,
                    evictable = false,
                    reason = "provider-not-initialized",
                )
        }
        val created = newManager(provider, environment = blocking)
        val id = PackId.require("metrics-uninstall")
        PackFixtures.install(created, PackFixtures.userscript(id = id.value))

        val thrown = AtomicReference<Throwable?>()
        val reader = Thread {
            try {
                created.readMetrics(id)
            } catch (t: Throwable) {
                thrown.set(t)
            }
        }
        reader.start()
        assertTrue(blocking.entered.await(2, TimeUnit.SECONDS))
        created.uninstall(id)
        blocking.proceed.countDown()
        reader.join(5_000)
        assertFalse("metrics reader thread did not finish", reader.isAlive)

        val failure = thrown.get()
        assertTrue("expected PackException(CANCELLED), got $failure", failure is PackException)
        assertEquals(PackErrorCode.CANCELLED, (failure as PackException).diagnostic.code)
        assertNull(created.readMetrics(id))
    }

    private companion object {
        const val PackHttpLimit = 32
    }
}