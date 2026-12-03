package io.legado.pack.api

/**
 * Ordered steps of the host-side import validation performed by
 * [PackManager.validateImport].
 *
 * The steps mirror the pack spec: archive/format rules, the single-file
 * header, manifest schema and semantics, staged component/UI files and the
 * content digest. The importer is fail-fast, so a step that was not reached is
 * reported as [PackValidationStatus.NOT_RUN] instead of being omitted or
 * guessed; a report never claims that a check ran when it did not.
 */
enum class PackValidationStep {
    /** Reads the import stream and enforces the total byte limit. */
    INPUT,

    /** Detects ZIP vs. single-file JS from the content (the hint is not trusted). */
    FORMAT,

    /** ZIP container structure: entries, paths, compression, limits, duplicates. */
    ARCHIVE_STRUCTURE,

    /** Locates and reads the root `pack.json` entry. */
    ARCHIVE_MANIFEST,

    /** Strict manifest JSON and semantic validation (pack-spec sections 2-13). */
    MANIFEST,

    /** Extracts the archive into staging (or writes the single-file body). */
    ARCHIVE_EXTRACT,

    /** Single-file `// ==Pack==` header and manifest validation (pack-spec section 14). */
    USERSCRIPT,

    /** Declared component files exist inside staging and do not escape it. */
    COMPONENTS,

    /** Declared UI icon/page files exist, stay inside staging and respect size limits. */
    UI_ASSETS,

    /** Recomputes the content SHA-256 that commit would verify. */
    CONTENT_DIGEST,

    /** Discards the staging created by this validation run; failures are red cards. */
    STAGING_CLEANUP,
}

enum class PackValidationStatus {
    PASS,

    /** The step rejected the pack; [PackValidationItem.diagnostics] carries every reported code. */
    FAIL,

    /** Not reached because an earlier step failed. Listed explicitly, never hidden. */
    NOT_RUN,
}

/**
 * One validation step result. [diagnostics] is non-empty exactly on [PackValidationStatus.FAIL];
 * the manifest parser can report several field errors at once, so all of them are kept
 * together instead of surfacing only the first one.
 */
class PackValidationItem(
    val step: PackValidationStep,
    val status: PackValidationStatus,
    diagnostics: List<PackDiagnostic> = emptyList(),
) {
    val diagnostics: List<PackDiagnostic> = immutableList(diagnostics)

    init {
        require((status == PackValidationStatus.FAIL) == diagnostics.isNotEmpty()) {
            "FAIL items must carry diagnostics and only FAIL items may carry them"
        }
    }

    override fun equals(other: Any?): Boolean =
        other is PackValidationItem &&
            step == other.step &&
            status == other.status &&
            diagnostics == other.diagnostics

    override fun hashCode(): Int {
        var result = step.hashCode()
        result = 31 * result + status.hashCode()
        result = 31 * result + diagnostics.hashCode()
        return result
    }

    override fun toString(): String = "PackValidationItem(step=$step, status=$status)"

    companion object {
        fun pass(step: PackValidationStep): PackValidationItem =
            PackValidationItem(step, PackValidationStatus.PASS)

        fun notRun(step: PackValidationStep): PackValidationItem =
            PackValidationItem(step, PackValidationStatus.NOT_RUN)

        fun fail(step: PackValidationStep, diagnostics: List<PackDiagnostic>): PackValidationItem =
            PackValidationItem(step, PackValidationStatus.FAIL, diagnostics)
    }
}

/**
 * Result of [PackManager.validateImport]: a per-step validation report produced
 * without installing anything. No package code ran, no metadata was written and
 * no registration entry was touched; the staging is always discarded before the
 * report is returned (see [stagingDiscarded]).
 *
 * [warnings] mirrors [ImportPreview.warnings] for the same content (for example
 * `network=open` consent); warnings do not make the report fail.
 */
class PackValidationReport(
    val manifest: PackManifest?,
    val contentSha256: RevisionId?,
    items: List<PackValidationItem>,
    warnings: List<PackDiagnostic> = emptyList(),
) {
    val items: List<PackValidationItem> = immutableList(items)
    val warnings: List<PackDiagnostic> = immutableList(warnings)

    init {
        require(items.isNotEmpty()) { "validation report must contain at least one step" }
    }

    /** Every diagnostic collected by the failed steps, in step order. */
    val failures: List<PackDiagnostic>
        get() = items.filter { it.status == PackValidationStatus.FAIL }
            .flatMap { it.diagnostics }

    val failed: Boolean get() = failures.isNotEmpty()

    val stagingDiscarded: Boolean
        get() = items.firstOrNull { it.step == PackValidationStep.STAGING_CLEANUP }
            ?.status == PackValidationStatus.PASS

    /** True only when every step passed and the staging was discarded. */
    val passed: Boolean get() = !failed && notRunSteps.isEmpty() && stagingDiscarded

    val notRunSteps: List<PackValidationStep>
        get() = items.filter { it.status == PackValidationStatus.NOT_RUN }.map { it.step }

    fun item(step: PackValidationStep): PackValidationItem? =
        items.firstOrNull { it.step == step }

    override fun toString(): String =
        "PackValidationReport(pack=${manifest?.id?.value}, steps=${items.size}, failed=$failed)"
}