package io.legado.pack.api

import io.legado.pack.TestPacks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.invoke.MethodType
import java.lang.reflect.Modifier

/**
 * W2-A (G2): the new [PackEntryPoint.McpCommand] subtype is additive. Existing
 * entry subtypes, the six-argument [PackInvocation] constructor/copy,
 * [PackCallContext]'s five-argument constructor and the runtime side-load ABI
 * keep their descriptors and caller bindings.
 */
class PackMcpCommandInvocationTest {

    private val ref = TestPacks.ref("hello-js")

    @Test
    fun mcpCommandEntryValidatesNameAndRequiresMcpCaller() {
        val invocation = PackInvocation(
            expectedRef = ref,
            entry = PackEntryPoint.McpCommand("hello"),
            argJson = "{}",
            caller = PackCaller.Mcp("session-1"),
        )
        assertEquals(PackEntryPoint.McpCommand("hello"), invocation.entry)
        assertEquals(PackCaller.Mcp("session-1"), invocation.caller)
        assertEquals("hello", invocation.entry.name)

        val rejectedCallers: List<PackCaller> = listOf(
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

        // Command name validation follows CommandSpec exactly.
        assertThrows(IllegalArgumentException::class.java) { PackEntryPoint.McpCommand("") }
        assertThrows(IllegalArgumentException::class.java) { PackEntryPoint.McpCommand("Bad Name") }
        assertThrows(IllegalArgumentException::class.java) { PackEntryPoint.McpCommand("hello/") }
        assertThrows(IllegalArgumentException::class.java) { PackEntryPoint.McpCommand("hello_") }
        assertThrows(IllegalArgumentException::class.java) { PackEntryPoint.McpCommand("a".repeat(65)) }
    }

    @Test
    fun oldEntrySubtypesKeepTheirCallerBindingAndCopyContract() {
        val valid = listOf(
            PackEntryPoint.SourceCommand("hello") to PackCaller.Source("source-key"),
            PackEntryPoint.McpTool("demo_add") to PackCaller.Mcp("client"),
            PackEntryPoint.WebRoute("status") to PackCaller.Web("127.0.0.1"),
            PackEntryPoint.DirectCommand("hello") to PackCaller.Host,
        )
        valid.forEach { (entry, caller) ->
            val invocation = PackInvocation(
                expectedRef = ref,
                entry = entry,
                argJson = "{}",
                caller = caller,
            )
            assertEquals(entry, invocation.entry)
            assertEquals(caller, invocation.caller)
            val copied = invocation.copy(argJson = "{\"x\":1}", timeoutMs = 2_000L)
            assertEquals(entry, copied.entry)
            assertEquals(caller, copied.caller)
            assertEquals(ref, copied.expectedRef)
            assertEquals("{\"x\":1}", copied.argJson)
            assertEquals(2_000L, copied.timeoutMs)
        }

        // Old mismatches still fail exactly as before.
        val mismatches = listOf(
            Pair(PackEntryPoint.SourceCommand("hello"), PackCaller.Mcp("client")),
            Pair(PackEntryPoint.McpTool("demo_add"), PackCaller.Web("127.0.0.1")),
            Pair(PackEntryPoint.WebRoute("status"), PackCaller.Host),
            Pair(PackEntryPoint.DirectCommand("hello"), PackCaller.Source("source-key")),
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

        val mcpCopy = PackInvocation(
            expectedRef = ref,
            entry = PackEntryPoint.McpCommand("hello"),
            argJson = "{}",
            caller = PackCaller.Mcp("session-1"),
        ).copy(timeoutMs = 5_000L)
        assertEquals(PackEntryPoint.McpCommand("hello"), mcpCopy.entry)
        assertEquals(PackCaller.Mcp("session-1"), mcpCopy.caller)
        assertEquals(6, listOf(
            mcpCopy.component1(), mcpCopy.component2(), mcpCopy.component3(),
            mcpCopy.component4(), mcpCopy.component5(), mcpCopy.component6(),
        ).size)
    }

    @Test
    fun packInvocationDescriptorsAndCallContextRemainBinaryCompatible() {
        val type = PackInvocation::class.java
        val sixArg = descriptor(
            Void.TYPE,
            arrayOf(
                PackRef::class.java,
                PackEntryPoint::class.java,
                String::class.java,
                PackCaller::class.java,
                java.lang.Long::class.java,
                CancellationSignal::class.java,
            ),
        )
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
            descriptor(Void.TYPE, synthetic.parameterTypes),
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
            descriptor(type, copy.parameterTypes),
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

        val context = PackCallContext(
            requestId = "req-old",
            packRef = ref,
            caller = PackCaller.Mcp("session"),
            deadlineNanos = System.nanoTime() + 60_000_000_000L,
        )
        assertSame(PackRuntimeNetwork.Direct, context.runtimeNetwork)
        val fiveArg = descriptor(
            Void.TYPE,
            arrayOf(
                String::class.java,
                PackRef::class.java,
                PackCaller::class.java,
                java.lang.Long.TYPE,
                CancellationSignal::class.java,
            ),
        )
        assertTrue(
            "five-argument PackCallContext constructor must keep its descriptor",
            PackCallContext::class.java.declaredConstructors.any { ctor ->
                ctor.parameterTypes.size == 5 &&
                    descriptor(Void.TYPE, ctor.parameterTypes) == fiveArg
            },
        )

        // PackRuntimeInvocation keeps exactly its two fields; PackManager has no
        // runtime member and PackRuntimeInvoker keeps both signatures.
        val runtimeFields = PackRuntimeInvocation::class.java.declaredFields
            .filter { !Modifier.isStatic(it.modifiers) }
            .map { it.name }
            .toSet()
        assertEquals(setOf("invocation", "network"), runtimeFields)
        assertTrue(PackManager::class.java.methods.none { it.name.contains("invokeRuntime") })
        assertTrue(
            PackRuntimeInvoker::class.java.getMethod(
                "invokeRuntimeBlocking",
                PackRuntimeInvocation::class.java,
            ).returnType == PackResult::class.java,
        )

        val entryNames = PackEntryPoint::class.java.declaredClasses.map { it.simpleName }.toSet()
        assertTrue(
            entryNames.containsAll(
                setOf("SourceCommand", "McpTool", "WebRoute", "DirectCommand", "McpCommand"),
            ),
        )
    }

    private fun descriptor(returnType: Class<*>, parameters: Array<Class<*>>): String =
        MethodType.methodType(returnType, parameters.toList()).toMethodDescriptorString()
}
