package io.legado.pack.runtime.dex

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.pack.api.*
import io.legado.pack.runtime.DeviceRuntimeContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class DexRuntimeDeviceTest {
    @Test fun realDexReadOnlyLoadInvokeAndResidentClose() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "pack-runtime-test-${UUID.randomUUID()}")
        check(root.mkdirs())
        val context = DeviceRuntimeContext(root,
            """{"id":"main","type":"dex","path":"entry.dex","class":"io.legado.pack.fixture.HelloDexEntry"}""",
            "entry.dex", "runtime-fixtures/hello-dex.dex")
        try {
            val provider = DexPackRuntimeProvider()
            assertFalse(provider.capabilities.hardCancellation)
            assertFalse(provider.capabilities.safeUnload)
            val first = provider.load(context.ref, context.manifest.components.single(), context, context.call())
            assertEquals("{\"ok\":true,\"runtime\":\"dex\"}", first.invoke("hello", "null", context.call()))
            assertEquals("{\"x\":3}", first.invoke("echo", "{\"x\":3}", context.call()))
            val close = first.close()
            assertFalse(close.released)
            assertTrue(close.stillResident)
            assertTrue(close.needsRestart)
            assertTrue(close.failure?.message?.contains("classes/classloader remain resident") == true)
            assertThrows(PackException::class.java) { first.invoke("hello", "null", context.call()) }
            // Same provider reuses the code loader, but allocates a new instance.
            val second = provider.load(context.ref, context.manifest.components.single(), context, context.call())
            assertEquals("{\"ok\":true,\"runtime\":\"dex\"}", second.invoke("hello", "null", context.call()))
            second.close()
            val code = root.walkTopDown().filter { it.isFile && it.extension == "dex" }.toList()
            assertEquals(1, code.size)
            val mode = android.system.Os.stat(code.single().absolutePath).st_mode
            assertEquals(0, mode and 146 /* 0222 */)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun nonPackEntryIsRejectedBeforeStaticInitialization() {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "pack-runtime-test-${UUID.randomUUID()}")
        check(root.mkdirs())
        val context = DeviceRuntimeContext(root,
            """{"id":"main","type":"dex","path":"entry.dex","class":"io.legado.pack.fixture.NotPackEntry"}""",
            "entry.dex", "runtime-fixtures/hello-dex.dex")
        try {
            val failure = assertThrows(PackException::class.java) {
                DexPackRuntimeProvider().load(context.ref, context.manifest.components.single(), context, context.call())
            }
            assertEquals(PackErrorCode.LOAD_FAILED, failure.diagnostic.code)
            assertTrue(failure.diagnostic.message.contains("implement host PackEntry"))
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * Loader identity contract: the same staged absolute path must reuse the
     * exact DexClassLoader object; a different root stages at a different
     * absolute path and must not share it. Only reads the private `loaders`
     * map via reflection (get/size/keys only), no production test hook.
     */
    @Test(timeout = 60_000)
    fun sameStagedPathReusesTheLoaderWhileDifferentRootsDoNot() {
        val rootA = newRoot("identity-a")
        val rootB = newRoot("identity-b")
        val provider = DexPackRuntimeProvider()
        val instances = mutableListOf<PackInstance>()
        try {
            val contextA = newContext(rootA)
            instances += provider.load(contextA.ref, contextA.manifest.components.single(), contextA, contextA.call())
            assertEquals("the first staged path must create exactly one loader", 1, loaderCache(provider).size)
            val firstLoader = loaderCache(provider).values.single()

            val second = provider.load(contextA.ref, contextA.manifest.components.single(), contextA, contextA.call())
            instances += second
            assertEquals("the same staged absolute path must not add a loader", 1, loaderCache(provider).size)
            assertSame(
                "the same staged absolute path must reuse the exact DexClassLoader",
                firstLoader,
                loaderCache(provider).values.single(),
            )
            assertEquals("{\"ok\":true,\"runtime\":\"dex\"}", second.invoke("hello", "null", contextA.call()))

            val contextB = newContext(rootB)
            val third = provider.load(contextB.ref, contextB.manifest.components.single(), contextB, contextB.call())
            instances += third
            assertEquals("a different root stages at a different absolute path and adds a loader", 2, loaderCache(provider).size)
            assertEquals(2, loaderCache(provider).keys.toSet().size)
            val otherLoader = loaderCache(provider).values.single { it !== firstLoader }
            assertNotSame("different staged absolute paths must not share a loader", firstLoader, otherLoader)
            assertEquals("{\"ok\":true,\"runtime\":\"dex\"}", third.invoke("hello", "null", contextB.call()))
        } finally {
            instances.forEach { runCatching { it.close() } }
            rootA.deleteRecursively()
            rootB.deleteRecursively()
        }
    }

    /**
     * Cache-cap contract: the 33rd distinct staged absolute path is refused
     * with NEEDS_RESTART before a DexClassLoader is constructed; the cache
     * neither grows nor evicts, and existing paths keep loading. The 32 real
     * ART loaders stay resident in this test process after the test (classes
     * cannot be unloaded); cleanup only releases instances and deletes the
     * test roots.
     */
    @Test(timeout = 180_000)
    fun loaderCacheCapRefusesTheThirtyThirdPathWithoutEviction() {
        val provider = DexPackRuntimeProvider()
        val roots = (1..33).map { index ->
            File(
                InstrumentationRegistry.getInstrumentation().targetContext.filesDir,
                "pack-runtime-test-cap-$index-${UUID.randomUUID()}",
            ).also { check(it.mkdirs()) }
        }
        val instances = mutableListOf<PackInstance>()
        try {
            val contexts = roots.map { newContext(it) }
            for (index in 0 until 32) {
                val context = contexts[index]
                instances += provider.load(context.ref, context.manifest.components.single(), context, context.call())
            }
            assertEquals("32 distinct staged paths must fill the loader cache", 32, loaderCache(provider).size)
            assertEquals(32, loaderCache(provider).keys.toSet().size)

            val overflowContext = contexts[32]
            val failure = assertThrows(PackException::class.java) {
                provider.load(overflowContext.ref, overflowContext.manifest.components.single(), overflowContext, overflowContext.call())
            }
            assertEquals(PackErrorCode.NEEDS_RESTART, failure.diagnostic.code)
            assertTrue(
                "unexpected message: ${failure.diagnostic.message}",
                failure.diagnostic.message.contains("loader cache is full (32)"),
            )
            assertEquals("a refused 33rd path must not grow the cache", 32, loaderCache(provider).size)
            assertTrue(
                "the refused context must have staged a genuinely new (33rd) path first",
                roots[32].walkTopDown().any { it.isFile && it.extension == "dex" },
            )

            // An existing path must still load without evicting anything.
            val reload = provider.load(contexts[0].ref, contexts[0].manifest.components.single(), contexts[0], contexts[0].call())
            instances += reload
            assertEquals("reloading an existing path must not change the cache", 32, loaderCache(provider).size)
            assertEquals("{\"ok\":true,\"runtime\":\"dex\"}", reload.invoke("hello", "null", contexts[0].call()))
        } finally {
            instances.forEach { runCatching { it.close() } }
            roots.forEach { it.deleteRecursively() }
        }
    }

    private fun newRoot(tag: String): File =
        File(
            InstrumentationRegistry.getInstrumentation().targetContext.filesDir,
            "pack-runtime-test-$tag-${UUID.randomUUID()}",
        ).also { check(it.mkdirs()) }

    private fun newContext(root: File): DeviceRuntimeContext = DeviceRuntimeContext(
        root,
        """{"id":"main","type":"dex","path":"entry.dex","class":"io.legado.pack.fixture.HelloDexEntry"}""",
        "entry.dex",
        "runtime-fixtures/hello-dex.dex",
    )

    /** Read-only reflection over the private loader cache; never put/remove/clear. */
    @Suppress("UNCHECKED_CAST")
    private fun loaderCache(provider: DexPackRuntimeProvider): Map<String, dalvik.system.DexClassLoader> =
        DexPackRuntimeProvider::class.java.getDeclaredField("loaders").run {
            isAccessible = true
            get(provider) as Map<String, dalvik.system.DexClassLoader>
        }
}
