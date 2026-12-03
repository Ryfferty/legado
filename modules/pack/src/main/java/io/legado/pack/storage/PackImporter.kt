package io.legado.pack.storage

import io.legado.pack.api.ComponentSpec
import io.legado.pack.api.ImportPreview
import io.legado.pack.api.PackArchiveSpec
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackImportHint
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackUiSpec
import io.legado.pack.api.PackValidationStep
import io.legado.pack.api.RevisionId
import io.legado.pack.manifest.ManifestParseResult
import io.legado.pack.manifest.ManifestValidationContext
import io.legado.pack.manifest.PackManifestParser
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.CancellationException

internal data class PreparedPack(
    val preview: ImportPreview,
    val stagingDir: File,
    val manifestJson: String,
    val format: PackFormat,
    val baseRevision: RevisionId?,
    val baseEpoch: Long?,
    val preExistingPack: Boolean,
    val createdAtEpochMs: Long = System.currentTimeMillis(),
)

/**
 * Streams an untrusted import into the host-private staging area.
 *
 * No code is executed, no runtime provider is consulted and no registration is
 * touched. The preview token is random; the content hash is recomputed from the
 * staged tree at commit time, so an external file cannot change between
 * `prepareImport` and `commitImport`.
 */
internal class PackImporter(
    private val layout: io.legado.pack.api.PackStorageLayout,
    private val limits: PackResourceLimits,
    private val validationContext: ManifestValidationContext,
    /**
     * Cleanup I/O seam. Production uses [PackCleanupFileOps.Default]; tests
     * inject failures to cover the red-card branches that cannot be forced
     * portably with permissions/open handles.
     */
    private val cleanupFileOps: PackCleanupFileOps = PackCleanupFileOps.Default,
) {

    private val random = SecureRandom()

    fun prepare(
        input: InputStream,
        hint: PackImportHint,
        baseRevision: RevisionId?,
        baseEpoch: Long?,
        checkCancelled: () -> Unit = {},
        trace: ImportValidationTrace? = null,
    ): PreparedPack {
        trace?.expect(PackValidationStep.INPUT, PackValidationStep.FORMAT)
        ensureRoots()
        val token = newToken()
        val incoming = File(layout.packsRoot, PackStore.INCOMING_DIR)
        val tempFile = File(incoming, "$token.import")
        var stagingDir: File? = null
        var packId: io.legado.pack.api.PackId? = null
        try {
            trace.step(PackValidationStep.INPUT) {
                createIncomingFile(tempFile)
                copyInput(input, tempFile, checkCancelled)
            }
            checkCancelled()
            val format = trace.step(PackValidationStep.FORMAT) { detectFormat(tempFile) }
            val parsed = when (format) {
                PackFormat.ZIP -> {
                    trace?.expect(*ZIP_VALIDATION_STEPS)
                    prepareZip(tempFile, token, checkCancelled, trace)
                }

                PackFormat.USERSCRIPT -> {
                    trace?.expect(*USERSCRIPT_VALIDATION_STEPS)
                    prepareUserScript(tempFile, token, checkCancelled, trace)
                }
            }
            packId = parsed.manifest.id
            stagingDir = parsed.stagingDir
            val manifest = parsed.manifest
            trace.step(PackValidationStep.COMPONENTS) {
                validateComponentFiles(manifest, parsed.stagingDir)
            }
            trace.step(PackValidationStep.UI_ASSETS) {
                validateUiFiles(manifest, parsed.stagingDir)
            }
            val preview = ImportPreview(
                token = token,
                manifest = manifest,
                contentSha256 = parsed.contentSha256,
                warnings = parsed.warnings,
            )
            val prepared = PreparedPack(
                preview = preview,
                stagingDir = parsed.stagingDir,
                manifestJson = parsed.manifestJson,
                format = format,
                baseRevision = baseRevision,
                baseEpoch = baseEpoch,
                preExistingPack = layout.currentFile(manifest.id).isFile,
            )
            // Success path: the input temp file is no longer needed once the
            // content is staged. Record a failed delete in the report instead
            // of discarding File.delete()'s Boolean; `trace.recordCleanup`
            // appends, so the later staging discard result is preserved too.
            deleteIncomingTemp(tempFile)?.let { diagnostic ->
                trace?.recordCleanup(listOf(diagnostic))
            }
            return prepared
        } catch (e: CancellationException) {
            recordPrepareCleanup(trace, packId, stagingDir, tempFile)
            throw e
        } catch (e: Exception) {
            recordPrepareCleanup(trace, packId, stagingDir, tempFile)
            throw e
        }
    }

    fun verifyStagedContent(prepared: PreparedPack): RevisionId {
        val computed = when (prepared.format) {
            PackFormat.ZIP -> ContentHasher.digestDirectory(prepared.stagingDir)
            PackFormat.USERSCRIPT -> {
                val body = AtomicFiles.readText(
                    File(prepared.stagingDir, PackArchiveSpec.SINGLE_FILE_JS_ENTRY),
                    limits.maxPackBytes,
                    PackArchiveSpec.SINGLE_FILE_JS_ENTRY,
                )
                ContentHasher.digestUserscript(prepared.manifestJson, body)
            }
        }
        if (computed != prepared.preview.contentSha256) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.IO_FAILED,
                    message = "staged content changed after preview; import again",
                    path = "staging",
                ),
            )
        }
        return computed
    }

    /**
     * Removes a preview's staging. Failure is typed, not silent: when the
     * staging directory cannot be fully deleted the residue is reported as an
     * IO_FAILED exception (AtomicFiles.deleteRecursively signals residue via
     * its Boolean return, not via an exception), so callers such as manager
     * close() can surface the red card instead of leaving orphaned files.
     *
     * The same contract covers the empty pack skeleton: a rmdir that fails
     * while the directory is genuinely empty (open handle/permission) is an
     * IO red card, while content that legitimately appeared after the
     * emptiness checks (another preview's token, a rogue writer) keeps the
     * skeleton in place silently.
     */
    fun discard(prepared: PreparedPack) {
        val staging = prepared.stagingDir
        if (staging.exists() && !AtomicFiles.deleteRecursively(staging)) {
            val residual = AtomicFiles.residualPaths(staging)
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.IO_FAILED,
                    message = "cannot discard import staging; ${residual.size} entries remain",
                    path = "staging/${prepared.preview.token}",
                    details = mapOf(
                        "residualCount" to residual.size.toString(),
                        "residual" to residual.take(ResidualDetailLimit).joinToString(","),
                    ),
                ),
            )
        }
        if (!prepared.preExistingPack) {
            cleanupEmptyPackDir(prepared.preview.manifest.id)
        }
    }

    private data class ParsedStaging(
        val manifest: PackManifest,
        val manifestJson: String,
        val contentSha256: RevisionId,
        val stagingDir: File,
        val warnings: List<PackDiagnostic>,
    )

    private fun prepareZip(
        archive: File,
        token: String,
        checkCancelled: () -> Unit,
        trace: ImportValidationTrace?,
    ): ParsedStaging {
        val entries = trace.step(PackValidationStep.ARCHIVE_STRUCTURE) {
            PackZipArchive.listEntries(archive, limits)
        }
        val manifestText = trace.step(PackValidationStep.ARCHIVE_MANIFEST) {
            PackZipArchive.readManifest(archive, limits.maxManifestChars, limits)
        }
        val valid = parseWithTrace(trace, PackValidationStep.MANIFEST) {
            PackManifestParser(validationContext).parseJson(manifestText)
        }
        val manifest = valid.manifest
        val warnings = valid.warnings
        val staging = createStagingDir(manifest.id, token)
        trace?.recordStaging(staging)
        try {
            trace.step(PackValidationStep.ARCHIVE_EXTRACT) {
                PackZipArchive.extract(archive, entries, staging, limits, checkCancelled)
                checkCancelled()
            }
            val digest = trace.step(PackValidationStep.CONTENT_DIGEST) {
                ContentHasher.digestDirectory(staging)
            }
            trace?.recordContentSha256(digest)
            return ParsedStaging(
                manifest = manifest,
                manifestJson = ManifestJsonCodec.encode(manifest),
                contentSha256 = digest,
                stagingDir = staging,
                warnings = warnings,
            )
        } catch (e: Exception) {
            AtomicFiles.deleteRecursively(staging)
            cleanupEmptyPackDirBestEffort(manifest.id)
            throw e
        }
    }

    private fun prepareUserScript(
        sourceFile: File,
        token: String,
        checkCancelled: () -> Unit,
        trace: ImportValidationTrace?,
    ): ParsedStaging {
        val valid = parseWithTrace(trace, PackValidationStep.USERSCRIPT) {
            val source = try {
                decodeUtf8(AtomicFiles.readBytes(sourceFile, limits.maxPackBytes, sourceFile.name))
            } catch (e: CharacterCodingException) {
                throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.MANIFEST_INVALID,
                        message = "single-file pack is not valid UTF-8",
                        path = PackArchiveSpec.SINGLE_FILE_JS_ENTRY,
                    ),
                    e,
                )
            }
            checkCancelled()
            PackManifestParser(validationContext).parseUserScript(source)
        }
        val manifest = valid.manifest
        val body = valid.singleFileBody ?: throw PackException(
            PackDiagnostic(
                code = PackErrorCode.MANIFEST_INVALID,
                message = "single-file pack has no JavaScript body",
                path = PackArchiveSpec.SINGLE_FILE_JS_ENTRY,
            ),
        )
        val warnings = valid.warnings
        val staging = createStagingDir(manifest.id, token)
        trace?.recordStaging(staging)
        try {
            trace.step(PackValidationStep.ARCHIVE_EXTRACT) {
                val main = File(staging, PackArchiveSpec.SINGLE_FILE_JS_ENTRY)
                AtomicFiles.writeBytes(main, body.toByteArray(Charsets.UTF_8))
            }
            val manifestJson = ManifestJsonCodec.encode(manifest)
            val digest = trace.step(PackValidationStep.CONTENT_DIGEST) {
                val computed = ContentHasher.digestUserscript(manifestJson, body)
                checkCancelled()
                computed
            }
            trace?.recordContentSha256(digest)
            return ParsedStaging(
                manifest = manifest,
                manifestJson = manifestJson,
                contentSha256 = digest,
                stagingDir = staging,
                warnings = warnings,
            )
        } catch (e: Exception) {
            AtomicFiles.deleteRecursively(staging)
            cleanupEmptyPackDirBestEffort(manifest.id)
            throw e
        }
    }

    /**
     * Parses a manifest (ZIP JSON or single-file header) through [trace].
     *
     * Without a trace this keeps the historical contract: the first diagnostic
     * of an [ManifestParseResult.Invalid] is thrown as a [PackException]. With a
     * trace, every diagnostic the parser collected is recorded on the step, so
     * the validation report can show all field errors at once instead of only
     * the first one.
     */
    private fun parseWithTrace(
        trace: ImportValidationTrace?,
        step: PackValidationStep,
        parse: () -> ManifestParseResult,
    ): ManifestParseResult.Valid {
        val result: ManifestParseResult = if (trace == null) {
            parse()
        } else {
            trace.stage(step, ::manifestValidationDiagnostics) {
                when (val parsed = parse()) {
                    is ManifestParseResult.Valid -> parsed
                    is ManifestParseResult.Invalid ->
                        throw ImportValidationRejection(parsed.diagnostics)
                }
            }
        }
        return when (result) {
            is ManifestParseResult.Valid -> {
                trace?.recordManifest(result.manifest)
                trace?.recordWarnings(result.warnings)
                result
            }

            is ManifestParseResult.Invalid -> throw PackException(result.diagnostics.first())
        }
    }

    private fun validateComponentFiles(manifest: PackManifest, staging: File) {
        val root = staging.canonicalFile
        manifest.components.forEach { component ->
            val relative = when (component) {
                is ComponentSpec.Js -> component.entry
                is ComponentSpec.Dex -> component.path
                is ComponentSpec.Native -> component.path
            }
            val file = File(root, relative.value).canonicalFile
            val rootPath = root.path
            if (file.path != rootPath && !file.path.startsWith(rootPath + File.separator)) {
                throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.COMPONENT_MISSING,
                        message = "component '${component.id}' path escapes the pack",
                        path = relative.value,
                    ),
                )
            }
            if (!file.isFile) {
                throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.COMPONENT_MISSING,
                        message = "component '${component.id}' file '${relative.value}' is missing",
                        path = relative.value,
                        details = mapOf("component" to component.id, "kind" to component.kind.wire),
                    ),
                )
            }
        }
    }

    /**
     * Import-time validation of declared UI assets. Icon files and WebView
     * pages are pack-relative paths: they must resolve inside staging, exist,
     * and icons must stay within [PackArchiveSpec.MAX_ICON_FILE_BYTES].
     *
     * Pixel dimensions are deliberately not checked here — the manifest
     * parser is side-effect free and the JVM import path has no image
     * decoder; the rendering host validates them before display.
     */
    private fun validateUiFiles(manifest: PackManifest, staging: File) {
        val root = staging.canonicalFile
        val rootPath = root.path
        manifest.ui.all().forEach { spec ->
            val relative = when (spec) {
                is PackUiSpec.Icon -> spec.path
                is PackUiSpec.Page -> spec.path ?: return@forEach
                else -> return@forEach
            }
            val file = File(root, relative.value).canonicalFile
            if (file.path != rootPath && !file.path.startsWith(rootPath + File.separator)) {
                throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.COMPONENT_MISSING,
                        message = "UI '${spec.id}' path escapes the pack",
                        path = relative.value,
                        details = mapOf("ui" to spec.id, "kind" to spec.kind.wire),
                    ),
                )
            }
            if (!file.isFile) {
                throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.COMPONENT_MISSING,
                        message = "UI '${spec.id}' file '${relative.value}' is missing",
                        path = relative.value,
                        details = mapOf("ui" to spec.id, "kind" to spec.kind.wire),
                    ),
                )
            }
            if (spec is PackUiSpec.Icon && file.length() > PackArchiveSpec.MAX_ICON_FILE_BYTES) {
                throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.IMPORT_LIMIT_EXCEEDED,
                        message = "UI icon '${spec.id}' exceeds " +
                            "${PackArchiveSpec.MAX_ICON_FILE_BYTES} bytes",
                        path = relative.value,
                        details = mapOf(
                            "ui" to spec.id,
                            "bytes" to file.length().toString(),
                        ),
                    ),
                )
            }
        }
    }

    private fun createStagingDir(id: io.legado.pack.api.PackId, token: String): File {
        val staging = layout.stagingDir(id, token)
        val parent = staging.parentFile
            ?: throw AtomicFiles.ioFailure("staging directory has no parent", staging)
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw AtomicFiles.ioFailure("cannot create staging directory", parent)
        }
        if (!staging.mkdirs() && !staging.isDirectory) {
            throw AtomicFiles.ioFailure("cannot create staging directory", staging)
        }
        return staging
    }

    private fun copyInput(input: InputStream, target: File, checkCancelled: () -> Unit) {
        var total = 0L
        try {
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    checkCancelled()
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > limits.maxPackBytes) {
                        throw PackException(
                            PackDiagnostic(
                                code = PackErrorCode.IMPORT_LIMIT_EXCEEDED,
                                message = "import exceeds ${limits.maxPackBytes} bytes",
                                path = "import",
                            ),
                        )
                    }
                    output.write(buffer, 0, read)
                }
                output.flush()
                output.fd.sync()
            }
        } catch (e: PackException) {
            target.delete()
            throw e
        } catch (e: IOException) {
            target.delete()
            throw AtomicFiles.ioFailure("cannot stage import: ${e.message}", target, e)
        }
        if (total == 0L) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.MANIFEST_INVALID,
                    message = "import is empty",
                    path = "import",
                ),
            )
        }
    }

    private fun detectFormat(file: File): PackFormat {
        val first = ByteArray(4)
        val read = file.inputStream().use { it.read(first) }
        if (read >= 2 && first[0] == 'P'.code.toByte() && first[1] == 'K'.code.toByte()) {
            return PackFormat.ZIP
        }
        return PackFormat.USERSCRIPT
    }

    private fun cleanupStaging(id: io.legado.pack.api.PackId?, staging: File?) {
        staging?.let { AtomicFiles.deleteRecursively(it) }
        id?.let { cleanupEmptyPackDirBestEffort(it) }
    }

    /**
     * Creates the shared `.incoming` directory and this import's temp file
     * under [incomingLock]. Holding the lock while the temp file exists means
     * [discardEmptyIncomingDir] can only delete the directory when no import
     * is between "check the directory" and "create my temp file", so the
     * zero-install validation path can remove the shared directory without
     * racing a concurrent import.
     */
    private fun createIncomingFile(tempFile: File) {
        val incoming = tempFile.parentFile
            ?: throw AtomicFiles.ioFailure("import file has no parent", tempFile)
        synchronized(incomingLock) {
            if (!incoming.exists() && !incoming.mkdirs() && !incoming.isDirectory) {
                throw AtomicFiles.ioFailure("cannot create import directory", incoming)
            }
            try {
                if (!tempFile.createNewFile() && !tempFile.isFile) {
                    throw AtomicFiles.ioFailure("cannot create import file", tempFile)
                }
            } catch (e: IOException) {
                throw AtomicFiles.ioFailure("cannot create import file: ${e.message}", tempFile, e)
            }
        }
    }

    /**
     * Removes the empty shared `.incoming` directory. Only used after a
     * validation run so that "validate only" leaves no filesystem trace; a
     * concurrent import keeps the directory alive through its temp file.
     *
     * Returns the residual diagnostics instead of hiding failures: a directory
     * that cannot be enumerated or an empty directory that cannot be removed is
     * an IO red card. A non-empty directory is left for its concurrent/importer
     * owner and is not this run's residue.
     */
    fun discardEmptyIncomingDir(): List<PackDiagnostic> {
        synchronized(incomingLock) {
            val incoming = File(layout.packsRoot, PackStore.INCOMING_DIR)
            if (!incoming.isDirectory) return emptyList()
            val children = cleanupFileOps.listFiles(incoming)
                ?: return listOf(
                    PackDiagnostic(
                        code = PackErrorCode.IO_FAILED,
                        message = "cannot enumerate import directory",
                        path = PackStore.INCOMING_DIR,
                    ),
                )
            if (children.isNotEmpty()) return emptyList()
            if (cleanupFileOps.delete(incoming) || !incoming.exists()) return emptyList()
            return listOf(
                PackDiagnostic(
                    code = PackErrorCode.IO_FAILED,
                    message = "cannot remove empty import directory",
                    path = PackStore.INCOMING_DIR,
                ),
            )
        }
    }

    /**
     * Failure-path cleanup for a validation trace. The regular import path
     * keeps the historical best-effort behavior; with a trace the residue is
     * collected as a typed IO red card instead of being dropped.
     */
    private fun recordPrepareCleanup(
        trace: ImportValidationTrace?,
        packId: io.legado.pack.api.PackId?,
        stagingDir: File?,
        tempFile: File,
    ) {
        if (trace == null) {
            try {
                cleanupStaging(packId, stagingDir)
            } finally {
                cleanupFileOps.delete(tempFile)
            }
            return
        }
        // A failure inside prepareZip/prepareUserScript returns before the
        // outer variables are assigned; the trace records the pack id and the
        // staging directory as soon as they exist so residue is still checked.
        val trackedId = packId ?: trace.manifest?.id
        val trackedStaging = stagingDir ?: trace.stagingDir
        val diagnostics = runCatching { cleanupStagingTracked(trackedId, trackedStaging) }
            .getOrElse { listOf(validationDiagnostics(it).first()) }
            .toMutableList()
        deleteIncomingTemp(tempFile)?.let { diagnostics += it }
        trace.recordCleanup(diagnostics)
    }

    private fun cleanupStagingTracked(
        id: io.legado.pack.api.PackId?,
        staging: File?,
    ): List<PackDiagnostic> {
        if (staging == null) {
            if (id != null) {
                return runCatching { cleanupEmptyPackDir(id) }
                    .exceptionOrNull()
                    ?.let { listOf(diagnosticOf(it, id)) }
                    ?: emptyList()
            }
            return emptyList()
        }
        val diagnostics = ArrayList<PackDiagnostic>(1)
        if (staging.exists() && !AtomicFiles.deleteRecursively(staging)) {
            val residual = AtomicFiles.residualPaths(staging)
            diagnostics += PackDiagnostic(
                code = PackErrorCode.IO_FAILED,
                message = "cannot discard import staging during validation; " +
                    "${residual.size} entries remain",
                path = "staging/${staging.name}",
                details = mapOf(
                    "residualCount" to residual.size.toString(),
                    "residual" to residual.take(ResidualDetailLimit).joinToString(","),
                ),
            )
        }
        id?.let {
            runCatching { cleanupEmptyPackDir(it) }.onFailure { error ->
                diagnostics += diagnosticOf(error, it)
            }
        }
        return diagnostics
    }

    private fun diagnosticOf(
        error: Throwable,
        id: io.legado.pack.api.PackId,
    ): PackDiagnostic = (error as? PackException)?.diagnostic ?: PackDiagnostic(
        code = PackErrorCode.IO_FAILED,
        message = "cannot reclaim the empty pack skeleton: ${error.message}",
        path = id.value,
    )

    private fun deleteIncomingTemp(tempFile: File): PackDiagnostic? {
        if (cleanupFileOps.delete(tempFile) || !tempFile.exists()) return null
        return PackDiagnostic(
            code = PackErrorCode.IO_FAILED,
            message = "cannot remove interrupted import file",
            path = tempFile.name,
        )
    }

    /**
     * Failure-path variant of [cleanupEmptyPackDir]: the original import error
     * must remain the reported one, so a skeleton-reclaim failure during error
     * cleanup is not allowed to mask it. The residue stays on disk for the
     * next discard or the startup scan to report.
     */
    private fun cleanupEmptyPackDirBestEffort(id: io.legado.pack.api.PackId) {
        runCatching { cleanupEmptyPackDir(id) }
    }

    /**
     * Reclaims the pack skeleton directory only when nothing of the pack
     * remains. Callers delete their own staging token directory first; this
     * must never wipe other tokens: an in-flight preview of the same pack
     * still owns them (prepareImport eviction and commit run concurrently
     * with other previews).
     *
     * The reclaim itself is rmdir-only: every delete is a plain
     * non-recursive `File.delete()`, which succeeds only on an empty
     * directory. The emptiness checks above can race with another prepare
     * creating a new staging token (or any writer adding content) between
     * the check and the delete; recursive deletion would destroy that new
     * content, while a rmdir that fails on a directory which now has content
     * just leaves the skeleton behind for the next reclaim or startup scan.
     *
     * A rmdir that fails on a directory that is still empty, however, is a
     * real IO failure (open handle/permission) and is reported as a typed
     * IO red card instead of letting the caller assume the skeleton is gone.
     */
    private fun cleanupEmptyPackDir(id: io.legado.pack.api.PackId) {
        if (layout.currentFile(id).exists()) return
        val packDir = layout.packDir(id)
        if (!packDir.isDirectory) return
        if (hasEntries(layout.dataDir(id))) return
        if (hasEntries(layout.codeRoot(id))) return
        if (hasEntries(layout.stagingRoot(id))) return
        val undeletable = ArrayList<File>()
        deleteSkeletonDir(layout.stagingRoot(id))?.let { undeletable += it }
        deleteSkeletonDir(layout.dataDir(id))?.let { undeletable += it }
        deleteSkeletonDir(layout.codeRoot(id))?.let { undeletable += it }
        deleteSkeletonDir(layout.kvDir(id))?.let { undeletable += it }
        deleteSkeletonDir(layout.logsDir(id))?.let { undeletable += it }
        deleteSkeletonDir(layout.cookiesDir(id))?.let { undeletable += it }
        deleteSkeletonDir(layout.optDir(id))?.let { undeletable += it }
        if (!packDir.delete() && !hasEntries(packDir)) {
            // The pack dir itself is empty but could not be removed; the
            // children were either reclaimed or kept for a legitimate reason
            // already accounted for above.
            undeletable += packDir
        }
        if (undeletable.isNotEmpty()) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.IO_FAILED,
                    message = "cannot reclaim the empty pack skeleton; " +
                        "${undeletable.size} empty directories remain",
                    path = id.value,
                    details = mapOf(
                        "residualCount" to undeletable.size.toString(),
                        "residual" to undeletable.joinToString(",") { it.name },
                    ),
                ),
            )
        }
    }

    /**
     * One rmdir attempt with failure classification. Returns null when the
     * directory is gone (or never existed) or when a failed rmdir was saved
     * by new content appearing under it (another preview's token: the caller
     * keeps the skeleton silently). Returns the directory itself when a
     * still-empty directory could not be removed — an IO failure to report.
     */
    private fun deleteSkeletonDir(directory: File): File? {
        if (deleteDirIfEmpty(directory)) return null
        return if (hasEntries(directory)) null else directory
    }

    /** Unknown directory content counts as "not empty"; the pack dir is kept. */
    private fun hasEntries(directory: File): Boolean {
        if (!directory.exists()) return false
        val children = directory.listFiles() ?: return true
        return children.isNotEmpty()
    }

    /**
     * Non-recursive rmdir: deletes [directory] only when it is an empty
     * directory. A directory that does not exist counts as reclaimed; a
     * non-directory entry is left untouched for the startup scan to judge.
     */
    private fun deleteDirIfEmpty(directory: File): Boolean {
        if (!directory.exists()) return true
        if (!directory.isDirectory) return false
        return directory.delete()
    }

    private fun ensureRoots() {
        val root = layout.packsRoot
        if (!root.exists() && !root.mkdirs() && !root.isDirectory) {
            throw AtomicFiles.ioFailure("cannot create packs root", root)
        }
    }

    private fun newToken(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return PackHex.encode(bytes)
    }

    private fun decodeUtf8(bytes: ByteArray): String {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return decoder.decode(ByteBuffer.wrap(bytes)).toString()
    }

    companion object {
        /** Cap for residual paths inlined into a discard failure diagnostic. */
        private const val ResidualDetailLimit = 8
    }
}

/**
 * File-system operations used by import cleanup. Production delegates to
 * [File.delete]/[File.listFiles]; tests inject deterministic failures so the
 * "cleanup failure is a red card" branches are covered on every platform.
 */
internal interface PackCleanupFileOps {

    fun delete(file: File): Boolean

    fun listFiles(directory: File): Array<File>?

    companion object {
        val Default: PackCleanupFileOps = object : PackCleanupFileOps {
            override fun delete(file: File): Boolean = file.delete()

            override fun listFiles(directory: File): Array<File>? = directory.listFiles()
        }
    }
}

/**
 * Serializes creation of `.incoming` + this import's temp file against
 * [PackImporter.discardEmptyIncomingDir]: the directory is only removed while
 * it is empty and no prepare is between its existence check and file creation.
 */
private val incomingLock = Any()

private val ZIP_VALIDATION_STEPS = arrayOf(
    PackValidationStep.ARCHIVE_STRUCTURE,
    PackValidationStep.ARCHIVE_MANIFEST,
    PackValidationStep.MANIFEST,
    PackValidationStep.ARCHIVE_EXTRACT,
    PackValidationStep.CONTENT_DIGEST,
    PackValidationStep.COMPONENTS,
    PackValidationStep.UI_ASSETS,
)

private val USERSCRIPT_VALIDATION_STEPS = arrayOf(
    PackValidationStep.USERSCRIPT,
    PackValidationStep.ARCHIVE_EXTRACT,
    PackValidationStep.CONTENT_DIGEST,
    PackValidationStep.COMPONENTS,
    PackValidationStep.UI_ASSETS,
)