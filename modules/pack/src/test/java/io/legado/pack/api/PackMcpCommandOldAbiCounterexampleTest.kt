package io.legado.pack.api

import io.legado.pack.TestPacks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier
import java.lang.invoke.MethodType

/**
 * W4-A independent counterexample suite for the G2 old ABI (方案 §4.2 / §4.4
 * “ABI回归”):
 *
 * - [PackInvocation] six-argument constructor, copy/copy$default descriptors;
 * - [PackCallContext] old five-argument constructor descriptor + Direct default;
 * - old [PackEntryPoint] subtypes keep name rules and caller bindings;
 * - [PackEntryPoint.McpCommand] accepts only [PackCaller.Mcp];
 * - [PackRuntimeInvocation] fields and [PackRuntimeInvoker] signatures unchanged.
 */
class PackMcpCommandOldAbiCounterexampleTest {

    private val ref = TestPacks.ref("hello-js")

    private fun descriptor(returnType: Class<*>, parameters: List<Class<*>>): String =
        MethodType.methodType(returnType, parameters).toMethodDescriptorString()

    @Test
    fun packInvocationSixArgConstructorAndCopyDescriptorsStayUnchanged() {
        val type = PackInvocation::class.java
        val sixParams = listOf(
            PackRef::class.java,
            PackEntryPoint::class.java,
            String::class.java,
            PackCaller::class.java,
            java.lang.Long::class.java,
            CancellationSignal::class.java,
        )
        val expectedSix = "(Lio/legado/pack/api/PackRef;Lio/legado/pack/api/PackEntryPoint;" +
            "Ljava/lang/String;Lio/legado/pack/api/PackCaller;Ljava/lang/Long;" +
            "Lio/legado/pack/api/CancellationSignal;)V"
        assertEquals(expectedSix, descriptor(Void.TYPE, sixParams))
        val sixCtor = type.declaredConstructors.singleOrNull { ctor ->
            ctor.parameterTypes.size == 6 &&
                ctor.parameterTypes.toList() == sixParams
        }
        assertTrue("six-argument PackInvocation constructor must stay linkable", sixCtor != null)
        assertEquals(expectedSix, descriptor(Void.TYPE, sixCtor!!.parameterTypes.toList()))

        // Synthetic default-argument constructor descriptor must not shift.
        val synthetic = type.declaredConstructors.single { ctor ->
            ctor.parameterTypes.size == 8 &&
                ctor.parameterTypes[6] == Int::class.javaPrimitiveType &&
                ctor.parameterTypes[7].name == "kotlin.jvm.internal.DefaultConstructorMarker"
        }
        assertEquals(
            "(Lio/legado/pack/api/PackRef;Lio/legado/pack/api/PackEntryPoint;" +
                "Ljava/lang/String;Lio/legado/pack/api/PackCaller;Ljava/lang/Long;" +
                "Lio/legado/pack/api/CancellationSignal;ILkotlin/jvm/internal/DefaultConstructorMarker;)V",
            descriptor(Void.TYPE, synthetic.parameterTypes.toList()),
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
        assertEquals(
            "(Lio/legado/pack/api/PackRef;Lio/legado/pack/api/PackEntryPoint;" +
                "Ljava/lang/String;Lio/legado/pack/api/PackCaller;Ljava/lang/Long;" +
                "Lio/legado/pack/api/CancellationSignal;)Lio/legado/pack/api/PackInvocation;",
            descriptor(type, copy.parameterTypes.toList()),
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

        // Runtime copy contract: identity fields preserved, changed fields applied.
        val signal = CancellationSignal()
        val original = PackInvocation(
            expectedRef = ref,
            entry = PackEntryPoint.DirectCommand("hello"),
            argJson = "{}",
            caller = PackCaller.Host,
            timeoutMs = null,
            cancellation = signal,
        )
        assertEquals(original, original.copy())
        assertEquals(original.hashCode(), original.copy().hashCode())
        assertSame(signal, original.cancellation)
        val copied = original.copy(
            argJson = "{\"x\":1}",
            timeoutMs = 2_500L,
            entry = PackEntryPoint.SourceCommand("hello"),
            caller = PackCaller.Source("source-key"),
        )
        assertEquals(ref, copied.expectedRef)
        assertEquals(PackEntryPoint.SourceCommand("hello"), copied.entry)
        assertEquals(PackCaller.Source("source-key"), copied.caller)
        assertEquals("{\"x\":1}", copied.argJson)
        assertEquals(2_500L, copied.timeoutMs)
        assertSame(signal, copied.cancellation)
        assertEquals(6, listOf(
            original.component1(),
            original.component2(),
            original.component3(),
            original.component4(),
            original.component5(),
            original.component6(),
        ).size)
    }

    @Test
    fun packCallContextFiveArgConstructorDescriptorAndDirectNetworkDefaultUnchanged() {
        val fiveParams = listOf(
            String::class.java,
            PackRef::class.java,
            PackCaller::class.java,
            java.lang.Long.TYPE,
            CancellationSignal::class.java,
        )
        val expectedFive = "(Ljava/lang/String;Lio/legado/pack/api/PackRef;" +
            "Lio/legado/pack/api/PackCaller;JLio/legado/pack/api/CancellationSignal;)V"
        assertEquals(expectedFive, descriptor(Void.TYPE, fiveParams))
        val fiveCtor = PackCallContext::class.java.declaredConstructors.singleOrNull { ctor ->
            ctor.parameterTypes.size == 5 &&
                ctor.parameterTypes.toList() == fiveParams
        }
        assertTrue("five-argument PackCallContext constructor must stay linkable", fiveCtor != null)
        assertEquals(expectedFive, descriptor(Void.TYPE, fiveCtor!!.parameterTypes.toList()))

        val cancellation = CancellationSignal()
        val context = PackCallContext(
            requestId = "req-old-abi",
            packRef = ref,
            caller = PackCaller.Mcp("session-old"),
            deadlineNanos = System.nanoTime() + 60_000_000_000L,
            cancellation = cancellation,
        )
        assertSame("legacy 5-arg path must default to Direct", PackRuntimeNetwork.Direct, context.runtimeNetwork)
        assertEquals(PackCaller.Mcp("session-old"), context.caller)
        assertFalse(context.isExpired())
        assertTrue(context.remainingNanos() > 0L)
        assertTrue(context.failureOrNull() == null)

        val after = PackCallContext.after(
            requestId = "req-after",
            packRef = ref,
            caller = PackCaller.Mcp("session-after"),
            timeoutMs = 5_000L,
            cancellation = cancellation,
            nowNanos = 1_000_000L,
        )
        assertEquals(1_000_000L + 5_000L * 1_000_000L, after.deadlineNanos)
        assertSame(PackRuntimeNetwork.Direct, after.runtimeNetwork)
        // A cancelled context reports CANCELLED before timeout.
        cancellation.cancel("revoked")
        assertEquals(PackErrorCode.CANCELLED, context.failureOrNull()!!.code)
    }

    @Test
    fun oldEntrySubtypesKeepNameRulesCallerBindingAndRejection() {
        val validPairs = listOf(
            PackEntryPoint.SourceCommand("hello") to PackCaller.Source("source-key"),
            PackEntryPoint.McpTool("demo_add") to PackCaller.Mcp("client"),
            PackEntryPoint.WebRoute("status") to PackCaller.Web("127.0.0.1"),
            PackEntryPoint.DirectCommand("hello") to PackCaller.Host,
        )
        validPairs.forEach { (entry, caller) ->
            assertEquals(entry.name, entry.name)
            val invocation = PackInvocation(
                expectedRef = ref,
                entry = entry,
                argJson = "{}",
                caller = caller,
            )
            assertEquals(entry, invocation.entry)
            assertEquals(caller, invocation.caller)
        }

        // Old caller mismatches still fail exactly like before.
        val mismatches = listOf(
            PackEntryPoint.SourceCommand("hello") to PackCaller.Mcp("client"),
            PackEntryPoint.SourceCommand("hello") to PackCaller.Host,
            PackEntryPoint.McpTool("demo_add") to PackCaller.Web("127.0.0.1"),
            PackEntryPoint.McpTool("demo_add") to PackCaller.Host,
            PackEntryPoint.WebRoute("status") to PackCaller.Host,
            PackEntryPoint.WebRoute("status") to PackCaller.Mcp("client"),
            PackEntryPoint.DirectCommand("hello") to PackCaller.Source("source-key"),
            PackEntryPoint.DirectCommand("hello") to PackCaller.Mcp("client"),
        )
        mismatches.forEach { (entry, caller) ->
            assertThrows(IllegalArgumentException::class.java) {
                PackInvocation(
                    expectedRef = ref,
                    entry = entry,
                    argJson = "{}",
                    caller = caller,
                )
            }
        }

        // Name validation rules are unchanged for every old subtype.
        val invalidNames = listOf("", "Bad Name", "a/b", "a".repeat(65), "trailing_", "trailing-")
        invalidNames.forEach { name ->
            assertThrows(IllegalArgumentException::class.java) { PackEntryPoint.SourceCommand(name) }
            assertThrows(IllegalArgumentException::class.java) { PackEntryPoint.McpTool(name) }
            assertThrows(IllegalArgumentException::class.java) { PackEntryPoint.WebRoute(name) }
            assertThrows(IllegalArgumentException::class.java) { PackEntryPoint.DirectCommand(name) }
        }
        assertEquals("hello", PackEntryPoint.DirectCommand("hello").name)
        assertEquals("status", PackEntryPoint.WebRoute("status").name)
    }

    @Test
    fun mcpCommandEntryValidatesNameAndRejectsNonMcpCallers() {
        val entry = PackEntryPoint.McpCommand("hello")
        assertEquals("hello", entry.name)
        assertEquals(PackEntryPoint.McpCommand("hello"), entry)
        assertNotEquals(PackEntryPoint.DirectCommand("hello"), entry)

        val invocation = PackInvocation(
            expectedRef = ref,
            entry = entry,
            argJson = "{}",
            caller = PackCaller.Mcp("session-1"),
        )
        assertEquals(entry, invocation.entry)
        assertEquals(PackCaller.Mcp("session-1"), invocation.caller)
        assertEquals(entry, invocation.copy(timeoutMs = 1_000L).entry)
        assertEquals(PackCaller.Mcp("session-1"), invocation.copy(timeoutMs = 1_000L).caller)

        val rejectedCallers = listOf<PackCaller>(
            PackCaller.Host,
            PackCaller.Web("127.0.0.1"),
            PackCaller.Source("source-key"),
            PackCaller.SelfTest,
        )
        rejectedCallers.forEach { caller ->
            assertThrows(IllegalArgumentException::class.java) {
                PackInvocation(
                    expectedRef = ref,
                    entry = PackEntryPoint.McpCommand("hello"),
                    argJson = "{}",
                    caller = caller,
                )
            }
        }
        listOf("", "Bad Name", "hello/", "hello_", "hello-", "a".repeat(65)).forEach { name ->
            assertThrows(IllegalArgumentException::class.java) { PackEntryPoint.McpCommand(name) }
        }
    }

    @Test
    fun runtimeInvocationFieldsAndInvokerSignaturesStayUnchanged() {
        val invocation = PackInvocation(
            expectedRef = ref,
            entry = PackEntryPoint.McpCommand("hello"),
            argJson = "{}",
            caller = PackCaller.Mcp("session-1"),
        )
        val runtimeCall = PackRuntimeInvocation(invocation, PackRuntimeNetwork.Direct)
        assertEquals(
            setOf("invocation", "network"),
            PackRuntimeInvocation::class.java.declaredFields
                .filter { !Modifier.isStatic(it.modifiers) }
                .map { it.name }
                .toSet(),
        )
        assertSame(invocation, runtimeCall.invocation)
        assertSame(PackRuntimeNetwork.Direct, runtimeCall.network)
        assertEquals("PackRuntimeInvocation(network=PackRuntimeNetwork.Direct)", runtimeCall.toString())

        val suspendInvoke = PackRuntimeInvoker::class.java.declaredMethods
            .single { it.name == "invokeRuntime" }
        assertEquals(PackRuntimeInvocation::class.java, suspendInvoke.parameterTypes[0])
        assertEquals("kotlin.coroutines.Continuation", suspendInvoke.parameterTypes[1].name)
        assertEquals(2, suspendInvoke.parameterTypes.size)
        assertEquals(Any::class.java, suspendInvoke.returnType)
        val blockingInvoke = PackRuntimeInvoker::class.java.getMethod(
            "invokeRuntimeBlocking",
            PackRuntimeInvocation::class.java,
        )
        assertEquals(PackResult::class.java, blockingInvoke.returnType)
        assertEquals(listOf(PackRuntimeInvocation::class.java), blockingInvoke.parameterTypes.toList())
        assertTrue("PackRuntimeInvoker must stay an independent optional interface", PackRuntimeInvoker::class.java.isInterface)

        assertTrue(
            "PackManager must not gain a runtime side-load member",
            PackManager::class.java.methods.none { it.name.contains("invokeRuntime") },
        )
        val entryNames = PackEntryPoint::class.java.declaredClasses.map { it.simpleName }.toSet()
        assertTrue(
            entryNames.containsAll(
                setOf("SourceCommand", "McpTool", "WebRoute", "DirectCommand", "McpCommand"),
            ),
        )
    }
}
