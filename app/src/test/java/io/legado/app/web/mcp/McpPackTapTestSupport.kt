package io.legado.app.web.mcp

import io.legado.app.help.pack.FakePackManager
import io.legado.app.help.pack.NativePolicyHarness
import io.legado.pack.api.CloseOutcome
import io.legado.pack.api.ComponentKind
import io.legado.pack.api.ComponentSpec
import io.legado.pack.api.IsolationLevel
import io.legado.pack.api.PackCallContext
import io.legado.pack.api.PackContext
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackDiagnosticListener
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackEventTap
import io.legado.pack.api.PackException
import io.legado.pack.api.PackInstance
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackPlatform
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackRuntimeProvider
import io.legado.pack.api.RuntimeAvailability
import io.legado.pack.api.RuntimeCapabilities
import io.legado.pack.api.RuntimeTrust
import io.legado.pack.diagnostics.PackDiagnosticsStore
import java.io.File

/**
 * Test doubles for the Batch 9 W3-I pack event tap wiring (O4).
 *
 * [TapCapableFakeManager] is a resolved manager that offers the real
 * [PackEventTap] over a real [PackDiagnosticsStore], so tests can count the
 * listeners a registration left behind. [FailingJsProvider] turns a real
 * `DefaultPackManager` into a deterministic diagnostic source: every call of
 * the pack's single command fails with IO_FAILED and records one event.
 */
internal class TapCapableFakeManager(
    delegate: FakePackManager = FakePackManager(),
) : PackManager by delegate, PackEventTap {

    /** The real store behind the tap; record here to emit a diagnostic event. */
    val store = PackDiagnosticsStore()

    override fun addDiagnosticListener(listener: PackDiagnosticListener): Boolean =
        store.addDiagnosticListener(listener)

    override fun removeDiagnosticListener(listener: PackDiagnosticListener): Boolean =
        store.removeDiagnosticListener(listener)

    fun listenerCount(): Int = store.diagnosticListenerCount()
}

/** A JS runtime provider whose command always fails with IO_FAILED. */
internal class FailingJsProvider : PackRuntimeProvider {

    override val kind = ComponentKind.JS
    override val trust = RuntimeTrust.SANDBOXED_JS
    override val capabilities = RuntimeCapabilities(
        hardCancellation = false,
        safeUnload = true,
        fileIsolation = IsolationLevel.ENFORCED,
        networkIsolation = IsolationLevel.ENFORCED,
        jsSandbox = IsolationLevel.ENFORCED,
    )

    override fun probe(component: ComponentSpec, platform: PackPlatform): RuntimeAvailability =
        RuntimeAvailability.Available

    override fun load(
        ref: PackRef,
        component: ComponentSpec,
        context: PackContext,
        call: PackCallContext,
    ): PackInstance = object : PackInstance {
        override val ref: PackRef = ref
        override val componentId: String = component.id

        @Volatile
        override var closed: Boolean = false
            private set

        override fun invoke(command: String, argJson: String, call: PackCallContext): String =
            throw PackException(PackDiagnostic(PackErrorCode.IO_FAILED, "failing command"))

        override fun close(): CloseOutcome {
            closed = true
            return CloseOutcome.released()
        }
    }
}

/**
 * A real manager/environment pair for tap tests. Install the pack with
 * `harness.install(id, jsComponent = true)`; every `harness.invoke(id)` then
 * records one diagnostic event carrying the pack ref and the request id.
 */
internal fun newFailingPackHarness(root: File): NativePolicyHarness =
    NativePolicyHarness(root = root, jsProvider = FailingJsProvider())
