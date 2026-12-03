package io.legado.pack.storage

import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackValidationItem
import io.legado.pack.api.PackValidationReport
import io.legado.pack.api.PackValidationStatus
import io.legado.pack.api.PackValidationStep
import io.legado.pack.api.RevisionId
import java.io.File
import java.util.concurrent.CancellationException

/**
 * Ordered, fail-fast trace of [PackImporter.prepare].
 *
 * Every declared step starts as NOT_RUN. A step flips to PASS when its block
 * returns and to FAIL (with all diagnostics) when it throws; the importer then
 * rethrows, so later steps stay NOT_RUN and the report shows that they were not
 * reached. Nothing here executes package code or touches the registry.
 */
internal class ImportValidationTrace {

    private class Attempt(
        val status: PackValidationStatus,
        val diagnostics: List<PackDiagnostic>,
    )

    private val order = ArrayList<PackValidationStep>()
    private val attempts = LinkedHashMap<PackValidationStep, Attempt>()
    private var cleanupDiagnostics: List<PackDiagnostic> = emptyList()
    private var failure: List<PackDiagnostic> = emptyList()

    var manifest: PackManifest? = null
        private set
    var contentSha256: RevisionId? = null
        private set
    var warnings: List<PackDiagnostic> = emptyList()
        private set

    /** Staging token directory once created, so failure cleanup can be verified. */
    var stagingDir: File? = null
        private set

    val hasFailure: Boolean get() = failure.isNotEmpty()

    /** Declares the steps of the chosen format up front so unreached ones are reported. */
    fun expect(vararg steps: PackValidationStep) {
        steps.forEach { step ->
            if (!attempts.containsKey(step)) {
                order += step
                attempts[step] = Attempt(PackValidationStatus.NOT_RUN, emptyList())
            }
        }
    }

    fun <T> stage(
        step: PackValidationStep,
        diagnosticsOf: (Throwable) -> List<PackDiagnostic>,
        block: () -> T,
    ): T {
        if (!attempts.containsKey(step)) {
            order += step
            attempts[step] = Attempt(PackValidationStatus.NOT_RUN, emptyList())
        }
        return try {
            val value = block()
            attempts[step] = Attempt(PackValidationStatus.PASS, emptyList())
            value
        } catch (e: Exception) {
            val diagnostics = diagnosticsOf(e).ifEmpty { validationDiagnostics(e) }
            failure = diagnostics
            attempts[step] = Attempt(PackValidationStatus.FAIL, diagnostics)
            throw e
        }
    }

    fun recordManifest(manifest: PackManifest) {
        this.manifest = manifest
    }

    fun recordWarnings(warnings: List<PackDiagnostic>) {
        this.warnings = warnings.toList()
    }

    fun recordContentSha256(contentSha256: RevisionId) {
        this.contentSha256 = contentSha256
    }

    fun recordStaging(stagingDir: File) {
        this.stagingDir = stagingDir
    }

    /** Cleanup outcome of this validation run; empty means every checked residue is gone. */
    fun recordCleanup(diagnostics: List<PackDiagnostic>) {
        // Appends: staging discard and the shared `.incoming`/input-temp
        // cleanup are separate checks and must all reach the same report.
        cleanupDiagnostics += diagnostics
    }

    /**
     * An exception escaped before any step could record it (for example packs
     * root creation). Attach it to the first declared step so the report cannot
     * end up with no failure at all.
     */
    fun recordUnattributedFailure(diagnostic: PackDiagnostic) {
        if (failure.isNotEmpty()) return
        val step = order.firstOrNull { attempts[it]?.status != PackValidationStatus.PASS }
            ?: order.lastOrNull()
            ?: PackValidationStep.INPUT.also { order += it }
        attempts[step] = Attempt(PackValidationStatus.FAIL, listOf(diagnostic))
        failure = listOf(diagnostic)
    }

    fun build(): PackValidationReport {
        val items = ArrayList<PackValidationItem>(order.size + 1)
        order.forEach { step ->
            val attempt = attempts.getValue(step)
            items += PackValidationItem(step, attempt.status, attempt.diagnostics)
        }
        items += PackValidationItem(
            PackValidationStep.STAGING_CLEANUP,
            if (cleanupDiagnostics.isEmpty()) {
                PackValidationStatus.PASS
            } else {
                PackValidationStatus.FAIL
            },
            cleanupDiagnostics,
        )
        return PackValidationReport(
            manifest = manifest,
            contentSha256 = contentSha256,
            items = items,
            warnings = warnings,
        )
    }
}

/** Runs [block] only when this trace exists; the regular import path stays untouched. */
internal fun <T> ImportValidationTrace?.step(
    step: PackValidationStep,
    diagnosticsOf: (Throwable) -> List<PackDiagnostic> = ::validationDiagnostics,
    block: () -> T,
): T = if (this == null) block() else stage(step, diagnosticsOf, block)

/** Thrown by the importer's parse helpers when the manifest parser returned several diagnostics. */
internal class ImportValidationRejection(
    val diagnostics: List<PackDiagnostic>,
) : Exception(diagnostics.firstOrNull()?.message ?: "manifest rejected") {
    init {
        require(diagnostics.isNotEmpty()) { "rejection must carry at least one diagnostic" }
    }
}

internal fun manifestValidationDiagnostics(error: Throwable): List<PackDiagnostic> =
    if (error is ImportValidationRejection) error.diagnostics else validationDiagnostics(error)

internal fun validationDiagnostics(error: Throwable): List<PackDiagnostic> = when (error) {
    is PackException -> listOf(error.diagnostic)
    is ImportValidationRejection -> error.diagnostics
    is CancellationException -> listOf(
        PackDiagnostic(
            code = PackErrorCode.CANCELLED,
            message = error.message?.takeIf { it.isNotBlank() }
                ?: "pack import validation cancelled",
        ),
    )

    else -> listOf(
        PackDiagnostic(
            code = PackErrorCode.INTERNAL,
            message = error.message?.takeIf { it.isNotBlank() }
                ?: error.javaClass.simpleName,
        ),
    )
}