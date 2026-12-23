package io.legado.pack.api

import io.legado.pack.TestPacks
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.lang.invoke.MethodType
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.net.URLClassLoader
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import kotlin.coroutines.Continuation

/**
 * Batch-8 binary-compatibility contract for the call-level network side-load.
 *
 * Fixture provenance (reproducible evidence in
 * `.zcode/batch8-w0/legacy-abi-fixture/` and `.zcode/batch8-w0/abi-baseline-javap.txt`):
 * - `OldInvocationConsumer` / `OldCallContextConsumer` were compiled with
 *   javac 21 (`--release 17`) against the **b0adec296** pack classes only
 *   (before any batch-8 edit), i.e. they link the old five-parameter
 *   `PackCallContext` constructor and the `Companion.after` factory exactly as
 *   an old DEX consumer would.
 * - Their `.class` bytes and SHA-256 are recorded; [LegacyAbiFixtureData] is
 *   generated from those files and its hashes are asserted before loading, so
 *   the loaded bytes are the pre-batch-8 compile products.
 * - They are loaded by a child classloader whose parent is the test classpath:
 *   symbolic references to the `io.legado.pack.api` types resolve to the
 *   **new host** classes — the real old-consumer/new-host scenario.
 *
 * Descriptors are asserted through `java.lang.reflect.MethodType`, so a changed
 * descriptor fails the test rather than a human reading javap output.
 */
class PackRuntimeBinaryCompatibilityTest {

    @Test
    fun oldInvocationConsumerLinksTheNewHostAndKeepsBehaviour() {
        val ref = TestPacks.ref("abi-pack", 'a')
        val invocation = invokeInvocationConsumer(
            "create",
            arrayOf(PackRef::class.java, String::class.java),
            ref,
            "source_echo",
        ) as PackInvocation
        assertEquals(ref, invocation.expectedRef)
        assertEquals(PackEntryPoint.SourceCommand("source_echo"), invocation.entry)
        assertEquals("{}", invocation.argJson)
        assertEquals(10000L, invocation.timeoutMs)
        assertTrue(invocation.caller is PackCaller.Source)

        val copied = invokeInvocationConsumer(
            "copyAll",
            arrayOf(PackInvocation::class.java),
            invocation,
        ) as PackInvocation
        assertEquals("{\"x\":1}", copied.argJson)
        assertEquals(20000L, copied.timeoutMs)
        assertEquals(invocation.expectedRef, copied.expectedRef)

        val components = invokeInvocationConsumer(
            "components",
            arrayOf(PackInvocation::class.java),
            invocation,
        ) as Array<*>
        assertEquals(6, components.size)
        assertEquals(ref, components[0])
        assertEquals("{}", components[2])
        assertEquals(10000L, components[4])
        assertNotNull(components[5])
    }

    @Test
    fun oldCallContextConsumerLinksTheNewHostAndDefaultsToDirect() {
        val ref = TestPacks.ref("abi-pack", 'a')
        val signal = CancellationSignal()
        val deadline = System.nanoTime() + 60_000_000_000L
        val context = invokeCallContextConsumer(
            "create",
            arrayOf(PackRef::class.java, CancellationSignal::class.java, java.lang.Long.TYPE),
            ref,
            signal,
            deadline,
        ) as PackCallContext
        assertEquals("req-old", context.requestId)
        assertEquals(ref, context.packRef)
        assertSame(signal, context.cancellation)
        assertTrue(context.remainingNanos(System.nanoTime()) > 0L)
        // Old constructor path -> Direct singleton; no proxy is ever implied.
        assertSame(PackRuntimeNetwork.Direct, context.runtimeNetwork)
        assertNull(context.failureOrNull(System.nanoTime()))

        val after = invokeCallContextConsumer(
            "after",
            arrayOf(PackRef::class.java, CancellationSignal::class.java, java.lang.Long.TYPE),
            ref,
            CancellationSignal(),
            System.nanoTime(),
        ) as PackCallContext
        assertTrue(after.remainingNanos(System.nanoTime()) > 0L)
        assertSame(PackRuntimeNetwork.Direct, after.runtimeNetwork)

        // Expiry through the old consumer maps to TIMEOUT, cancellation to CANCELLED.
        val expired = invokeCallContextConsumer(
            "failure",
            arrayOf(PackCallContext::class.java, java.lang.Long.TYPE),
            context,
            deadline + 1_000_000_000L,
        ) as String?
        assertTrue(expired!!.contains("TIMEOUT"))
        signal.cancel("test")
        val cancelled = invokeCallContextConsumer(
            "failure",
            arrayOf(PackCallContext::class.java, java.lang.Long.TYPE),
            context,
            System.nanoTime(),
        ) as String?
        assertTrue(cancelled!!.contains("CANCELLED"))
        assertThrows(PackCancelledException::class.java) {
            invokeCallContextConsumer(
                "check",
                arrayOf(PackCallContext::class.java, java.lang.Long.TYPE),
                context,
                System.nanoTime(),
            )
        }
    }

    @Test
    fun packInvocationDescriptorsAreUnchanged() {
        val type = PackInvocation::class.java
        val sixArg = MethodType.methodType(
            Void.TYPE,
            PackRef::class.java,
            PackEntryPoint::class.java,
            String::class.java,
            PackCaller::class.java,
            java.lang.Long::class.java,
            CancellationSignal::class.java,
        ).toMethodDescriptorString()
        assertTrue(
            "six-argument PackInvocation constructor must keep its descriptor",
            type.declaredConstructors.any { ctor ->
                ctor.parameterTypes.size == 6 &&
                    descriptor(Void.TYPE, ctor.parameterTypes) == sixArg
            },
        )
        val synthetic = type.declaredConstructors.single { ctor ->
            ctor.parameterTypes.size == 8 &&
                ctor.parameterTypes[6] == Int::class.javaPrimitiveType &&
                ctor.parameterTypes[7].name == "kotlin.jvm.internal.DefaultConstructorMarker"
        }
        assertEquals(
            "(Lio/legado/pack/api/PackRef;Lio/legado/pack/api/PackEntryPoint;" +
                "Ljava/lang/String;Lio/legado/pack/api/PackCaller;Ljava/lang/Long;" +
                "Lio/legado/pack/api/CancellationSignal;ILkotlin/jvm/internal/DefaultConstructorMarker;)V",
            MethodType.methodType(Void.TYPE, synthetic.parameterTypes.toList()).toMethodDescriptorString(),
        )

        val copy = type.getMethod(
            "copy",
            PackRef::class.java,
            PackEntryPoint::class.java,
            String::class.java,
            PackCaller::class.java,
            java.lang.Long::class.java,
            CancellationSignal::class.java,
        )
        assertEquals(type, copy.returnType)
        assertEquals(
            "(Lio/legado/pack/api/PackRef;Lio/legado/pack/api/PackEntryPoint;" +
                "Ljava/lang/String;Lio/legado/pack/api/PackCaller;Ljava/lang/Long;" +
                "Lio/legado/pack/api/CancellationSignal;)Lio/legado/pack/api/PackInvocation;",
            MethodType.methodType(type, copy.parameterTypes.toList()).toMethodDescriptorString(),
        )
        val copyDefault = type.getMethod(
            "copy\$default",
            PackInvocation::class.java,
            PackRef::class.java,
            PackEntryPoint::class.java,
            String::class.java,
            PackCaller::class.java,
            java.lang.Long::class.java,
            CancellationSignal::class.java,
            Int::class.javaPrimitiveType,
            Any::class.java,
        )
        assertTrue(Modifier.isStatic(copyDefault.modifiers))

        val componentTypes = listOf(
            PackRef::class.java to "()Lio/legado/pack/api/PackRef;",
            PackEntryPoint::class.java to "()Lio/legado/pack/api/PackEntryPoint;",
            String::class.java to "()Ljava/lang/String;",
            PackCaller::class.java to "()Lio/legado/pack/api/PackCaller;",
            java.lang.Long::class.java to "()Ljava/lang/Long;",
            CancellationSignal::class.java to "()Lio/legado/pack/api/CancellationSignal;",
        )
        componentTypes.forEachIndexed { index, (returnType, descriptor) ->
            val component = type.getMethod("component${index + 1}")
            assertEquals(returnType, component.returnType)
            assertEquals(descriptor, MethodType.methodType(returnType).toMethodDescriptorString())
        }
    }

    @Test
    fun packCallContextKeepsOldDescriptorsAndHidesTheNetworkChannel() {
        val type = PackCallContext::class.java
        val fiveArg = MethodType.methodType(
            Void.TYPE,
            String::class.java,
            PackRef::class.java,
            PackCaller::class.java,
            java.lang.Long.TYPE,
            CancellationSignal::class.java,
        ).toMethodDescriptorString()
        assertTrue(
            "five-argument PackCallContext constructor must keep its descriptor",
            type.declaredConstructors.any { ctor ->
                ctor.parameterTypes.size == 5 &&
                    descriptor(Void.TYPE, ctor.parameterTypes) == fiveArg
            },
        )
        val synthetic = type.declaredConstructors.single { ctor ->
            ctor.parameterTypes.size == 7 &&
                ctor.parameterTypes[5] == Int::class.javaPrimitiveType &&
                ctor.parameterTypes[6].name == "kotlin.jvm.internal.DefaultConstructorMarker"
        }
        assertEquals(
            "(Ljava/lang/String;Lio/legado/pack/api/PackRef;Lio/legado/pack/api/PackCaller;" +
                "JLio/legado/pack/api/CancellationSignal;ILkotlin/jvm/internal/DefaultConstructorMarker;)V",
            MethodType.methodType(Void.TYPE, synthetic.parameterTypes.toList()).toMethodDescriptorString(),
        )
        // New internal six-argument overload exists (pure JVM overload).
        assertTrue(
            type.declaredConstructors.any { ctor ->
                ctor.parameterTypes.size == 6 &&
                    ctor.parameterTypes[5] == PackRuntimeNetwork::class.java
            },
        )
        val after = PackCallContext.Companion::class.java.getMethod(
            "after",
            String::class.java,
            PackRef::class.java,
            PackCaller::class.java,
            java.lang.Long.TYPE,
            CancellationSignal::class.java,
            java.lang.Long.TYPE,
        )
        assertEquals(
            "(Ljava/lang/String;Lio/legado/pack/api/PackRef;Lio/legado/pack/api/PackCaller;" +
                "JLio/legado/pack/api/CancellationSignal;J)Lio/legado/pack/api/PackCallContext;",
            MethodType.methodType(PackCallContext::class.java, after.parameterTypes.toList())
                .toMethodDescriptorString(),
        )

        // The side-load must not become readable through the plain public name.
        assertThrows(NoSuchMethodException::class.java) {
            type.getMethod("getRuntimeNetwork")
        }
        val plainNetworkGetters = type.methods.filter { method ->
            !method.name.contains('$') &&
                method.parameterCount == 0 &&
                method.name.removePrefix("get").equals("RuntimeNetwork", ignoreCase = true)
        }
        assertEquals(
            "runtimeNetwork must not be exposed under an unmangled public getter",
            emptyList<String>(),
            plainNetworkGetters.map { it.name },
        )
        // The internal Kotlin manager/runtime channel does exist, but only under
        // the module-mangled name (Kotlin internal), never as a pack-facing API.
        val mangledGetter = type.methods.single { it.name.startsWith("getRuntimeNetwork\$") }
        assertEquals(PackRuntimeNetwork::class.java, mangledGetter.returnType)
        assertEquals(0, mangledGetter.parameterCount)

        // The internal constructor is the only way to attach a non-Direct network.
        val ref = TestPacks.ref("abi-pack", 'a')
        val proxyNetwork = PackRuntimeNetwork.Proxy(FixtureTransport())
        val attached = PackCallContext(
            requestId = "req-attached",
            packRef = ref,
            caller = PackCaller.Host,
            deadlineNanos = System.nanoTime() + 60_000_000_000L,
            cancellation = CancellationSignal(),
            runtimeNetwork = proxyNetwork,
        )
        assertSame(proxyNetwork, attached.runtimeNetwork)
    }

    @Test
    fun packManagerInterfaceHasNoRuntimeMember() {
        val methods = PackManager::class.java.methods.map { it.name }
        assertTrue(methods.none { it.contains("invokeRuntime") })

        val invoker = PackRuntimeInvoker::class.java
        assertTrue(invoker.isInterface)
        val suspendMethod = invoker.getMethod(
            "invokeRuntime",
            PackRuntimeInvocation::class.java,
            Continuation::class.java,
        )
        assertEquals(Any::class.java, suspendMethod.returnType)
        assertEquals(
            "(Lio/legado/pack/api/PackRuntimeInvocation;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;",
            MethodType.methodType(Any::class.java, suspendMethod.parameterTypes.toList())
                .toMethodDescriptorString(),
        )
        val blocking = invoker.getMethod(
            "invokeRuntimeBlocking",
            PackRuntimeInvocation::class.java,
        )
        assertEquals(PackResult::class.java, blocking.returnType)
        assertEquals(
            "(Lio/legado/pack/api/PackRuntimeInvocation;)Lio/legado/pack/api/PackResult;",
            MethodType.methodType(PackResult::class.java, blocking.parameterTypes.toList())
                .toMethodDescriptorString(),
        )
    }

    @Test
    fun packManifestKeepsLegacyConstructorAndCopyDescriptors() {
        val type = PackManifest::class.java
        // Batch 9 (W3-N): tlsPolicy is additive through copyWithTlsPolicy; the
        // legacy 20-argument constructor (id/versionCode/network unboxed as in
        // the HEAD descriptor) and the 20-argument copy / copy$default must
        // keep their exact JVM shapes for already-compiled consumers.
        val legacyParams = listOf<Class<*>>(
            Integer.TYPE,
            String::class.java,
            String::class.java,
            String::class.java,
            java.lang.Long.TYPE,
            VersionRange::class.java,
            List::class.java,
            List::class.java,
            String::class.java,
            String::class.java,
            Set::class.java,
            NetworkPolicy::class.java,
            List::class.java,
            List::class.java,
            List::class.java,
            List::class.java,
            PackUi::class.java,
            List::class.java,
            List::class.java,
            PackDeviceProfile::class.java,
        )
        assertTrue(
            "20-argument PackManifest constructor must keep its descriptor",
            type.declaredConstructors.any { ctor -> ctor.parameterTypes.toList() == legacyParams },
        )
        val copy = type.declaredMethods.firstOrNull { method ->
            method.name.startsWith("copy") && method.parameterCount == 20 &&
                method.returnType == PackManifest::class.java
        }
        assertNotNull("the legacy 20-argument copy must remain", copy)
        assertEquals(legacyParams, copy!!.parameterTypes.toList())
        val copyDefault = type.declaredMethods.firstOrNull { method ->
            method.name.startsWith("copy") && !method.name.startsWith("copyWith") &&
                method.name.endsWith("\$default") && Modifier.isStatic(method.modifiers)
        }
        assertNotNull("copy\$default must remain static and intact", copyDefault)
        assertEquals(23, copyDefault!!.parameterCount)

        val manifest = TestPacks.parseValid(
            TestPacks.manifestJson(
                network = """{"mode":"patterns","patterns":["example.com"],"tlsPolicy":"compatible"}""",
            ),
        )
        assertEquals(TlsPolicy.COMPATIBLE, manifest.tlsPolicy)
        val getter = type.getMethod("getTlsPolicy")
        assertEquals(TlsPolicy.COMPATIBLE, getter.invoke(manifest))
        assertEquals(TlsPolicy.COMPATIBLE, manifest.copy().tlsPolicy)
    }

    // --- fixture plumbing ---------------------------------------------------

    private fun descriptor(returnType: Class<*>, parameters: Array<Class<*>>): String =
        MethodType.methodType(returnType, parameters.toList()).toMethodDescriptorString()

    private class FixtureTransport : PackProxyTransport {
        override val cacheKey: PackProxyCacheKey = object : PackProxyCacheKey {}
        override val endpoint: PackProxyEndpoint = PackProxyEndpoint("http", "127.0.0.1", 8080)
        override val proxy: java.net.Proxy = java.net.Proxy.NO_PROXY
        override val socketFactory: javax.net.SocketFactory? = null
        override val dnsLookup: ((String) -> List<java.net.InetAddress>)? = null
        override fun httpAuthorization(
            code: Int,
            hasAuthorization: Boolean,
            consecutiveChallenges: Int,
        ): String? = null

        override fun toString(): String = "FixtureTransport(http://127.0.0.1:8080)"
    }

    private fun invokeInvocationConsumer(
        method: String,
        parameterTypes: Array<Class<*>>,
        vararg args: Any?,
    ): Any? = invokeReflectively(fixture.invocationConsumerClass, method, parameterTypes, args)

    private fun invokeCallContextConsumer(
        method: String,
        parameterTypes: Array<Class<*>>,
        vararg args: Any?,
    ): Any? = invokeReflectively(fixture.callContextConsumerClass, method, parameterTypes, args)

    private fun invokeReflectively(
        fixtureClass: Class<*>,
        method: String,
        parameterTypes: Array<Class<*>>,
        args: Array<out Any?>,
    ): Any? {
        val target = fixtureClass.getMethod(method, *parameterTypes)
        return try {
            target.invoke(null, *args)
        } catch (e: InvocationTargetException) {
            // Surface the real failure so a linkage error (NoSuchMethodError /
            // AbstractMethodError) can never be mistaken for a typed result.
            throw e.targetException
        }
    }

    private class Fixture(
        val root: File,
        val loader: URLClassLoader,
        val invocationConsumerClass: Class<*>,
        val callContextConsumerClass: Class<*>,
    ) {
        fun close() {
            runCatching { loader.close() }
            root.deleteRecursively()
        }

        companion object {
            fun build(): Fixture {
                val root = Files.createTempDirectory("pack-runtime-abi-").toFile()
                val fixtureDir = File(root, "fixture-classes")
                val invocationBytes = Base64.getDecoder()
                    .decode(LegacyAbiFixtureData.OLD_INVOCATION_CONSUMER_B64)
                val callContextBytes = Base64.getDecoder()
                    .decode(LegacyAbiFixtureData.OLD_CALL_CONTEXT_CONSUMER_B64)
                assertEquals(
                    "OldInvocationConsumer sha256",
                    LegacyAbiFixtureData.OLD_INVOCATION_CONSUMER_SHA256,
                    sha256(invocationBytes),
                )
                assertEquals(
                    "OldCallContextConsumer sha256",
                    LegacyAbiFixtureData.OLD_CALL_CONTEXT_CONSUMER_SHA256,
                    sha256(callContextBytes),
                )
                write(File(fixtureDir, "io/legado/pack/abi/OldInvocationConsumer.class"), invocationBytes)
                write(File(fixtureDir, "io/legado/pack/abi/OldCallContextConsumer.class"), callContextBytes)
                val loader = URLClassLoader(
                    arrayOf(fixtureDir.toURI().toURL()),
                    PackRuntimeBinaryCompatibilityTest::class.java.classLoader,
                )
                return Fixture(
                    root = root,
                    loader = loader,
                    invocationConsumerClass = loader.loadClass("io.legado.pack.abi.OldInvocationConsumer"),
                    callContextConsumerClass = loader.loadClass("io.legado.pack.abi.OldCallContextConsumer"),
                )
            }

            private fun write(file: File, bytes: ByteArray) {
                file.parentFile?.mkdirs()
                file.writeBytes(bytes)
            }

            private fun sha256(bytes: ByteArray): String =
                MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it.toInt() and 255) }
        }
    }

    companion object {
        private lateinit var fixture: Fixture

        @JvmStatic
        @BeforeClass
        fun buildFixture() {
            fixture = Fixture.build()
        }

        @JvmStatic
        @AfterClass
        fun cleanFixture() {
            if (::fixture.isInitialized) fixture.close()
        }
    }
}