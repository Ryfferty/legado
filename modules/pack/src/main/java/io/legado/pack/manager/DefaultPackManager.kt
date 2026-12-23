package io.legado.pack.manager

import io.legado.pack.api.CancellationSignal
import io.legado.pack.api.CommandSpec
import io.legado.pack.api.ComponentKind
import io.legado.pack.api.ComponentSpec
import io.legado.pack.api.DiagnosticEvent
import io.legado.pack.api.ImportPreview
import io.legado.pack.api.NativeInstanceMode
import io.legado.pack.api.NativeLoadMode
import io.legado.pack.api.NativeLoadModeAware
import io.legado.pack.api.NativeLoadModeReader
import io.legado.pack.api.NativeLoadModeSnapshot
import io.legado.pack.api.NativeLoadPolicy
import io.legado.pack.api.NativeLoadPolicyAwareProvider
import io.legado.pack.api.NativeLoadPolicyResolver
import io.legado.pack.api.NativeLoadPolicySource
import io.legado.pack.api.NativePendingRestart
import io.legado.pack.api.NativeRestartKind
import io.legado.pack.api.PackCallContext
import io.legado.pack.api.PackCallStatus
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackCancelledException
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackDiagnosticListener
import io.legado.pack.api.PackDiagnosticsReader
import io.legado.pack.api.PackEntryPoint
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackEventReader
import io.legado.pack.api.PackEventTap
import io.legado.pack.api.PackException
import io.legado.pack.api.PackExecutionPolicy
import io.legado.pack.api.PackGrant
import io.legado.pack.api.PackHostEnvironment
import io.legado.pack.api.PackId
import io.legado.pack.api.PackImportHint
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackInstance
import io.legado.pack.api.PackInvocation
import io.legado.pack.api.PackJsProtocol
import io.legado.pack.api.PackLibVersion
import io.legado.pack.api.PackLogger
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackLoadCounts
import io.legado.pack.api.PackMetrics
import io.legado.pack.api.PackManager
import io.legado.pack.api.PackMcpCommandAuthority
import io.legado.pack.api.PackMetricsReader
import io.legado.pack.api.PackMetricsSnapshot
import io.legado.pack.api.PackRef
import io.legado.pack.api.PackResourceLimits
import io.legado.pack.api.PackResult
import io.legado.pack.api.PackRuntimeInvocation
import io.legado.pack.api.PackRuntimeInvoker
import io.legado.pack.api.PackRuntimeNetwork
import io.legado.pack.api.PackRuntimeProvider
import io.legado.pack.api.PackState
import io.legado.pack.api.PackStorageLayout
import io.legado.pack.api.PackTimeoutException
import io.legado.pack.api.PackValidationReport
import io.legado.pack.api.PackValidationStep
import io.legado.pack.api.PackWorkerCpuClock
import io.legado.pack.api.PackHostRuntimeMetricsSource
import io.legado.pack.api.RelativePath
import io.legado.pack.api.RevisionId
import io.legado.pack.api.SelfTestCaseResult
import io.legado.pack.api.SelfTestReport
import io.legado.pack.api.SelfTestStatus
import io.legado.pack.api.UninstallReport
import io.legado.pack.api.RuntimeAvailability
import io.legado.pack.diagnostics.PackDiagnosticsStore
import io.legado.pack.diagnostics.PackLogEntry
import io.legado.pack.diagnostics.PackLogStore
import io.legado.pack.diagnostics.PackMetricsTracker
import io.legado.pack.diagnostics.PackScheduledTaskContext
import io.legado.pack.diagnostics.PackSupportActivityTracker
import io.legado.pack.diagnostics.PackSupportEventType
import io.legado.pack.diagnostics.SelfTestReportStore
import io.legado.pack.primitives.PackComponentInvokerImpl
import io.legado.pack.primitives.PackCryptoImpl
import io.legado.pack.primitives.PackEpochGuard
import io.legado.pack.primitives.PackHttpClientImpl
import io.legado.pack.primitives.PackKeyValueStoreImpl
import io.legado.pack.primitives.PackLoggerImpl
import io.legado.pack.primitives.PackPrimitivesContext
import io.legado.pack.registry.PackRegistration
import io.legado.pack.registry.PackRegistry
import io.legado.pack.registry.RegistrationResult
import io.legado.pack.runtime.isResidentLoadFailure
import io.legado.pack.storage.ContentHasher
import io.legado.pack.storage.ImportValidationTrace
import io.legado.pack.storage.ManifestJsonCodec
import io.legado.pack.storage.PackCleanupFileOps
import io.legado.pack.storage.PackFormat
import io.legado.pack.storage.PackHex
import io.legado.pack.storage.PackInstallLedger
import io.legado.pack.storage.PackImporter
import io.legado.pack.storage.PackStore
import io.legado.pack.storage.PreparedPack
import io.legado.pack.storage.StoredPack
import io.legado.pack.storage.AtomicFiles
import io.legado.pack.storage.validationDiagnostics
import io.legado.pack.manifest.ManifestValidationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.security.SecureRandom
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Concrete pack lifecycle manager.
 *
 * Design invariants:
 * * import/commit/enable only publish metadata + registry entries; no runtime
 *   provider is touched until the first invoke/self-test;
 * * each pack has at most one daemon worker with a bounded queue, created
 *   lazily and reclaimed after idling;
 * * disable/uninstall first reject new calls and revoke registration, then
 *   cancel and wait for package code within the close budget;
 * * a call that times out and does not stop quarantines the pack
 *   (NEEDS_RESTART) instead of spawning replacement threads;
 * * a call whose waiting caller thread is interrupted is stopped through the same
 *   bounded mechanism (CANCELLED, or NEEDS_RESTART when the job does not stop) and
 *   the caller's interrupt status is restored;
 * * every primitive and every result delivery re-checks the revision epoch.
 */
class DefaultPackManager internal constructor(
    private val environment: PackHostEnvironment,
    private val registry: PackRegistry,
    private val limits: PackResourceLimits,
    private val executionPolicy: PackExecutionPolicy,
    /**
     * Optional host-owned dynamic write-tool authority. The import-time
     * [PackGrant] cannot observe later write toggles; a host that keeps a
     * separate write-grant store can pass a predicate here so manager
     * admission and the host UI agree. Defaults to no dynamic grant.
     */
    private val dynamicWriteToolGrant: ((PackRef, PackManifest, String) -> Boolean)?,
    cleanupFileOps: PackCleanupFileOps,
) : PackManager, PackRuntimeInvoker, PackDiagnosticsReader, PackMetricsReader, PackEventReader,
    NativeLoadModeReader, PackEventTap, AutoCloseable {

    /**
     * Production constructor. The cleanup I/O seam stays on the internal
     * primary constructor so tests in this module can force deterministic
     * staging/`.incoming` delete failures without exposing a test hook in the
     * public API.
     */
    constructor(
        environment: PackHostEnvironment,
        registry: PackRegistry,
        limits: PackResourceLimits = PackResourceLimits(),
        executionPolicy: PackExecutionPolicy = PackExecutionPolicy(),
        dynamicWriteToolGrant: ((PackRef, PackManifest, String) -> Boolean)? = null,
    ) : this(
        environment,
        registry,
        limits,
        executionPolicy,
        dynamicWriteToolGrant,
        PackCleanupFileOps.Default,
    )

    private val layout = PackStorageLayout(environment.packsRoot)
    private val validationContext = ManifestValidationContext(
        frameworkPackLibVersion = environment.frameworkPackLibVersion,
        supportedSchemaVersion = PackManifest.SCHEMA_VERSION,
        maxContentChars = limits.maxManifestChars,
    )
    private val store = PackStore(layout, validationContext)
    private val importer = PackImporter(layout, limits, validationContext, cleanupFileOps)

    /**
     * Admission epochs stay monotonic across an uninstall/reinstall of the
     * same pack id: host-side grant bookkeeping binds permissions to
     * (id, revision, epoch, hash), and a reinstall that restarts at epoch 1
     * would make a previously revoked grant match again after the revocation
     * write failed. The high-water mark lives outside the pack directory and
     * survives deletion; see [PackInstallLedger].
     */
    private val installLedger = PackInstallLedger(layout.packsRoot)

    private val stateLock = Any()
    private val persistLock = Any()
    private val mutationLock = ReentrantLock()
    private val random = SecureRandom()

    /** 管理器作用域内的 record 换代数（X3 lifetime.generation）。 */
    private val recordGenerationCounter = AtomicLong()

    /** 宿主未注入 CPU 时钟时只记一次 unavailable，避免每次 plan 进 stateLock。 */
    @Volatile
    private var cpuClockMissingNoted = false

    private val records = LinkedHashMap<PackId, PackRecord>()
    private val previews = LinkedHashMap<String, PreparedPack>()
    private val activeCalls = LinkedHashMap<String, ActiveCall>()

    /**
     * Process-lifetime active-pack witness for the crash snapshot (batch 6,
     * contract C1). It is updated only on real execution admission/completion
     * and on lifecycle transitions that invalidate an identity; reads by the
     * crash handler go through the published immutable snapshot only and never
     * reach this manager or its locks.
     */
    private val supportActivity = PackSupportActivityTracker()

    /**
     * Load failures whose trusted code stayed mapped in this process (native
     * dlopen succeeded, a later step failed), keyed by pack id.
     *
     * This witness deliberately lives outside [records]: disable advances the
     * admission epoch and uninstall removes the record *before* either waits
     * for an in-flight load, so the record-scoped runtimeNeedsRestart mark is
     * rejected exactly when such a failure lands. The entry below survives
     * both mutations; disable/uninstall read it back after the pack's worker
     * drained and fold it into their residency verdict.
     */
    private val residentLoadFailures = LinkedHashMap<PackId, PackDiagnostic>()
    private val componentCallDepth = ThreadLocal<Int>()

    @Volatile
    private var closed = false

    private val diagnosticsStore = PackDiagnosticsStore()
    private val logStore = PackLogStore(layout, limits) { diagnostic ->
        diagnosticsStore.record(null, null, diagnostic.code, diagnostic.message, diagnostic.path, diagnostic.details)
    }
    private val selfTestStore = SelfTestReportStore(layout) { diagnostic ->
        diagnosticsStore.record(null, null, diagnostic.code, diagnostic.message, diagnostic.path, diagnostic.details)
    }

    init {
        store.ensureRoot()
        recoverFromDisk()
    }

    // ------------------------------------------------------------------
    // PackManager: import
    // ------------------------------------------------------------------

    override suspend fun prepareImport(
        input: InputStream,
        hint: PackImportHint,
    ): ImportPreview = withContext(Dispatchers.IO) {
        ensureOpen()
        val job = kotlinx.coroutines.currentCoroutineContext()[Job]
        val checkCancelled = {
            if (job != null && !job.isActive) {
                throw CancellationException("pack import cancelled")
            }
        }
        val raw = importer.prepare(
            input = input,
            hint = hint,
            baseRevision = null,
            baseEpoch = null,
            checkCancelled = checkCancelled,
        )
        val existing = synchronized(stateLock) { records[raw.preview.manifest.id]?.stored }
        val prepared = raw.copy(
            baseRevision = existing?.revision,
            baseEpoch = existing?.epoch,
            preExistingPack = existing != null,
        )
        val discarded = ArrayList<PreparedPack>()
        var publishRejected = false
        val now = System.currentTimeMillis()
        synchronized(stateLock) {
            // The closed check at the entry ran before the (long, unlocked)
            // staging work; close() may have drained and returned since. The
            // publication must re-validate under the same lock that close()
            // clears the map with, otherwise a manager that is already closed
            // would silently keep new staging alive.
            if (closed) {
                publishRejected = true
                // Reclaim the preparation that completed after close instead
                // of leaving its staging behind with no owner.
                discarded += prepared
            } else {
                previews[prepared.preview.token] = prepared
                val iterator = previews.entries.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    val expired = now - entry.value.createdAtEpochMs > PendingPreviewTtlMs
                    val overCapacity = previews.size > MaxPendingPreviews
                    if (!expired && !overCapacity) break
                    iterator.remove()
                    discarded += entry.value
                }
            }
        }
        discarded.forEach { evicted ->
            // Evicted/closed preparations are background cleanup: a discard
            // failure is reported as an IO red card instead of failing the
            // fresh import that triggered the eviction (or being swallowed).
            runCatching { importer.discard(evicted) }.onFailure { error ->
                diagnosticsStore.record(
                    null,
                    null,
                    PackErrorCode.IO_FAILED,
                    "cannot discard import staging: ${error.message}",
                    path = "staging/${evicted.preview.token}",
                )
            }
        }
        if (publishRejected) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.INTERNAL,
                    message = "pack manager is closed",
                ),
            )
        }
        prepared.preview
    }

    override suspend fun commitImport(previewToken: String, grant: PackGrant): PackInfo =
        withContext(Dispatchers.IO) {
            mutationLock.withLock { commitImportLocked(previewToken, grant) }
        }

    /**
     * Validate-only import: the same staging/validation pass as
     * [prepareImport], but no preview token is published and the staging is
     * discarded before the report is returned. A discard failure is reported
     * as an IO red card inside the report (and the diagnostics store) instead
     * of being swallowed; a cancellation still propagates after cleanup. The
     * same `STAGING_CLEANUP` item also covers the input temp file and the
     * shared `.incoming` directory, so those failures cannot be hidden either.
     *
     * A cancelled caller never receives the report, so every cleanup failure
     * this run collected (including the importer's staging/input-temp residue
     * recorded on the trace) is persisted to the diagnostics store before the
     * cancellation propagates; otherwise a cancellation that races a failed
     * delete would leave residue with no red card anywhere.
     */
    override suspend fun validateImport(
        input: InputStream,
        hint: PackImportHint,
    ): PackValidationReport = withContext(Dispatchers.IO) {
        ensureOpen()
        val job = kotlinx.coroutines.currentCoroutineContext()[Job]
        val checkCancelled = {
            if (job != null && !job.isActive) {
                throw CancellationException("pack import validation cancelled")
            }
        }
        val trace = ImportValidationTrace()
        var prepared: PreparedPack? = null
        try {
            prepared = importer.prepare(
                input = input,
                hint = hint,
                baseRevision = null,
                baseEpoch = null,
                checkCancelled = checkCancelled,
                trace = trace,
            )
        } catch (e: CancellationException) {
            // The importer already reclaimed its staging and temp file and
            // recorded any residue on the trace; the shared `.incoming`
            // directory is reclaimed here. There is no report on this path,
            // so consume both sources and persist them as red cards instead
            // of dropping them together with the cancelled validation.
            val cleanupFailures = ArrayList<PackDiagnostic>(trace.cleanupFailures())
            runCatching { importer.discardEmptyIncomingDir() }
                .onSuccess { cleanupFailures += it }
                .onFailure { error -> cleanupFailures += validationDiagnostics(error).first() }
            persistCleanupFailures(cleanupFailures)
            throw e
        } catch (e: Exception) {
            if (!trace.hasFailure) {
                trace.recordUnattributedFailure(validationDiagnostics(e).first())
            }
        }
        val cleanupFailures = ArrayList<PackDiagnostic>()
        try {
            prepared?.let { cleanupFailures += discardValidatedStaging(it) }
            // The shared `.incoming` directory and the input temp file are part
            // of the zero-residue contract too: merge their cleanup diagnostics
            // into the same STAGING_CLEANUP item instead of discarding the
            // return value.
            cleanupFailures += importer.discardEmptyIncomingDir()
        } finally {
            // Record and persist before the post-cleanup cancellation checks:
            // a caller cancelled on those checks would never see the report,
            // so the complete cleanup set (including input-temp failures the
            // importer recorded on its success path) must already be durable.
            trace.recordCleanup(cleanupFailures)
            persistCleanupFailures(trace.cleanupFailures())
        }
        ensureOpen()
        checkCancelled()
        trace.build()
    }

    /**
     * Persists validation cleanup failures to the diagnostics store. Used on
     * the success path and, crucially, on cancellation paths where the
     * validation report is never returned.
     */
    private fun persistCleanupFailures(diagnostics: List<PackDiagnostic>) {
        diagnostics.forEach { diagnostic ->
            diagnosticsStore.record(
                null,
                null,
                diagnostic.code,
                diagnostic.message,
                diagnostic.path,
                diagnostic.details,
            )
        }
    }

    /**
     * Cleanup failures accumulated on the trace so far. The report builder is
     * the existing public view of that item; reading it here keeps the trace
     * contract unchanged.
     */
    private fun ImportValidationTrace.cleanupFailures(): List<PackDiagnostic> =
        build().item(PackValidationStep.STAGING_CLEANUP)?.diagnostics ?: emptyList()

    /**
     * Public token-level discard for an uncommitted preview. The token map is
     * the only lookup: an unknown/expired/committed token is a no-op and can
     * never resolve to an installed revision. Runs under [mutationLock] so a
     * concurrent commit either removes the token first (discard no-op) or
     * fails [PackErrorCode.INVALID_REQUEST] after the staging is gone.
     */
    override suspend fun discardImport(previewToken: String) {
        withContext(Dispatchers.IO) {
            ensureOpen()
            mutationLock.withLock {
                val prepared = synchronized(stateLock) { previews.remove(previewToken) }
                    ?: return@withLock
                try {
                    importer.discard(prepared)
                } catch (e: Exception) {
                    val diagnostic = validationDiagnostics(e).first()
                    diagnosticsStore.record(
                        null,
                        null,
                        diagnostic.code,
                        diagnostic.message,
                        diagnostic.path,
                        diagnostic.details,
                    )
                    throw e
                }
            }
        }
    }

    /**
     * Discards the staged validation content and returns the failure instead
     * of hiding it. The caller records it on the trace and persists it; the
     * return-value contract keeps the persistence valid on cancellation paths
     * too.
     */
    private fun discardValidatedStaging(prepared: PreparedPack): List<PackDiagnostic> {
        return try {
            importer.discard(prepared)
            emptyList()
        } catch (e: Exception) {
            listOf(validationDiagnostics(e).first())
        }
    }

    private fun commitImportLocked(previewToken: String, grant: PackGrant): PackInfo {
        ensureOpen()
        val prepared = synchronized(stateLock) { previews[previewToken] }
            ?: throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.INVALID_REQUEST,
                    message = "unknown or expired import preview; prepare the import again",
                    path = "import",
                ),
            )
        if (!prepared.stagingDir.isDirectory) {
            synchronized(stateLock) { previews.remove(previewToken) }
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.INVALID_REQUEST,
                    message = "staged import content is no longer available; prepare the import again",
                    path = "staging",
                ),
            )
        }
        val manifest = try {
            ManifestJsonCodec.decode(prepared.manifestJson, validationContext)
        } catch (e: Exception) {
            synchronized(stateLock) { previews.remove(previewToken) }
            discardPreparedStaging(prepared)
            throw e
        }
        val id = manifest.id
        if (id != prepared.preview.manifest.id || manifest != prepared.preview.manifest) {
            synchronized(stateLock) { previews.remove(previewToken) }
            discardPreparedStaging(prepared)
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.MANIFEST_INVALID,
                    message = "staged manifest changed after preview",
                    path = "manifest",
                ),
            )
        }
        val revision = importer.verifyStagedContent(prepared)

        if (!grant.approves(manifest.permissions)) {
            val permissions = manifest.permissions
            val diagnostic = if (permissions.requiresOpenNetworkApproval && !grant.networkOpenApproved) {
                PackDiagnostic(
                    code = PackErrorCode.NETWORK_OPEN_REQUIRES_CONSENT,
                    message = "open network access requires explicit approval for this permission hash",
                    path = "grant",
                )
            } else {
                PackDiagnostic(
                    code = PackErrorCode.PERMISSION_DENIED,
                    message = "grant does not match the manifest permission hash",
                    path = "grant",
                )
            }
            // Keep the preview so the host can show permissions and retry with
            // the exact hash / network approval.
            throw PackException(diagnostic)
        }

        var current: PackRecord? = null
        synchronized(stateLock) {
            current = records[id]
            if (prepared.baseRevision != current?.stored?.revision ||
                prepared.baseEpoch != current?.stored?.epoch
            ) {
                throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.INVALID_REQUEST,
                        message = "pack changed since preview; prepare the import again",
                        path = "import",
                    ),
                )
            }
            if (current?.runtimeNeedsRestart == true) {
                throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.NEEDS_RESTART,
                        message = "pack has resident code; restart before upgrading it",
                    ),
                )
            }
            if (current?.transition == true) {
                throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.INVALID_REQUEST,
                        message = "pack is already being updated",
                    ),
                )
            }
            current?.transition = true
        }

        val oldStored = current?.stored
        val oldRevision = oldStored?.revision
        val oldScope = current?.scope
        val worker = current?.worker
        var published = false
        try {
            store.ensurePackDirectories(id)
            // Reserve the admission epoch before any content is moved. The
            // ledger's per-pack high-water mark lives outside the pack
            // directory, so an uninstall followed by a reinstall of identical
            // content cannot fall back to a previously used epoch and make
            // host-side grant bookkeeping match a revoked entry again.
            val nextEpoch = maxOf(
                oldStored?.epoch ?: 0L,
                installLedger.highestEpoch(id),
            ) + 1L
            installLedger.reserve(id, nextEpoch)
            if (current?.stored?.revision == revision && store.revisionExists(id, revision)) {
                val installedDigest = ContentHasher.digestDirectory(store.revisionDir(id, revision))
                if (installedDigest != revision) {
                    throw PackException(
                        PackDiagnostic(
                            code = PackErrorCode.IO_FAILED,
                            message = "the installed revision is corrupted; uninstall before reinstalling",
                            path = "code/${revision.value}",
                        ),
                    )
                }
            }
            store.installRevision(id, revision, prepared.stagingDir)
            val now = System.currentTimeMillis()
            val stored = StoredPack(
                schemaVersion = 1,
                id = id,
                manifest = manifest,
                manifestJson = prepared.manifestJson,
                revision = revision,
                contentSha256 = revision,
                epoch = nextEpoch,
                enabled = oldStored?.enabled ?: true,
                installedAtEpochMs = oldStored?.installedAtEpochMs ?: now,
                needsRestart = false,
                broken = null,
                grant = grant,
                lastSelfTestRunId = oldStored?.lastSelfTestRunId,
                format = prepared.format,
            )
            if (oldStored != null && oldStored.grant.permissionHash != manifest.permissions.digest()) {
                diagnosticsStore.record(
                    packRef = stored.ref,
                    requestId = null,
                    code = PackErrorCode.INVALID_REQUEST,
                    message = "pack permissions changed and were re-approved by a new grant",
                )
            }
            synchronized(persistLock) { store.writeMetadata(stored) }
            val registration = replaceRegistrations(
                currentRegistrations(extra = stored, excludeId = id),
            )
            if (registration is RegistrationResult.Rejected) {
                throw PackException(registration.diagnostics.first())
            }
            recordSinkFailures(registration as RegistrationResult.Applied)
            published = true
            synchronized(stateLock) {
                if (current == null) {
                    records[id] = PackRecord(
                        stored = stored,
                        generation = recordGenerationCounter.incrementAndGet(),
                    )
                } else {
                    current!!.stored = stored
                    // The new epoch was already written to current.json above;
                    // bump the snapshot generation so a markBroken/markHealthy
                    // snapshot taken before this replacement is recognized as
                    // stale even though it may carry the same epoch.
                    current!!.persistSeq += 1L
                    current!!.runtimeBroken = null
                    current!!.runtimeNeedsRestart = false
                    current!!.scope = null
                    current!!.metrics = PackMetricsTracker()
                    // Reimport/epoch replacement starts a new counter lifetime.
                    current!!.generation = recordGenerationCounter.incrementAndGet()
                }
            }
            // Revision/epoch replacement is an identity change: the previous
            // identity must disappear from the active witness (C1).
            supportActivity.onRemoved(id)
            synchronized(stateLock) { previews.remove(previewToken) }

            var drainFailed = false
            if (current != null) {
                cancelActiveCalls(id, oldStored?.ref)
                val drainWorker = worker
                if (drainWorker != null && !drainWorker.awaitIdle(executionPolicy.closeTimeoutMs)) {
                    drainFailed = true
                }
                if (!drainFailed) {
                    val closeOutcome = closeRuntimeScope(id, oldScope, drainWorker)
                    if (!closeOutcome.released) {
                        val diagnostic = closeOutcome.failure ?: PackDiagnostic(
                            code = PackErrorCode.NEEDS_RESTART,
                            message = "previous revision code did not close; restart required",
                        )
                        markNeedsRestart(id, stored.ref, diagnostic)
                    } else if (oldRevision != null && oldRevision != revision) {
                        runCatching { store.deleteRevision(id, oldRevision) }
                            .onFailure { error ->
                                diagnosticsStore.record(
                                    stored.ref,
                                    null,
                                    PackErrorCode.RESIDUAL_FILES,
                                    "cannot delete previous revision: ${error.message}",
                                    path = "code/${oldRevision.value}",
                                )
                            }
                    }
                } else {
                    markNeedsRestart(
                        id,
                        stored.ref,
                        PackDiagnostic(
                            code = PackErrorCode.NEEDS_RESTART,
                            message = "previous pack calls did not stop within ${executionPolicy.closeTimeoutMs} ms",
                        ),
                    )
                }
                synchronized(stateLock) { current!!.transition = false }
                // Persist outside stateLock: persistMetadata re-validates the
                // epoch under persistLock and must never be nested inside
                // stateLock (which would invert the lock order).
                synchronized(stateLock) { records[id] }?.let { persistRecord(it) }
            }
            return synchronized(stateLock) { records[id]!!.toInfo() }
        } catch (e: Exception) {
            if (!published) {
                rollbackFailedCommit(id, current, oldStored, revision, prepared)
                synchronized(stateLock) { previews.remove(previewToken) }
            }
            throw e
        }
    }

    private fun rollbackFailedCommit(
        id: PackId,
        current: PackRecord?,
        oldStored: StoredPack?,
        newRevision: RevisionId,
        prepared: PreparedPack,
    ) {
        runCatching {
            if (oldStored != null) {
                synchronized(persistLock) { store.writeMetadata(oldStored) }
                if (oldStored.revision != newRevision) {
                    store.deleteRevision(id, newRevision)
                }
            } else {
                store.deleteMetadata(id)
                store.deletePack(id)
            }
        }.onFailure { error ->
            diagnosticsStore.record(
                oldStored?.ref,
                null,
                PackErrorCode.IO_FAILED,
                "rollback after failed import could not complete: ${error.message}",
                path = id.value,
            )
        }
        synchronized(stateLock) { current?.transition = false }
        // The rollback's own IO failure must not mask the original commit
        // error: a failed staging discard is reported as its own red card.
        discardPreparedStaging(prepared)
    }

    /**
     * Discards a preview's staging with a typed failure contract: residue
     * left behind by a failed delete is reported as an IO red card diagnostic
     * instead of being swallowed (AtomicFiles.deleteRecursively reports
     * residue through its Boolean, not through an exception).
     */
    private fun discardPreparedStaging(prepared: PreparedPack) {
        runCatching { importer.discard(prepared) }.onFailure { error ->
            diagnosticsStore.record(
                null,
                null,
                PackErrorCode.IO_FAILED,
                "cannot discard import staging: ${error.message}",
                path = "staging/${prepared.preview.token}",
            )
        }
    }

    // ------------------------------------------------------------------
    // PackManager: lifecycle
    // ------------------------------------------------------------------

    override suspend fun setEnabled(id: PackId, enabled: Boolean): PackResult =
        withContext(Dispatchers.IO) {
            mutationLock.withLock {
                val start = System.nanoTime()
                val requestId = newRequestId()
                if (enabled) enablePack(id, requestId, start) else disablePack(id, requestId, start)
            }
        }

    private fun enablePack(id: PackId, requestId: String, startNanos: Long): PackResult {
        ensureOpen()
        val record = synchronized(stateLock) { records[id] }
            ?: return failure(requestId, PACK_NOT_FOUND, "pack is not installed", startNanos)
        val oldStored = synchronized(stateLock) { record.stored }
        synchronized(stateLock) {
            if (record.runtimeNeedsRestart) {
                return failure(requestId, NEEDS_RESTART, "pack requires a process restart", startNanos)
            }
        }
        if (oldStored.enabled) return PackResult.ok(requestId, null, elapsed(startNanos))
        synchronized(stateLock) {
            if (record.transition) return failure(requestId, INVALID_REQUEST, "pack is being updated", startNanos)
        }
        if (!store.revisionExists(id, oldStored.revision)) {
            markBroken(
                id,
                oldStored.ref,
                PackDiagnostic(
                    code = PackErrorCode.COMPONENT_MISSING,
                    message = "installed revision is missing",
                    path = "code/${oldStored.revision.value}",
                ),
            )
            return failure(requestId, COMPONENT_MISSING, "installed revision is missing", startNanos)
        }
        if (!oldStored.grantMatchesPermissions || !oldStored.grant.approves(oldStored.manifest.permissions)) {
            val code = if (oldStored.manifest.permissions.requiresOpenNetworkApproval &&
                !oldStored.grant.networkOpenApproved
            ) {
                NETWORK_OPEN_REQUIRES_CONSENT
            } else {
                PERMISSION_DENIED
            }
            return failure(requestId, code, "stored grant no longer matches the manifest", startNanos)
        }
        val newStored = oldStored.copy(enabled = true, epoch = oldStored.epoch + 1L)
        // The new epoch is the identity host-side grants bind to, so it must
        // reach the durable ledger before it becomes visible: a reinstall
        // after an uninstall must never land on an epoch a previous enable
        // already used for authorization.
        try {
            installLedger.reserve(id, newStored.epoch)
        } catch (e: PackException) {
            return failure(requestId, IO_FAILED, "cannot persist the admission epoch: ${e.diagnostic.message}", startNanos)
        }
        synchronized(stateLock) {
            record.stored = newStored
            record.transition = true
            record.runtimeNeedsRestart = false
        }
        // Enabling advances the admission epoch: an old identity must never be
        // reported as the active one (C1). The drop runs after the durable
        // write so a failed enable keeps the previous state's witness.
        if (!persistRecord(record)) {
            synchronized(stateLock) {
                record.stored = oldStored
                record.transition = false
            }
            return failure(requestId, IO_FAILED, "cannot persist enabled state", startNanos)
        }
        supportActivity.onRemoved(id)
        val registration = replaceRegistrations(currentRegistrations())
        if (registration is RegistrationResult.Rejected) {
            synchronized(stateLock) {
                record.stored = oldStored
                record.transition = false
            }
            persistRecord(record)
            val diagnostic = registration.diagnostics.first()
            return PackResult.failure(requestId, diagnostic, elapsed(startNanos))
        }
        recordSinkFailures(registration as RegistrationResult.Applied)
        synchronized(stateLock) { record.transition = false }
        return PackResult.ok(requestId, null, elapsed(startNanos))
    }

    private fun disablePack(id: PackId, requestId: String, startNanos: Long): PackResult {
        ensureOpen()
        val record = synchronized(stateLock) { records[id] }
            ?: return failure(requestId, PACK_NOT_FOUND, "pack is not installed", startNanos)
        val oldStored = synchronized(stateLock) { record.stored }
        if (!oldStored.enabled) {
            return if (record.runtimeNeedsRestart) {
                failure(requestId, NEEDS_RESTART, "pack requires a process restart", startNanos)
            } else {
                PackResult.ok(requestId, null, elapsed(startNanos))
            }
        }
        synchronized(stateLock) {
            if (record.transition) return failure(requestId, INVALID_REQUEST, "pack is being updated", startNanos)
        }
        val newStored = oldStored.copy(enabled = false, epoch = oldStored.epoch + 1L)
        // Same contract as enable: the disable epoch must be durable before it
        // is used, otherwise a reinstall could reuse it after an uninstall.
        try {
            installLedger.reserve(id, newStored.epoch)
        } catch (e: PackException) {
            return failure(requestId, IO_FAILED, "cannot persist the admission epoch: ${e.diagnostic.message}", startNanos)
        }
        synchronized(stateLock) {
            record.stored = newStored
            record.transition = true
        }
        // A disabled pack is no longer active; in-flight completions are
        // ignored by the tracker because the entry is gone (C1). The drop runs
        // after the durable write so a failed disable keeps the entry.
        if (!persistRecord(record)) {
            synchronized(stateLock) {
                record.stored = oldStored
                record.transition = false
            }
            return failure(requestId, IO_FAILED, "cannot persist disabled state", startNanos)
        }
        supportActivity.onRemoved(id)
        cancelActiveCalls(id, null)
        val registration = replaceRegistrations(currentRegistrations())
        var registrationFailure: PackDiagnostic? = null
        if (registration is RegistrationResult.Rejected) {
            registrationFailure = registration.diagnostics.first()
            diagnosticsStore.recordDiagnostic(newStored.ref, requestId, registrationFailure)
        } else {
            recordSinkFailures(registration as RegistrationResult.Applied)
        }
        val worker = synchronized(stateLock) { record.worker }
        val scope = synchronized(stateLock) { record.scope }
        // A load that failed after mapping trusted code set this mark; no
        // instance exists to close, so the close outcome alone would claim a
        // clean release while the code is still resident.
        val residentLoadMarked = synchronized(stateLock) { record.runtimeNeedsRestart }
        val drained = worker?.awaitIdle(executionPolicy.closeTimeoutMs) ?: true
        val closeOutcome = if (drained) {
            closeRuntimeScope(id, scope, worker)
        } else {
            CloseSummary.resident("pack calls did not stop within ${executionPolicy.closeTimeoutMs} ms")
        }
        // A load that failed while this disable was in flight could not write
        // the record mark (the admission epoch already advanced above); read
        // the manager-scoped witness only now that the worker drained and
        // every in-flight failure has landed.
        val residentFailure = peekResidentLoadFailure(id)
        var needsRestart = !drained || !closeOutcome.released || closeOutcome.needsRestart ||
            residentLoadMarked || residentFailure != null
        if (closeOutcome.released) {
            synchronized(stateLock) { record.scope = null }
        }
        if (needsRestart) {
            markNeedsRestart(
                id,
                newStored.ref,
                residentFailure ?: closeOutcome.failure ?: PackDiagnostic(
                    code = PackErrorCode.NEEDS_RESTART,
                    message = "pack code could not be released; restart required",
                ),
            )
        } else if (worker != null) {
            val stopped = worker.shutdownBounded(executionPolicy.closeTimeoutMs)
            if (stopped) {
                synchronized(stateLock) {
                    if (record.worker === worker) record.worker = null
                }
            } else {
                needsRestart = true
                markNeedsRestart(
                    id,
                    newStored.ref,
                    PackDiagnostic(
                        code = PackErrorCode.NEEDS_RESTART,
                        message = "pack worker did not stop within ${executionPolicy.closeTimeoutMs} ms",
                    ),
                )
            }
        }
        synchronized(stateLock) { record.transition = false }
        persistRecord(record)
        val failure = when {
            needsRestart -> residentFailure ?: closeOutcome.failure ?: PackDiagnostic(
                code = PackErrorCode.NEEDS_RESTART,
                message = "pack disabled but code is still resident; restart required",
            )

            closeOutcome.failure != null -> closeOutcome.failure!!
            registrationFailure != null -> registrationFailure
            else -> null
        }
        return if (failure != null) {
            PackResult.failure(requestId, failure, elapsed(startNanos))
        } else {
            PackResult.ok(requestId, null, elapsed(startNanos))
        }
    }

    override suspend fun uninstall(id: PackId): UninstallReport = withContext(Dispatchers.IO) {
        mutationLock.withLock { uninstallLocked(id) }
    }

    private fun uninstallLocked(id: PackId): UninstallReport {
        ensureOpen()
        val record = synchronized(stateLock) { records[id] }
        if (record == null) {
            val packDir = store.packDir(id)
            if (!packDir.exists()) {
                return UninstallReport(
                    packId = id,
                    registrationRevoked = false,
                    residualPaths = emptyList(),
                    loadedCodeStillResident = false,
                    needsRestart = false,
                    failure = PackDiagnostic(
                        code = PackErrorCode.PACK_NOT_FOUND,
                        message = "pack is not installed",
                    ),
                )
            }
            val registration = replaceRegistrations(currentRegistrations())
            var registrationFailure: PackDiagnostic? = null
            var sinkFailure: PackDiagnostic? = null
            if (registration is RegistrationResult.Rejected) {
                registrationFailure = registration.diagnostics.first()
                diagnosticsStore.recordDiagnostic(null, null, registrationFailure)
            } else {
                val applied = registration as RegistrationResult.Applied
                recordSinkFailures(applied)
                // Same contract as the installed-pack branch: a sink failure
                // means a live projector may still show this pack's tools.
                sinkFailure = applied.sinkFailures.firstOrNull()
            }
            val residual = store.deletePack(id)
            // Decrement the log budget only after the pack's files are really
            // gone; PackLogStore.onPackRemoved subtracts unconditionally and
            // would under-report while residual files keep the log on disk.
            if (residual.isEmpty()) {
                logStore.onPackRemoved(id)
            }
            diagnosticsStore.onPackRemoved(id)
            supportActivity.onRemoved(id)
            return UninstallReport(
                packId = id,
                registrationRevoked = registration is RegistrationResult.Applied,
                residualPaths = residual,
                loadedCodeStillResident = false,
                needsRestart = false,
                failure = when {
                    residual.isNotEmpty() -> PackDiagnostic(
                        code = PackErrorCode.RESIDUAL_FILES,
                        message = "pack files remain after uninstall",
                        path = id.value,
                    )
                    registrationFailure != null -> registrationFailure
                    sinkFailure != null -> sinkFailure
                    else -> null
                },
            )
        }
        synchronized(stateLock) {
            if (record.transition) {
                return UninstallReport(
                    packId = id,
                    registrationRevoked = false,
                    residualPaths = emptyList(),
                    loadedCodeStillResident = false,
                    needsRestart = false,
                    failure = PackDiagnostic(
                        code = PackErrorCode.INVALID_REQUEST,
                        message = "pack is being updated",
                    ),
                )
            }
        }
        val oldStored = synchronized(stateLock) { record.stored }
        val disabled = oldStored.copy(enabled = false, epoch = oldStored.epoch + 1L)
        // The final epoch increment must be durable BEFORE the pack content is
        // deleted: an uninstall whose ledger write fails aborts with the pack
        // intact instead of allowing a later reinstall to reuse an epoch that
        // already authorized host-side grants.
        try {
            installLedger.reserve(id, disabled.epoch)
        } catch (e: PackException) {
            return UninstallReport(
                packId = id,
                registrationRevoked = false,
                residualPaths = emptyList(),
                loadedCodeStillResident = false,
                needsRestart = false,
                failure = PackDiagnostic(
                    code = PackErrorCode.IO_FAILED,
                    message = "cannot persist the admission epoch: ${e.diagnostic.message}",
                ),
            )
        }
        synchronized(stateLock) {
            record.stored = disabled
            record.transition = true
        }
        if (!persistRecord(record)) {
            synchronized(stateLock) {
                record.stored = oldStored
                record.transition = false
            }
            return UninstallReport(
                packId = id,
                registrationRevoked = false,
                residualPaths = emptyList(),
                loadedCodeStillResident = false,
                needsRestart = false,
                failure = PackDiagnostic(
                    code = PackErrorCode.IO_FAILED,
                    message = "cannot persist uninstall state",
                ),
            )
        }
        synchronized(stateLock) { records.remove(id) }
        cancelActiveCalls(id, null)
        // Uninstalled packs leave the active witness immediately; late worker
        // completions carry the old ref and are ignored by the tracker (C1).
        supportActivity.onRemoved(id)
        val registration = replaceRegistrations(currentRegistrations())
        var registrationFailure: PackDiagnostic? = null
        var sinkFailure: PackDiagnostic? = null
        if (registration is RegistrationResult.Rejected) {
            registrationFailure = registration.diagnostics.first()
            diagnosticsStore.recordDiagnostic(disabled.ref, null, registrationFailure)
        } else {
            val applied = registration as RegistrationResult.Applied
            recordSinkFailures(applied)
            // A sink failure means a live projector (e.g. the MCP bridge) may
            // still show this pack's tools; the uninstall report must say so.
            sinkFailure = applied.sinkFailures.firstOrNull()
        }
        val worker = synchronized(stateLock) { record.worker }
        val scope = synchronized(stateLock) { record.scope }
        // A load that failed after mapping trusted code (e.g. native dlopen
        // succeeded and a later step failed) set this mark: no instance was
        // registered, so closeRuntimeScope cannot see the residency and would
        // report a clean release. The mark only covers failures that landed
        // while the record still matched the failing ref.
        val residentLoadMarked = synchronized(stateLock) { record.runtimeNeedsRestart }
        val drained = worker?.awaitIdle(executionPolicy.closeTimeoutMs) ?: true
        val closeOutcome = if (drained) {
            closeRuntimeScope(id, scope, worker)
        } else {
            CloseSummary.resident("pack calls did not stop within ${executionPolicy.closeTimeoutMs} ms")
        }
        // The record was removed above, so a load that failed while this
        // uninstall was draining could only record the residency in the
        // manager-scoped witness. Consume it now that the worker drained: the
        // mapping it describes is pinned until a process restart, and a
        // reinstall of the same id must not inherit this installation's
        // failure report.
        val residentFailure = takeResidentLoadFailure(id)
        // Aligned with disablePack: a worker that did not stop within the
        // budget keeps the process marked for restart instead of letting the
        // uninstall report claim a clean state.
        val workerStopped = worker?.shutdownBounded(executionPolicy.closeTimeoutMs) ?: true
        val residual = store.deletePack(id)
        if (residual.isEmpty()) {
            logStore.onPackRemoved(id)
        }
        diagnosticsStore.onPackRemoved(id)
        val loadedResident = !drained || !closeOutcome.released || residentLoadMarked || residentFailure != null
        val needsRestart = loadedResident || closeOutcome.needsRestart || !workerStopped
        val failure = when {
            residual.isNotEmpty() -> PackDiagnostic(
                code = PackErrorCode.RESIDUAL_FILES,
                message = "pack files remain after uninstall",
                path = id.value,
            )

            closeOutcome.failure != null -> closeOutcome.failure!!
            residentLoadMarked || residentFailure != null -> residentFailure ?: PackDiagnostic(
                code = PackErrorCode.NEEDS_RESTART,
                message = "pack code from a failed load remains mapped in this process; restart required",
                path = id.value,
            )

            registrationFailure != null -> registrationFailure
            sinkFailure != null -> sinkFailure
            else -> null
        }
        if (residual.isNotEmpty()) {
            // Keep a disabled record so `info` reflects the files that remain
            // and a later uninstall/restart can finish the job.
            val retained = PackRecord(
                stored = disabled,
                runtimeNeedsRestart = needsRestart,
                runtimeBroken = record.runtimeBroken,
                generation = recordGenerationCounter.incrementAndGet(),
            )
            synchronized(stateLock) { records[id] = retained }
            persistRecord(retained)
        }
        return UninstallReport(
            packId = id,
            registrationRevoked = registration is RegistrationResult.Applied,
            residualPaths = residual,
            loadedCodeStillResident = loadedResident,
            needsRestart = needsRestart,
            failure = failure,
        )
    }

    // ------------------------------------------------------------------
    // PackManager: invocation
    // ------------------------------------------------------------------

    override suspend fun invoke(
        id: PackId,
        command: String,
        argJson: String,
        caller: PackCaller,
        timeoutMs: Long?,
        cancellation: CancellationSignal,
    ): PackResult {
        // The worker-thread guard must run before the dispatch hop: inside
        // withContext(Dispatchers.IO) the thread belongs to the IO pool, so
        // invokeDirect's name-based check is vacuously false there.
        if (isOnOwnWorker(id)) {
            return PackResult.failure(
                newRequestId(),
                PackDiagnostic(
                    code = PackErrorCode.INTERNAL,
                    message = "blocking pack invocation cannot run on its own pack worker",
                ),
                0L,
            )
        }
        return withContext(Dispatchers.IO) {
            invokeDirect(id, command, argJson, caller, timeoutMs, cancellation)
        }
    }

    override fun invokeBlocking(
        id: PackId,
        command: String,
        argJson: String,
        caller: PackCaller,
        timeoutMs: Long?,
        cancellation: CancellationSignal,
    ): PackResult = invokeDirect(id, command, argJson, caller, timeoutMs, cancellation)

    private fun invokeDirect(
        id: PackId,
        command: String,
        argJson: String,
        caller: PackCaller,
        timeoutMs: Long?,
        cancellation: CancellationSignal,
    ): PackResult {
        if (caller !is PackCaller.Source && caller !is PackCaller.Host) {
            return PackResult.failure(
                newRequestId(),
                PackDiagnostic(
                    code = PackErrorCode.PERMISSION_DENIED,
                    message = "this overload only accepts Source or Host callers; " +
                        "registered MCP/Web callbacks must use PackInvocation",
                ),
                0L,
            )
        }
        if (isOnOwnWorker(id)) {
            return PackResult.failure(
                newRequestId(),
                PackDiagnostic(
                    code = PackErrorCode.INTERNAL,
                    message = "blocking pack invocation cannot run on its own pack worker",
                ),
                0L,
            )
        }
        return when (val admission = admit(
            id = id,
            expectedRef = null,
            entry = null,
            directCommand = command,
            argJson = argJson,
            caller = caller,
            timeoutMs = timeoutMs,
            cancellation = cancellation,
            allowSelfTestDirect = false,
            network = PackRuntimeNetwork.Direct,
        )) {
            is Admission.Rejected -> PackResult.failure(admission.requestId, admission.diagnostic, 0L)
            is Admission.Ready -> executePlanBlocking(admission.plan)
        }
    }

    override suspend fun invoke(invocation: PackInvocation): PackResult {
        // Same guard as the other entry points, again before the dispatch hop:
        // a pack worker must not block waiting for its own queue.
        if (isOnOwnWorker(invocation.expectedRef.id)) {
            return PackResult.failure(
                newRequestId(),
                PackDiagnostic(
                    code = PackErrorCode.INTERNAL,
                    message = "blocking pack invocation cannot run on its own pack worker",
                ),
                0L,
            )
        }
        return withContext(Dispatchers.IO) {
            val admission = admit(
                id = invocation.expectedRef.id,
                expectedRef = invocation.expectedRef,
                entry = invocation.entry,
                directCommand = null,
                argJson = invocation.argJson,
                caller = invocation.caller,
                timeoutMs = invocation.timeoutMs,
                cancellation = invocation.cancellation,
                allowSelfTestDirect = false,
                network = PackRuntimeNetwork.Direct,
            )
            when (admission) {
                is Admission.Rejected ->
                    PackResult.failure(admission.requestId, admission.diagnostic, 0L)

                is Admission.Ready -> executePlanBlocking(admission.plan)
            }
        }
    }

    override fun invokeBlocking(invocation: PackInvocation): PackResult {
        if (isOnOwnWorker(invocation.expectedRef.id)) {
            return PackResult.failure(
                newRequestId(),
                PackDiagnostic(
                    code = PackErrorCode.INTERNAL,
                    message = "blocking pack invocation cannot run on its own pack worker",
                ),
                0L,
            )
        }
        val admission = admit(
            id = invocation.expectedRef.id,
            expectedRef = invocation.expectedRef,
            entry = invocation.entry,
            directCommand = null,
            argJson = invocation.argJson,
            caller = invocation.caller,
            timeoutMs = invocation.timeoutMs,
            cancellation = invocation.cancellation,
            allowSelfTestDirect = false,
            network = PackRuntimeNetwork.Direct,
        )
        return when (admission) {
            is Admission.Rejected -> PackResult.failure(admission.requestId, admission.diagnostic, 0L)
            is Admission.Ready -> executePlanBlocking(admission.plan)
        }
    }

    // ------------------------------------------------------------------
    // PackRuntimeInvoker: call-level network side-load
    // ------------------------------------------------------------------

    /**
     * 宿主旁载入口。准入与旧 [invoke] 完全共用 [admit]；network 只作为调用
     * 值在 admit 临界区内冻结进 InvocationPlan，不进入 scope／components，
     * 也不作为 manager 状态保存。
     */
    override suspend fun invokeRuntime(call: PackRuntimeInvocation): PackResult {
        val invocation = call.invocation
        if (isOnOwnWorker(invocation.expectedRef.id)) {
            return PackResult.failure(
                newRequestId(),
                PackDiagnostic(
                    code = PackErrorCode.INTERNAL,
                    message = "blocking pack invocation cannot run on its own pack worker",
                ),
                0L,
            )
        }
        return withContext(Dispatchers.IO) {
            val admission = admit(
                id = invocation.expectedRef.id,
                expectedRef = invocation.expectedRef,
                entry = invocation.entry,
                directCommand = null,
                argJson = invocation.argJson,
                caller = invocation.caller,
                timeoutMs = invocation.timeoutMs,
                cancellation = invocation.cancellation,
                allowSelfTestDirect = false,
                network = call.network,
            )
            when (admission) {
                is Admission.Rejected ->
                    PackResult.failure(admission.requestId, admission.diagnostic, 0L)

                is Admission.Ready -> executePlanBlocking(admission.plan)
            }
        }
    }

    override fun invokeRuntimeBlocking(call: PackRuntimeInvocation): PackResult {
        val invocation = call.invocation
        if (isOnOwnWorker(invocation.expectedRef.id)) {
            return PackResult.failure(
                newRequestId(),
                PackDiagnostic(
                    code = PackErrorCode.INTERNAL,
                    message = "blocking pack invocation cannot run on its own pack worker",
                ),
                0L,
            )
        }
        val admission = admit(
            id = invocation.expectedRef.id,
            expectedRef = invocation.expectedRef,
            entry = invocation.entry,
            directCommand = null,
            argJson = invocation.argJson,
            caller = invocation.caller,
            timeoutMs = invocation.timeoutMs,
            cancellation = invocation.cancellation,
            allowSelfTestDirect = false,
            network = call.network,
        )
        return when (admission) {
            is Admission.Rejected -> PackResult.failure(admission.requestId, admission.diagnostic, 0L)
            is Admission.Ready -> executePlanBlocking(admission.plan)
        }
    }

    private fun admit(
        id: PackId,
        expectedRef: PackRef?,
        entry: PackEntryPoint?,
        directCommand: String?,
        argJson: String,
        caller: PackCaller,
        timeoutMs: Long?,
        cancellation: CancellationSignal,
        allowSelfTestDirect: Boolean,
        network: PackRuntimeNetwork,
    ): Admission {
        val requestId = newRequestId()
        if (argJson.length > PackJsProtocol.MAX_JSON_CHARS) {
            return Admission.Rejected(
                requestId,
                PackDiagnostic(
                    code = PackErrorCode.IMPORT_LIMIT_EXCEEDED,
                    message = "pack argument exceeds ${PackJsProtocol.MAX_JSON_CHARS} characters",
                    path = "arg",
                ),
            )
        }
        val effectiveTimeout = try {
            executionPolicy.timeoutFor(timeoutMs)
        } catch (e: IllegalArgumentException) {
            return Admission.Rejected(
                requestId,
                PackDiagnostic(
                    code = PackErrorCode.INVALID_REQUEST,
                    message = e.message ?: "invalid timeout",
                    path = "timeoutMs",
                ),
            )
        }
        if (cancellation.isCancelled) {
            return Admission.Rejected(
                requestId,
                PackDiagnostic(
                    code = PackErrorCode.CANCELLED,
                    message = "pack call was cancelled before it started",
                ),
            )
        }
        synchronized(stateLock) {
            if (closed) {
                return Admission.Rejected(
                    requestId,
                    PackDiagnostic(PackErrorCode.INTERNAL, "pack manager is closed"),
                )
            }
            val record = records[id] ?: return Admission.Rejected(
                requestId,
                PackDiagnostic(PackErrorCode.PACK_NOT_FOUND, "pack '${id.value}' is not installed"),
            )
            val currentRef = record.ref
            if (expectedRef != null && expectedRef != currentRef) {
                return Admission.Rejected(
                    requestId,
                    PackDiagnostic(
                        code = PackErrorCode.INVALID_REQUEST,
                        message = "stale pack reference; entry belongs to another revision or epoch",
                        details = mapOf(
                            "expectedRevision" to expectedRef.revision.value,
                            "expectedEpoch" to expectedRef.epoch.toString(),
                            "currentRevision" to currentRef.revision.value,
                            "currentEpoch" to currentRef.epoch.toString(),
                        ),
                    ),
                )
            }
            if (!record.stored.enabled) {
                return Admission.Rejected(
                    requestId,
                    PackDiagnostic(PackErrorCode.PACK_DISABLED, "pack '${id.value}' is disabled"),
                )
            }
            if (record.runtimeNeedsRestart) {
                return Admission.Rejected(
                    requestId,
                    PackDiagnostic(
                        code = PackErrorCode.NEEDS_RESTART,
                        message = "pack requires a process restart after a call could not be stopped",
                    ),
                )
            }
            if (record.transition) {
                return Admission.Rejected(
                    requestId,
                    PackDiagnostic(
                        code = PackErrorCode.INVALID_REQUEST,
                        message = "pack is being enabled, disabled or upgraded",
                    ),
                )
            }
            val manifest = record.manifest
            val resolution = resolveEntry(
                ref = currentRef,
                manifest = manifest,
                grant = record.stored.grant,
                entry = entry,
                directCommand = directCommand,
                caller = caller,
                allowSelfTestDirect = allowSelfTestDirect,
            )
            val commandSpec = when (resolution) {
                null -> return Admission.Rejected(
                    requestId,
                    commandNotFound(directCommand ?: entry?.name ?: "unknown"),
                )

                is EntryResolution.Failure -> return Admission.Rejected(requestId, resolution.diagnostic)
                is EntryResolution.Success -> resolution.command
            }
            val component = manifest.componentById(commandSpec.componentId)
                ?: return Admission.Rejected(
                    requestId,
                    PackDiagnostic(
                        code = PackErrorCode.COMPONENT_MISSING,
                        message = "command '${commandSpec.name}' references missing component '${commandSpec.componentId}'",
                        path = "commands.${commandSpec.name}",
                    ),
                )
            val worker = record.worker ?: PackWorker(id, executionPolicy).also { record.worker = it }
            val start = System.nanoTime()
            activeCalls[requestId] = ActiveCall(
                packId = id,
                ref = currentRef,
                cancellation = cancellation,
                command = commandSpec.name,
                mcpCommandEntry = entry is PackEntryPoint.McpCommand,
            )
            // Publish the C1 active witness only after every admission gate
            // passed: this is the point where package code is really going to
            // execute. Import/enable/disable/uninstall never reach here.
            supportActivity.onAdmission(id, currentRef, eventTypeFor(caller))
            return Admission.Ready(
                InvocationPlan(
                    packId = id,
                    ref = currentRef,
                    manifest = manifest,
                    command = commandSpec.name,
                    componentId = component.id,
                    argJson = argJson,
                    caller = caller,
                    requestId = requestId,
                    timeoutMs = effectiveTimeout,
                    deadlineNanos = start + effectiveTimeout * 1_000_000L,
                    cancellation = cancellation,
                    network = network,
                    worker = worker,
                    startNanos = start,
                    entry = entry,
                ),
            )
        }
    }

    private sealed interface EntryResolution {
        data class Success(val command: CommandSpec) : EntryResolution
        data class Failure(val diagnostic: PackDiagnostic) : EntryResolution
    }

    private fun eventTypeFor(caller: PackCaller): PackSupportEventType = when {
        caller is PackCaller.SelfTest -> PackSupportEventType.SELF_TEST
        PackScheduledTaskContext.isScheduledTask() -> PackSupportEventType.TASK
        else -> PackSupportEventType.CALL
    }

    private fun resolveEntry(
        ref: PackRef,
        manifest: PackManifest,
        grant: PackGrant,
        entry: PackEntryPoint?,
        directCommand: String?,
        caller: PackCaller,
        allowSelfTestDirect: Boolean,
    ): EntryResolution? {
        return when (entry) {
            is PackEntryPoint.SourceCommand -> {
                if (caller !is PackCaller.Source) {
                    EntryResolution.Failure(permissionDenied("source command requires a Source caller"))
                } else {
                    val command = manifest.commandByName(entry.name)
                        ?: return EntryResolution.Failure(commandNotFound(entry.name))
                    if (!command.sourceExported) {
                        EntryResolution.Failure(
                            permissionDenied("command '${entry.name}' is not exported to book sources"),
                        )
                    } else {
                        EntryResolution.Success(command)
                    }
                }
            }

            is PackEntryPoint.McpTool -> {
                if (caller !is PackCaller.Mcp) {
                    EntryResolution.Failure(permissionDenied("MCP tool requires an MCP caller"))
                } else {
                    val tool = manifest.mcpTools.firstOrNull { it.name == entry.name }
                        ?: return EntryResolution.Failure(commandNotFound("mcp tool '${entry.name}'"))
                    // Write tools follow the host's dynamic grant whenever one
                    // is installed: an explicit dynamic false rejects the call
                    // even when the static import grant contained the tool.
                    // This mirrors the first-layer check in PackMcpBridge, so
                    // manager admission and the host UI agree. Read tools and
                    // hosts without a dynamic authority keep using the static
                    // grant.
                    val dynamicGrant = dynamicWriteToolGrant
                    val granted = if (tool.isWrite && dynamicGrant != null) {
                        dynamicGrant.invoke(ref, manifest, tool.name)
                    } else {
                        grant.permitsTool(tool.name)
                    }
                    if (!granted) {
                        EntryResolution.Failure(
                            permissionDenied("MCP tool '${tool.name}' is not granted to this pack"),
                        )
                    } else {
                        val command = manifest.commandByName(tool.command)
                            ?: return EntryResolution.Failure(commandNotFound(tool.command))
                        EntryResolution.Success(command)
                    }
                }
            }

            is PackEntryPoint.WebRoute -> {
                if (caller !is PackCaller.Web) {
                    EntryResolution.Failure(permissionDenied("Web route requires a Web caller"))
                } else {
                    val route = manifest.apiRoutes.firstOrNull { it.name == entry.name }
                        ?: return EntryResolution.Failure(commandNotFound("route '${entry.name}'"))
                    if (!grant.permitsRoute(route.name)) {
                        EntryResolution.Failure(
                            permissionDenied("Web route '${route.name}' is not granted to this pack"),
                        )
                    } else {
                        val command = manifest.commandByName(route.command)
                            ?: return EntryResolution.Failure(commandNotFound(route.command))
                        EntryResolution.Success(command)
                    }
                }
            }

            is PackEntryPoint.DirectCommand -> {
                if (caller !is PackCaller.Host) {
                    EntryResolution.Failure(permissionDenied("direct command requires a Host caller"))
                } else {
                    val command = manifest.commandByName(entry.name)
                        ?: return EntryResolution.Failure(commandNotFound(entry.name))
                    EntryResolution.Success(command)
                }
            }

            is PackEntryPoint.McpCommand -> {
                if (caller !is PackCaller.Mcp) {
                    EntryResolution.Failure(permissionDenied("MCP command requires an MCP caller"))
                } else {
                    val command = manifest.commandByName(entry.name)
                        ?: return EntryResolution.Failure(commandNotFound(entry.name))
                    val denial = mcpCommandDenial(
                        ref = ref,
                        manifest = manifest,
                        grant = grant,
                        command = command,
                        clientId = caller.clientId,
                    )
                    if (denial != null) {
                        EntryResolution.Failure(denial)
                    } else {
                        EntryResolution.Success(command)
                    }
                }
            }

            null -> {
                val commandName = directCommand ?: return null
                val command = manifest.commandByName(commandName)
                    ?: return EntryResolution.Failure(commandNotFound(commandName))
                when (caller) {
                    is PackCaller.Source -> if (!command.sourceExported) {
                        EntryResolution.Failure(
                            permissionDenied("command '$commandName' is not exported to book sources"),
                        )
                    } else {
                        EntryResolution.Success(command)
                    }

                    is PackCaller.Host -> EntryResolution.Success(command)
                    is PackCaller.SelfTest -> if (allowSelfTestDirect) {
                        EntryResolution.Success(command)
                    } else {
                        EntryResolution.Failure(permissionDenied("self-test caller is not allowed here"))
                    }

                    else -> EntryResolution.Failure(
                        permissionDenied("this invocation path only accepts Source, Host or SelfTest callers"),
                    )
                }
            }
        }
    }

    /**
     * Host-side authorization for one MCP command entry, evaluated inside the
     * admission `stateLock` critical section and again by the worker right
     * before execution. It only reads host-published memory snapshots through
     * [PackMcpCommandAuthority] and the import-time [PackGrant]; it must never
     * take a permission IO lock, read disk or touch host configuration.
     *
     * The host authority owns the command-level grant and every write-tool
     * alias dynamic grant (PackToolPermissionStore snapshot); the manager
     * verifies every read-only alias against the import grant here so the
     * generic bridge cannot bypass an ungranted alias. A command with no
     * `mcpTools` mapping, or with only read aliases, still requires the
     * explicit command grant and is never implicitly treated as read-only.
     */
    private fun mcpCommandDenial(
        ref: PackRef,
        manifest: PackManifest,
        grant: PackGrant,
        command: CommandSpec,
        clientId: String?,
    ): PackDiagnostic? {
        val authority = environment as? PackMcpCommandAuthority
        val commandGranted = try {
            authority?.isCommandGranted(ref, manifest, command.name, clientId) == true
        } catch (_: Exception) {
            false
        }
        if (!commandGranted) {
            return permissionDenied("command '${command.name}' is not granted for MCP calls")
        }
        for (alias in manifest.mcpTools) {
            if (alias.command != command.name) continue
            if (!alias.isWrite) {
                val readGranted = try {
                    grant.permitsTool(alias.name)
                } catch (_: Exception) {
                    false
                }
                if (!readGranted) {
                    return permissionDenied(
                        "MCP tool '${alias.name}' mapped to command '${command.name}' is not granted to this pack",
                    )
                }
            }
            // Write aliases are verified by the host authority from the
            // published PackToolPermissionStore snapshot; calling the legacy
            // dynamicWriteToolGrant predicate here would acquire the host
            // permission IO lock inside stateLock (forbidden by the lock order).
        }
        return null
    }

    internal data class InvocationPlan(
        val packId: PackId,
        val ref: PackRef,
        val manifest: PackManifest,
        val command: String,
        val componentId: String,
        val argJson: String,
        val caller: PackCaller,
        val requestId: String,
        val timeoutMs: Long,
        val deadlineNanos: Long,
        val cancellation: CancellationSignal,
        val network: PackRuntimeNetwork,
        val worker: PackWorker,
        val startNanos: Long,
        /** Entry snapshot used by the worker-start authorization re-check; null for legacy plans. */
        val entry: PackEntryPoint? = null,
    ) {
        /** 每 requestId 恰一次的超时记账闩。 */
        val timeoutLatch = AtomicBoolean(false)

        /** CPU 计账闩（迟完成只给仍同 ref 的 record 计一次）。 */
        val workerCpuCredited = AtomicBoolean(false)

        /**
         * handleTimeout／handleCallerInterrupt 返回时线程未退出（不协作）→ CPU 观测未闭合。
         * 字段名沿用既有描述符；含义是"停机检查未闭合"，与超时或调用方中断两种来源无关。
         */
        @Volatile
        var cpuPendingFromTimeout: Boolean = false
    }

    private sealed interface Admission {
        data class Ready(val plan: InvocationPlan) : Admission
        data class Rejected(val requestId: String, val diagnostic: PackDiagnostic) : Admission
    }

    private class ActiveCall(
        val packId: PackId,
        val ref: PackRef,
        val cancellation: CancellationSignal,
        val command: String,
        val mcpCommandEntry: Boolean,
    )

    /**
     * Cooperatively cancels in-flight G2 MCP command calls for one declared
     * command after its host command grant was revoked. Only entries admitted
     * through [PackEntryPoint.McpCommand] are affected: legacy source/host
     * calls to the same command stay untouched. This is advisory cancellation
     * (the worker observes [CancellationSignal]); it never hard-kills trusted
     * DEX/native code and reuses the existing non-cooperative timeout
     * isolation. Callers must invoke this after releasing their own store
     * locks (lock order: permission IO first, manager stateLock second).
     */
    fun cancelActiveMcpCommand(id: PackId, command: String) {
        val calls = synchronized(stateLock) {
            activeCalls.values.filter { call ->
                call.mcpCommandEntry && call.packId == id && call.command == command
            }
        }
        calls.forEach { it.cancellation.cancel("command authorization revoked") }
    }

    private fun executePlanBlocking(plan: InvocationPlan): PackResult {
        val job: PackWorker.JobHandle<TaskOutcome> = try {
            plan.worker.submit { runPlan(plan) }
        } catch (e: PackWorkerRejectedException) {
            if (e.reason == PackWorkerRejectedException.Reason.QUEUE_FULL) {
                trackerAddQueueRejection(plan)
            }
            synchronized(stateLock) { activeCalls.remove(plan.requestId) }
            supportActivity.onCompletion(plan.packId, plan.ref, succeeded = false)
            return PackResult.failure(
                plan.requestId,
                PackDiagnostic(
                    code = PackErrorCode.INVALID_REQUEST,          // 原 wire 语义保持
                    message = "pack worker queue is full or closed",
                ),
                elapsed(plan.startNanos),
            )
        } catch (e: RejectedExecutionException) {
            synchronized(stateLock) { activeCalls.remove(plan.requestId) }
            supportActivity.onCompletion(plan.packId, plan.ref, succeeded = false)
            return PackResult.failure(
                plan.requestId,
                PackDiagnostic(
                    code = PackErrorCode.INVALID_REQUEST,
                    message = "pack worker queue is full or closed",
                ),
                elapsed(plan.startNanos),
            )
        }
        var succeeded = false
        try {
            val remaining = plan.deadlineNanos - System.nanoTime()
            val outcome = try {
                // T3: the remaining budget is handed over in nanoseconds; the worker
                // waits the whole nanosecond deadline instead of a truncated millisecond
                // value, so a sub-millisecond remainder is not turned into an early
                // timeout (which would wrongly mark the pack broken).
                job.get(remaining.coerceAtLeast(0L), TimeUnit.NANOSECONDS)
            } catch (_: TimeoutException) {
                return handleTimeout(plan, job)
            } catch (e: InterruptedException) {
                // T5: the caller thread was interrupted while waiting for this call.
                // The in-flight job is stopped through the same bounded mechanism a
                // timeout uses (the interrupt status was consumed by the exception, so
                // the bounded wait can really wait); the caller's interrupt status is
                // restored afterwards.
                return try {
                    handleCallerInterrupt(plan, job)
                } finally {
                    Thread.currentThread().interrupt()
                }
            } catch (e: CancellationException) {
                return PackResult.failure(
                    plan.requestId,
                    PackDiagnostic(
                        code = PackErrorCode.CANCELLED,
                        message = "pack call future was cancelled",
                    ),
                    elapsed(plan.startNanos),
                )
            } catch (e: ExecutionException) {
                val diagnostic = PackDiagnostic(
                    code = PackErrorCode.INTERNAL,
                    message = "pack worker failed: ${e.cause?.javaClass?.simpleName ?: "unknown"}",
                )
                recordExecutionDiagnostic(plan, diagnostic)
                return PackResult.failure(plan.requestId, diagnostic, elapsed(plan.startNanos))
            }
            val result = deliver(plan, outcome)
            succeeded = !result.isError
            return result
        } finally {
            synchronized(stateLock) { activeCalls.remove(plan.requestId) }
            supportActivity.onCompletion(plan.packId, plan.ref, succeeded)
        }
    }

    /** Result of the bounded stop sequence shared by timeouts and caller interrupts. */
    private enum class JobStop { REMOVED_FROM_QUEUE, STOPPED, NOT_STOPPED }

    /**
     * The single bounded stop mechanism of an in-flight job, reused by the timeout
     * quarantine ([handleTimeout]) and the caller-interrupt fallback
     * ([handleCallerInterrupt], T5). A job that is still queued is removed, so it
     * never executes. A running job has the worker thread bound to it interrupted
     * (T4) and is then given at most [PackExecutionPolicy.closeTimeoutMs] to really
     * finish; only what [PackWorker.JobHandle.awaitStopped] observes decides between
     * "stopped" and the NEEDS_RESTART isolation. No second wait, deadline, queue or
     * worker is introduced.
     */
    private fun stopJobBounded(job: PackWorker.JobHandle<TaskOutcome>): JobStop {
        if (job.cancelIfQueued()) return JobStop.REMOVED_FROM_QUEUE
        job.interruptWorker()
        val budgetNanos = TimeUnit.MILLISECONDS.toNanos(executionPolicy.closeTimeoutMs)
        return if (awaitStopBounded(job, budgetNanos)) JobStop.STOPPED else JobStop.NOT_STOPPED
    }

    /**
     * Bounded wait for the job to finish. An interrupt arriving at the calling thread
     * during the wait must not abandon the stop check (that would return without
     * knowing whether the job stopped), so the wait continues until the same budget is
     * exhausted and the caller's interrupt status is restored before returning.
     */
    private fun awaitStopBounded(job: PackWorker.JobHandle<TaskOutcome>, timeoutNanos: Long): Boolean {
        val deadline = System.nanoTime() + timeoutNanos
        var interruptedWhileWaiting = false
        try {
            while (true) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) return job.awaitStoppedNanos(0L)
                try {
                    return job.awaitStoppedNanos(remaining)
                } catch (_: InterruptedException) {
                    interruptedWhileWaiting = true
                }
            }
        } finally {
            if (interruptedWhileWaiting) Thread.currentThread().interrupt()
        }
    }

    internal fun handleTimeout(plan: InvocationPlan, job: PackWorker.JobHandle<TaskOutcome>): PackResult {
        plan.cancellation.cancel("timed out after ${plan.timeoutMs} ms")
        val elapsedMs = elapsed(plan.startNanos)
        trackerAddElapsed(plan, elapsedMs)
        // 覆盖排队超时、运行超时与不协作 NEEDS_RESTART；每 plan 至多一次。
        trackerAddTimeoutOnce(plan)
        return when (stopJobBounded(job)) {
            JobStop.REMOVED_FROM_QUEUE -> {
                val diagnostic = PackDiagnostic(
                    code = PackErrorCode.TIMEOUT,
                    message = "pack call timed out after ${plan.timeoutMs} ms before it started",
                    details = mapOf("requestId" to plan.requestId),
                )
                PackResult.failure(plan.requestId, diagnostic, elapsedMs)
            }

            JobStop.STOPPED -> {
                val diagnostic = PackDiagnostic(
                    code = PackErrorCode.TIMEOUT,
                    message = "pack call timed out after ${plan.timeoutMs} ms",
                    details = mapOf("requestId" to plan.requestId),
                )
                applyFailureSideEffects(plan, diagnostic)
                PackResult.failure(plan.requestId, diagnostic, elapsedMs)
            }

            JobStop.NOT_STOPPED -> {
                val diagnostic = PackDiagnostic(
                    code = PackErrorCode.NEEDS_RESTART,
                    message = "pack call timed out and did not stop within " +
                        "${executionPolicy.closeTimeoutMs} ms; restart required",
                    details = mapOf("requestId" to plan.requestId),
                )
                quarantineUnstoppedJob(plan, diagnostic)
                PackResult.failure(plan.requestId, diagnostic, elapsedMs)
            }
        }
    }

    /**
     * T5: fallback for a caller thread that was interrupted while waiting for its
     * call. The previous code cancelled the signal and returned CANCELLED at once
     * without checking the in-flight job, so a still-queued job executed later and a
     * non-cooperative job kept the only worker thread without any isolation. This
     * reuses the timeout stop mechanism ([stopJobBounded]) and differs only in the
     * accounting: a cancellation never counts as a timeout, never marks the pack
     * broken and credits worker CPU exactly as any other call (once, by `runPlan`).
     * The interrupt status of the calling thread is restored by the caller.
     */
    internal fun handleCallerInterrupt(plan: InvocationPlan, job: PackWorker.JobHandle<TaskOutcome>): PackResult {
        plan.cancellation.cancel("caller interrupted")
        val stop = stopJobBounded(job)
        val elapsedMs = elapsed(plan.startNanos)
        trackerAddElapsed(plan, elapsedMs)
        return when (stop) {
            JobStop.REMOVED_FROM_QUEUE, JobStop.STOPPED -> PackResult.failure(
                plan.requestId,
                PackDiagnostic(
                    code = PackErrorCode.CANCELLED,
                    message = "pack call was interrupted",
                ),
                elapsedMs,
            )

            JobStop.NOT_STOPPED -> {
                val diagnostic = PackDiagnostic(
                    code = PackErrorCode.NEEDS_RESTART,
                    message = "pack call was interrupted and did not stop within " +
                        "${executionPolicy.closeTimeoutMs} ms; restart required",
                    details = mapOf("requestId" to plan.requestId),
                )
                quarantineUnstoppedJob(plan, diagnostic)
                PackResult.failure(plan.requestId, diagnostic, elapsedMs)
            }
        }
    }

    /**
     * Isolates a job whose thread did not stop within the close budget: the pack is
     * marked NEEDS_RESTART (later admissions are rejected) and its CPU observation
     * stays open until the late `runPlan` finally of the same revision closes it.
     */
    private fun quarantineUnstoppedJob(plan: InvocationPlan, diagnostic: PackDiagnostic) {
        plan.cpuPendingFromTimeout = true
        synchronized(stateLock) {
            records[plan.packId]?.takeIf { it.ref == plan.ref }
                ?.metrics?.markCpuObservationIncomplete()
        }
        markNeedsRestart(plan.packId, plan.ref, diagnostic)
    }

    internal fun deliver(plan: InvocationPlan, outcome: TaskOutcome): PackResult {
        val elapsedMs = elapsed(plan.startNanos)
        trackerAddElapsed(plan, elapsedMs)
        return when (outcome) {
            is TaskOutcome.Failure -> {
                if (outcome.diagnostic.code == PackErrorCode.TIMEOUT) trackerAddTimeoutOnce(plan)
                recordExecutionDiagnostic(plan, outcome.diagnostic)
                applyFailureSideEffects(plan, outcome.diagnostic)
                PackResult.failure(plan.requestId, outcome.diagnostic, elapsedMs)
            }

            is TaskOutcome.Success -> {
                plan.cancellation.reason?.let { reason ->
                    val diagnostic = PackDiagnostic(
                        code = PackErrorCode.CANCELLED,
                        message = "pack call was cancelled: $reason",
                        details = mapOf("requestId" to plan.requestId),
                    )
                    return PackResult.failure(plan.requestId, diagnostic, elapsedMs)
                }
                if (System.nanoTime() - plan.deadlineNanos >= 0L) {
                    trackerAddTimeoutOnce(plan)
                    val diagnostic = PackDiagnostic(
                        code = PackErrorCode.TIMEOUT,
                        message = "pack result arrived after its deadline",
                        details = mapOf("requestId" to plan.requestId),
                    )
                    applyFailureSideEffects(plan, diagnostic)
                    return PackResult.failure(plan.requestId, diagnostic, elapsedMs)
                }
                val deliveryFailure = synchronized(stateLock) {
                    val record = records[plan.packId]
                    when {
                        record == null || record.ref != plan.ref -> PackDiagnostic(
                            code = PackErrorCode.CANCELLED,
                            message = "pack revision changed before result delivery",
                            details = mapOf("requestId" to plan.requestId),
                        )

                        !record.stored.enabled -> PackDiagnostic(
                            code = PackErrorCode.CANCELLED,
                            message = "pack was disabled before result delivery",
                            details = mapOf("requestId" to plan.requestId),
                        )

                        record.runtimeNeedsRestart -> PackDiagnostic(
                            code = PackErrorCode.NEEDS_RESTART,
                            message = "pack was quarantined before result delivery",
                            details = mapOf("requestId" to plan.requestId),
                        )

                        record.transition -> PackDiagnostic(
                            code = PackErrorCode.CANCELLED,
                            message = "pack changed revision before result delivery",
                            details = mapOf("requestId" to plan.requestId),
                        )

                        else -> null
                    }
                }
                if (deliveryFailure != null) {
                    return PackResult.failure(plan.requestId, deliveryFailure, elapsedMs)
                }
                markHealthy(plan.packId, plan.ref)
                PackResult.ok(plan.requestId, outcome.dataJson, elapsedMs)
            }
        }
    }

    private fun runPlan(plan: InvocationPlan): TaskOutcome {
        // CPU 只在本 worker 线程的 runPlan 内取样：排队墙钟与 HTTP park 不计。
        val cpuClock = environment.workerCpuClock
        val cpuStartNanos = cpuClock?.currentThreadCpuTimeNanos()
        try {
            return try {
                val call = PackCallContext(
                    requestId = plan.requestId,
                    packRef = plan.ref,
                    caller = plan.caller,
                    deadlineNanos = plan.deadlineNanos,
                    cancellation = plan.cancellation,
                    runtimeNetwork = plan.network,
                )
                call.checkActive()
                // Worker-start re-check: the record must still be active and,
                // for an MCP command entry, the host command authorization (and
                // read-alias import grants) must still hold. A grant revoked
                // between admission and worker start must not execute anything;
                // the failure is a cancellation-class diagnostic, never timeout.
                val gate: Pair<PackRecord?, String?> = synchronized(stateLock) {
                    val current = records[plan.packId]
                    if (current == null) {
                        null to "pack was uninstalled"
                    } else if (current.ref != plan.ref || !current.stored.enabled || current.transition) {
                        null to "pack revision is no longer active"
                    } else {
                        val mcpEntry = plan.entry as? PackEntryPoint.McpCommand
                        val authorizationFailure = if (mcpEntry == null) {
                            null
                        } else {
                            val command = current.manifest.commandByName(mcpEntry.name)
                            val denial = if (command == null) {
                                PackDiagnostic(
                                    code = PackErrorCode.COMMAND_NOT_FOUND,
                                    message = "pack command '${mcpEntry.name}' is not declared",
                                )
                            } else {
                                mcpCommandDenial(
                                    ref = current.ref,
                                    manifest = current.manifest,
                                    grant = current.stored.grant,
                                    command = command,
                                    clientId = (plan.caller as? PackCaller.Mcp)?.clientId,
                                )
                            }
                            if (denial != null) "MCP command authorization revoked" else null
                        }
                        if (authorizationFailure == null) {
                            current to null
                        } else {
                            null to authorizationFailure
                        }
                    }
                }
                val record = gate.first
                    ?: return TaskOutcome.Failure(
                        cancelledDiagnostic(gate.second ?: "pack revision is no longer active"),
                    )
                val component = plan.manifest.componentById(plan.componentId)
                    ?: return TaskOutcome.Failure(
                        PackDiagnostic(
                            code = PackErrorCode.COMPONENT_MISSING,
                            message = "component '${plan.componentId}' is not declared",
                            path = "components/${plan.componentId}",
                        ),
                    )
                if (!plan.worker.isWorkerThread()) {
                    return TaskOutcome.Failure(
                        PackDiagnostic(
                            code = PackErrorCode.INTERNAL,
                            message = "pack code attempted to run outside its worker",
                        ),
                    )
                }
                val instance = getOrLoad(record, plan.manifest, plan.ref, component, call)
                call.checkActive()
                val result = instance.invoke(plan.command, plan.argJson, call)
                call.checkActive()
                if (result.length > PackJsProtocol.MAX_JSON_CHARS) {
                    return TaskOutcome.Failure(
                        PackDiagnostic(
                            code = PackErrorCode.IMPORT_LIMIT_EXCEEDED,
                            message = "pack result exceeds ${PackJsProtocol.MAX_JSON_CHARS} characters",
                        ),
                    )
                }
                TaskOutcome.Success(result)
            } catch (e: PackException) {
                TaskOutcome.Failure(e.diagnostic)
            } catch (e: PackCancelledException) {
                TaskOutcome.Failure(e.diagnostic)
            } catch (e: PackTimeoutException) {
                TaskOutcome.Failure(e.diagnostic)
            } catch (e: CancellationException) {
                TaskOutcome.Failure(cancelledDiagnostic(e.message ?: "cancelled"))
            } catch (t: Throwable) {
                TaskOutcome.Failure(
                    PackDiagnostic(
                        code = PackErrorCode.INTERNAL,
                        message = "pack component failed: ${t.javaClass.simpleName}",
                        details = mapOf("requestId" to plan.requestId),
                    ),
                )
            }
        } finally {
            creditWorkerCpu(plan, cpuClock, cpuStartNanos)
        }
    }

    private fun creditWorkerCpu(
        plan: InvocationPlan,
        clock: PackWorkerCpuClock?,
        startNanos: Long?,
    ) {
        if (clock == null) {
            if (!cpuClockMissingNoted) {
                cpuClockMissingNoted = true
                synchronized(stateLock) {
                    records[plan.packId]?.takeIf { it.ref == plan.ref }
                        ?.metrics?.markCpuClockUnavailable()
                }
            }
            return
        }
        if (startNanos == null || startNanos < 0L) {
            trackerMarkCpuSampleFailed(plan)
            return
        }
        val endNanos = clock.currentThreadCpuTimeNanos()
        if (endNanos < startNanos) {
            trackerMarkCpuSampleFailed(plan)
            return
        }
        trackerAddWorkerCpuNanos(plan, endNanos - startNanos)
    }

    private fun trackerMarkCpuSampleFailed(plan: InvocationPlan) {
        synchronized(stateLock) {
            records[plan.packId]?.takeIf { it.ref == plan.ref }?.metrics?.markCpuSampleFailed()
        }
    }

    private fun trackerAddWorkerCpuNanos(plan: InvocationPlan, nanos: Long) {
        if (nanos < 0L || !plan.workerCpuCredited.compareAndSet(false, true)) return
        synchronized(stateLock) {
            records[plan.packId]?.takeIf { it.ref == plan.ref }?.let { record ->
                record.metrics.addWorkerCpuNanos(nanos)
                if (plan.cpuPendingFromTimeout) record.metrics.cpuObservationClosed()
            }
        }
    }

    private fun getOrLoad(
        record: PackRecord,
        manifest: PackManifest,
        ref: PackRef,
        component: ComponentSpec,
        call: PackCallContext,
    ): PackInstance {
        if (!isRefActive(ref)) throw PackCancelledException("pack revision is no longer active")
        val scope = scopeFor(record, manifest, ref)
        synchronized(stateLock) {
            scope.instances[component.id]?.let { return it }
        }
        val provider = environment.runtimeProvider(component.kind)
            ?: throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.COMPONENT_MISSING,
                    message = "no runtime provider is installed for ${component.kind.wire} components",
                    path = "components/${component.id}",
                    details = mapOf("kind" to component.kind.wire),
                ),
            )
        // 批九 F2-02（W3-L）加载会话快照：实例缓存未命中、进入加载路径后、
        // probe 之前，向宿主策略源取一次不可变快照；本次会话的 probe 与 load
        // 复用同一值，设置在两者之间变更不会造成分叉。只有支持策略快照的
        // provider 加载 native 组件时才读取策略源（JS/DEX 不涉及加载模式，
        // 不支持策略的 provider 走旧签名＝AUTO，均不多读一次宿主设置）；缓存
        // 命中的分支已在上方返回，已加载实例不重新解析模式。
        val policyProvider = provider as? NativeLoadPolicyAwareProvider
        val nativeLoadPolicy = if (component is ComponentSpec.Native && policyProvider != null) {
            nativeLoadPolicySnapshot()
        } else {
            NativeLoadPolicy.AUTO
        }
        val availability = try {
            if (policyProvider != null) {
                policyProvider.probe(component, environment.platform, nativeLoadPolicy)
            } else {
                provider.probe(component, environment.platform)
            }
        } catch (e: Exception) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.LOAD_FAILED,
                    message = "runtime probe failed: ${e.javaClass.simpleName}",
                    path = "components/${component.id}",
                ),
                e,
            )
        }
        if (availability is RuntimeAvailability.Unavailable) {
            throw PackException(availability.failure)
        }
        componentPath(component)?.let { relative ->
            val file = store.componentFile(record.id, ref.revision, relative)
            if (!file.isFile) {
                throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.COMPONENT_MISSING,
                        message = "component '${component.id}' file '${relative.value}' is missing",
                        path = relative.value,
                        details = mapOf("component" to component.id),
                    ),
                )
            }
        }
        call.checkActive()
        val instance = try {
            if (policyProvider != null) {
                policyProvider.load(ref, component, scope.primitives, call, nativeLoadPolicy)
            } else {
                provider.load(ref, component, scope.primitives, call)
            }
        } catch (e: PackException) {
            // A load that failed after mapping trusted code (native dlopen
            // succeeded, a later step failed) leaves no closable instance, so
            // closeRuntimeScope would otherwise report a clean release. Mark
            // the pack NEEDS_RESTART durably; disable/uninstall fold this
            // mark into their residency reporting. The record mark alone is
            // not enough while this load races a lifecycle transition: a
            // disable that already advanced the epoch or an uninstall that
            // already removed the record rejects the mark, so the
            // manager-scoped witness (which survives both) is recorded first
            // and aggregated once disable/uninstall drained this worker.
            if (e.diagnostic.isResidentLoadFailure()) {
                val diagnostic = PackDiagnostic(
                    code = PackErrorCode.NEEDS_RESTART,
                    message = "component '${component.id}' failed to load but its code remains mapped in this process; restart required",
                    path = "components/${component.id}",
                )
                recordResidentLoadFailure(record.id, diagnostic)
                markNeedsRestart(record.id, ref, diagnostic)
            }
            throw e
        } catch (e: Exception) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.LOAD_FAILED,
                    message = "runtime provider failed to load '${component.id}': ${e.javaClass.simpleName}",
                    path = "components/${component.id}",
                ),
                e,
            )
        }
        if (instance.ref != ref || instance.componentId != component.id) {
            runCatching { instance.close() }
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.LOAD_FAILED,
                    message = "runtime returned an instance for another pack revision or component",
                    path = "components/${component.id}",
                ),
            )
        }
        synchronized(stateLock) {
            if (!isRefActiveLocked(ref)) {
                runCatching { instance.close() }
                throw PackCancelledException("pack revision is no longer active")
            }
            scope.instances[component.id] = instance
        }
        return instance
    }

    // ------------------------------------------------------------------
    // F2-02（W3-L）：native 加载策略——加载会话快照与只读出口
    // ------------------------------------------------------------------

    /**
     * 加载会话的策略快照：每次进入 native 加载路径（[getOrLoad] 的实例缓存
     * 未命中分支）时向宿主策略源现读一次，返回不可变枚举值。宿主环境未实现
     * [NativeLoadPolicySource] 时回落 [NativeLoadPolicy.AUTO]，与旧 provider
     * 签名的既有行为一致。
     */
    private fun nativeLoadPolicySnapshot(): NativeLoadPolicy =
        (environment as? NativeLoadPolicySource)?.currentNativeLoadPolicy() ?: NativeLoadPolicy.AUTO

    /**
     * stateLock 内一次性抓取的只读引用；模式求值在锁外做（与 [readMetrics]
     * 相同的两阶段读法）。
     */
    private class CapturedNativeLoadState(
        val ref: PackRef,
        val state: PackState,
        val nativeComponents: List<ComponentSpec.Native>,
        /** componentId -> 本进程内的已加载实例。 */
        val instances: Map<String, PackInstance>,
        val residentLoadFailure: Boolean,
    )

    /**
     * 只读出口（D-03 数据源）：已加载 native 实例的 pack ref、实例模式与
     * 给定策略下的 effective 模式。只读内存状态：不运行包代码、不做 IO、
     * 不构造 provider，也不会为取数触发任何加载。
     */
    override fun nativeLoadModeSnapshots(policy: NativeLoadPolicy): List<NativeLoadModeSnapshot> {
        val buildDefault = environment.defaultNativeLoadMode
        // 阶段 1：stateLock 内只抓引用。
        val captured = synchronized(stateLock) {
            records.values.mapNotNull { record ->
                val nativeComponents = record.manifest.components.filterIsInstance<ComponentSpec.Native>()
                if (nativeComponents.isEmpty()) return@mapNotNull null
                // 实例表由该包的 worker 在关闭时清空；这里只是一份只读拷贝，
                // 拷贝瞬间恰好撞上清空时按“无已加载实例”处理（诊断快照，
                // 不是准入判定）。
                val instances = record.scope?.let { scope ->
                    try {
                        LinkedHashMap(scope.instances)
                    } catch (_: Exception) {
                        emptyMap()
                    }
                } ?: emptyMap()
                CapturedNativeLoadState(
                    ref = record.ref,
                    state = record.state(),
                    nativeComponents = nativeComponents,
                    instances = instances,
                    residentLoadFailure = residentLoadFailures.containsKey(record.id),
                )
            }
        }
        // 阶段 2：锁外用唯一 resolver 求值。
        return captured
            .sortedBy { it.ref.id.value }
            .map { item ->
                val loaded = ArrayList<NativeInstanceMode>()
                val unknown = ArrayList<String>()
                item.nativeComponents.forEach { component ->
                    val instance = item.instances[component.id] ?: return@forEach
                    val mode = (instance as? NativeLoadModeAware)?.loadedNativeLoadMode
                    if (mode != null) {
                        loaded += NativeInstanceMode(component.id, mode)
                    } else {
                        // 不报告模式的实例无法与策略比较，绝不计为可重载。
                        unknown += component.id
                    }
                }
                NativeLoadModeSnapshot(
                    ref = item.ref,
                    state = item.state,
                    policy = policy,
                    loadedInstances = loaded,
                    unknownInstanceModes = unknown,
                    effectiveModes = item.nativeComponents.associate { component ->
                        component.id to NativeLoadPolicyResolver.effectiveMode(component, policy, buildDefault)
                    },
                    residentLoadFailure = item.residentLoadFailure,
                )
            }
    }

    /**
     * [policy] 下的待处理包：native 驻留失败或已隔离（NEEDS_RESTART）的包，
     * 无论有无已加载实例都只有进程重启能清除，记为
     * [NativeRestartKind.PROCESS_RESTART]；否则有已加载实例且实例模式与
     * [policy] 的 effective 模式不一致的包记为 [NativeRestartKind.RELOADABLE]。
     * 切换策略从不清除 NEEDS_RESTART 标志。
     */
    override fun pendingNativeRestarts(policy: NativeLoadPolicy): List<NativePendingRestart> =
        nativeLoadModeSnapshots(policy).mapNotNull { snapshot ->
            when {
                snapshot.needsProcessRestart ->
                    NativePendingRestart(snapshot.ref, NativeRestartKind.PROCESS_RESTART)

                snapshot.hasModeMismatch ->
                    NativePendingRestart(snapshot.ref, NativeRestartKind.RELOADABLE)

                else -> null
            }
        }

    /**
     * 同源只读包计数。[PackLoadCounts.enabled] 沿用既有生命周期口径
     * `state != DISABLED`（被隔离的 NEEDS_RESTART 包启用开关仍为开）；
     * [PackLoadCounts.loaded] 为本进程至少有一个已加载运行实例的包数。
     */
    override fun packLoadCounts(): PackLoadCounts = synchronized(stateLock) {
        var enabled = 0
        var needsRestart = 0
        var loaded = 0
        records.values.forEach { record ->
            val state = record.state()
            if (state != PackState.DISABLED) enabled++
            if (state == PackState.NEEDS_RESTART) needsRestart++
            if (record.scope?.instances?.isNotEmpty() == true) loaded++
        }
        PackLoadCounts(
            installed = records.size,
            enabled = enabled,
            needsRestart = needsRestart,
            loaded = loaded,
        )
    }

    private fun scopeFor(
        record: PackRecord,
        manifest: PackManifest,
        ref: PackRef,
    ): PackRuntimeScope {
        val existing = synchronized(stateLock) {
            if (!isRefActiveLocked(ref)) throw PackCancelledException("pack revision is no longer active")
            record.scope?.takeIf { it.ref == ref }
        }
        if (existing != null) return existing
        val grant = synchronized(stateLock) { record.stored.grant }
        val tracker = synchronized(stateLock) { record.metrics }
        val guard = PackEpochGuard { isRefActive(ref) }
        val storage = io.legado.pack.storage.PackStorageImpl(layout, record.id, ref.revision, guard)
        val kv = PackKeyValueStoreImpl(layout, record.id, limits, guard)
        val http = PackHttpClientImpl(
            policy = manifest.network,
            openNetworkApproved = grant.networkOpenApproved,
            cookieFile = File(layout.cookiesDir(record.id), "cookies.json"),
            limits = limits,
            guard = guard,
            tracker = tracker,
            // 批九 F3-03（W3-N）：只传递 manifest 的可选 TLS 档位；null 保持原行为。
            tlsPolicy = manifest.tlsPolicy,
            onDiagnostic = { requestId, diagnostic ->
                // HTTP 请求相关诊断显式携 requestId；生命周期/存储类无调用上下文时为 null。
                diagnosticsStore.recordDiagnostic(ref, requestId, diagnostic)
            },
            onHttpEvent = { requestId, event ->
                // 成功传输事件用 code=null（levelFor(null)=INFO），不为成功造红牌；
                // 失败分类仍走 PackResult 诊断（delivery 时按 requestId 记录红牌）。
                // Direct 事件不放入 proxyEndpoint 键。
                diagnosticsStore.record(
                    packRef = ref,
                    requestId = requestId,
                    code = null,
                    message = event.event,
                    path = null,
                    details = buildMap {
                        put("httpSequence", event.httpSequence.toString())
                        put("hop", event.hop.toString())
                        put("transport", event.transport)
                        event.proxyEndpoint?.let { put("proxyEndpoint", it) }
                        put("targetHost", event.targetHost)
                        put("method", event.method)
                        put("outcome", event.outcome)
                        event.status?.let { put("status", it.toString()) }
                        event.elapsedMs?.let { put("elapsedMs", it.toString()) }
                    },
                )
            },
        )
        val crypto = PackCryptoImpl(guard)
        val logger: PackLogger = PackLoggerImpl(logStore, record.id, ref, guard, tracker)
        val worker = synchronized(stateLock) { record.worker }
        if (worker == null) {
            http.close()
            throw PackCancelledException("pack worker is unavailable")
        }
        val components = PackComponentInvokerImpl(ref, guard) { componentId, command, argJson, call ->
            invokeComponentOnWorker(record, manifest, ref, worker, componentId, command, argJson, call)
        }
        // deviceProfile mount gate: the section's presence is the only switch.
        // Without it the context stays null and no runtime mounts a device
        // surface; with it, declared fields override and everything else in
        // the closed name set passes through the host-injected real facts.
        val device = manifest.deviceProfile?.let { profile ->
            io.legado.pack.api.PackDeviceView(profile, environment.deviceFacts)
        }
        val primitives = PackPrimitivesContext(
            ref = ref,
            manifest = manifest,
            platform = environment.platform,
            storage = storage,
            kv = kv,
            http = http,
            crypto = crypto,
            logger = logger,
            components = components,
            limits = limits,
            device = device,
            httpClient = http,
        )
        val created = PackRuntimeScope(ref, primitives)
        val selected = synchronized(stateLock) {
            if (!isRefActiveLocked(ref)) {
                created.primitives.close()
                throw PackCancelledException("pack revision is no longer active")
            }
            val current = record.scope
            if (current != null && current.ref == ref) {
                current
            } else {
                record.scope = created
                created
            }
        }
        if (selected !== created) created.primitives.close()
        return selected
    }

    private fun invokeComponentOnWorker(
        record: PackRecord,
        manifest: PackManifest,
        ref: PackRef,
        worker: PackWorker,
        componentId: String,
        command: String,
        argJson: String,
        call: PackCallContext,
    ): String {
        if (!worker.isWorkerThread()) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.INTERNAL,
                    message = "component invocation must run on the pack worker",
                ),
            )
        }
        val depth = componentCallDepth.get() ?: 0
        if (depth >= MaxComponentCallDepth) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.INVALID_REQUEST,
                    message = "component call depth exceeds $MaxComponentCallDepth",
                ),
            )
        }
        componentCallDepth.set(depth + 1)
        try {
            call.checkActive()
            if (!isRefActive(ref)) throw PackCancelledException("pack revision is no longer active")
            val commandSpec = manifest.commandByName(command)
                ?: throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.COMMAND_NOT_FOUND,
                        message = "unknown component command",
                        path = "commands/$command",
                    ),
                )
            if (commandSpec.componentId != componentId) {
                throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.PERMISSION_DENIED,
                        message = "command '$command' belongs to component '${commandSpec.componentId}'",
                        path = "commands/$command",
                    ),
                )
            }
            val component = manifest.componentById(componentId)
                ?: throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.COMPONENT_MISSING,
                        message = "component '$componentId' is not declared",
                    ),
                )
            val instance = getOrLoad(record, manifest, ref, component, call)
            val result = instance.invoke(command, argJson, call)
            call.checkActive()
            if (result.length > PackJsProtocol.MAX_JSON_CHARS) {
                throw PackException(
                    PackDiagnostic(
                        code = PackErrorCode.IMPORT_LIMIT_EXCEEDED,
                        message = "component result exceeds ${PackJsProtocol.MAX_JSON_CHARS} characters",
                    ),
                )
            }
            return result
        } finally {
            if (depth == 0) componentCallDepth.remove() else componentCallDepth.set(depth)
        }
    }

    private fun componentPath(component: ComponentSpec): RelativePath? = when (component) {
        is ComponentSpec.Js -> component.entry
        is ComponentSpec.Dex -> component.path
        is ComponentSpec.Native -> component.path
    }

    // ------------------------------------------------------------------
    // PackManager: self-test
    // ------------------------------------------------------------------

    override suspend fun selfTest(id: PackId): SelfTestReport = withContext(Dispatchers.IO) {
        selfTestBlocking(id)
    }

    private fun selfTestBlocking(id: PackId): SelfTestReport {
        ensureOpen()
        val startedAt = System.currentTimeMillis()
        val runId = newRunId()
        val snapshot = synchronized(stateLock) {
            records[id]?.let { Triple(it.ref, it.manifest, it.state()) }
        } ?: throw PackException(
            PackDiagnostic(
                code = PackErrorCode.PACK_NOT_FOUND,
                message = "pack '${id.value}' is not installed",
            ),
        )
        val ref = snapshot.first
        val manifest = snapshot.second
        val state = snapshot.third
        val notes = trustNotes(manifest)
        val trackerBefore = synchronized(stateLock) { records[id]?.metrics }
        val before = trackerBefore?.snapshot(notes) ?: PackMetrics(notes = notes)
        val cases = ArrayList<SelfTestCaseResult>()
        val diagnostics = ArrayList<PackDiagnostic>()
        if (state == PackState.DISABLED || state == PackState.NEEDS_RESTART) {
            cases += SelfTestCaseResult(
                name = "pack-state",
                status = SelfTestStatus.SKIP,
                message = "pack is $state",
            )
            diagnostics += if (state == PackState.DISABLED) {
                PackDiagnostic(PackErrorCode.PACK_DISABLED, "pack is disabled")
            } else {
                PackDiagnostic(PackErrorCode.NEEDS_RESTART, "pack requires a process restart")
            }
        } else if (manifest.selfTests.isEmpty()) {
            cases += SelfTestCaseResult(
                name = "no-declared-self-tests",
                status = SelfTestStatus.SKIP,
                message = "manifest declares no self-tests",
            )
            diagnostics += PackDiagnostic(
                code = PackErrorCode.INVALID_REQUEST,
                message = "manifest declares no self-tests",
                path = "selfTests",
            )
        } else {
            manifest.selfTests.forEach { spec ->
                val admission = admit(
                    id = id,
                    expectedRef = ref,
                    entry = null,
                    directCommand = spec.command,
                    argJson = "",
                    caller = PackCaller.SelfTest,
                    timeoutMs = spec.timeoutMs,
                    cancellation = CancellationSignal(),
                    allowSelfTestDirect = true,
                    network = PackRuntimeNetwork.Direct,
                )
                when (admission) {
                    is Admission.Rejected -> {
                        cases += SelfTestCaseResult(
                            name = spec.name,
                            status = if (admission.diagnostic.code == PackErrorCode.NEEDS_RESTART) {
                                SelfTestStatus.ERROR
                            } else {
                                SelfTestStatus.SKIP
                            },
                            message = admission.diagnostic.message,
                        )
                        diagnostics += admission.diagnostic
                        if (admission.diagnostic.code == PackErrorCode.NEEDS_RESTART ||
                            admission.diagnostic.code == PackErrorCode.PACK_DISABLED
                        ) {
                            return@forEach
                        }
                    }

                    is Admission.Ready -> {
                        val result = executePlanBlocking(admission.plan)
                        val status = when (result.status) {
                            PackCallStatus.OK -> SelfTestStatus.PASS
                            PackCallStatus.TIMEOUT -> SelfTestStatus.TIMEOUT
                            PackCallStatus.CANCELLED -> SelfTestStatus.FAIL
                            PackCallStatus.NEEDS_RESTART -> SelfTestStatus.ERROR
                            PackCallStatus.ERROR -> SelfTestStatus.ERROR
                        }
                        cases += SelfTestCaseResult(
                            name = spec.name,
                            status = status,
                            message = result.message,
                            dataJson = result.dataJson,
                            elapsedMs = result.elapsedMs,
                        )
                        result.error?.let {
                            diagnostics += it
                        }
                    }
                }
            }
        }
        val finishedAt = System.currentTimeMillis()
        val trackerAfter = synchronized(stateLock) { records[id]?.metrics }
        val after = trackerAfter?.snapshot(notes) ?: PackMetrics(notes = notes)
        var report = SelfTestReport(
            runId = runId,
            packRef = ref,
            startedAtEpochMs = startedAt,
            finishedAtEpochMs = maxOf(startedAt, finishedAt),
            cases = cases,
            metrics = PackMetricsTracker.delta(
                before,
                after,
                workerCpuDeltaValid = trackerAfter != null && trackerAfter === trackerBefore,
            ),
            diagnostics = diagnostics,
        )
        val persistence = mutationLock.withLock {
            val stillCurrent = synchronized(stateLock) { records[id]?.ref == ref }
            if (!stillCurrent) {
                PackDiagnostic(
                    code = PackErrorCode.CANCELLED,
                    message = "self-test report was not persisted because the pack changed or was removed",
                )
            } else {
                selfTestStore.save(report)
            }
        }
        if (persistence != null) {
            report = report.copy(diagnostics = report.diagnostics + persistence)
        }
        val red = report.redCards
        if (red.isNotEmpty()) {
            markBroken(id, ref, red.first())
        } else if (report.cases.any { it.status == SelfTestStatus.PASS || it.status == SelfTestStatus.SKIP }) {
            markHealthy(id, ref)
        }
        return report
    }

    override fun selfTestReport(id: PackId, runId: String?): SelfTestReport? {
        val exists = synchronized(stateLock) { records.containsKey(id) }
        if (!exists) return null
        return selfTestStore.load(id, runId)
    }

    // ------------------------------------------------------------------
    // PackManager: read-only state
    // ------------------------------------------------------------------

    override fun info(id: PackId): PackInfo? = synchronized(stateLock) { records[id]?.toInfo() }

    override fun list(): List<PackInfo> = synchronized(stateLock) {
        records.values.map { it.toInfo() }.sortedBy { it.ref.id.value }
    }

    // ------------------------------------------------------------------
    // Manager-local diagnostics snapshots (read-only)
    // ------------------------------------------------------------------

    fun logEvents(id: PackId, limit: Int = 200): List<PackLogEntry> = logStore.snapshot(id, limit)

    fun diagnosticEvents(id: PackId? = null, limit: Int = 200): List<DiagnosticEvent> =
        diagnosticsStore.snapshot(id, limit)

    fun selfTestReports(id: PackId, limit: Int = 20): List<SelfTestReport> {
        val exists = synchronized(stateLock) { records.containsKey(id) }
        if (!exists) return emptyList()
        return selfTestStore.recent(id, limit)
    }

    fun logBytes(id: PackId): Long = logStore.diskBytes(id)

    override fun readLogEvents(id: PackId, limit: Int): List<PackLogEntry> =
        logStore.snapshot(id, limit)

    override fun readLogBytes(id: PackId): Long = logStore.diskBytes(id)

    override fun readLogFile(id: PackId): File = logStore.logFile(id)

    override fun readSelfTestReports(id: PackId, limit: Int): List<SelfTestReport> {
        val exists = synchronized(stateLock) { records.containsKey(id) }
        if (!exists) return emptyList()
        return selfTestStore.recent(id, limit)
    }

    // ------------------------------------------------------------------
    // PackEventReader: process-memory diagnostics snapshot (read-only)
    // ------------------------------------------------------------------

    override fun readEvents(id: PackId?, limit: Int): List<DiagnosticEvent> {
        if (limit <= 0) return emptyList()
        val bound = limit.coerceAtMost(
            if (id == null) MaxGlobalDiagnosticEvents else MaxPerPackDiagnosticEvents,
        )
        // PackDiagnosticsStore keeps its own memory lock and returns a
        // defensive copy; no manager lock, file IO or package execution here.
        return diagnosticsStore.snapshot(id, bound)
    }

    override fun hasPack(id: PackId): Boolean = synchronized(stateLock) {
        records.containsKey(id)
    }

    // ------------------------------------------------------------------
    // PackEventTap: live diagnostic event tap (read-only, Batch 9 O4 / W3-I)
    // ------------------------------------------------------------------

    /**
     * 只读挂接：把监听登记到进程内诊断环的旁路通知上（批九 O4／W3-I）。
     * 监听在事件写入环之后、于记录事件的线程同步收到防御拷贝；本方法不执行
     * 包代码、不做 IO、不持 stateLock，也不改变环与快照语义。
     */
    override fun addDiagnosticListener(listener: PackDiagnosticListener): Boolean =
        diagnosticsStore.addDiagnosticListener(listener)

    /** 按身份摘除监听；不影响其它监听与诊断环。 */
    override fun removeDiagnosticListener(listener: PackDiagnosticListener): Boolean =
        diagnosticsStore.removeDiagnosticListener(listener)

    fun metrics(id: PackId): PackMetrics = synchronized(stateLock) {
        records[id]?.let { record ->
            record.metrics.snapshot(trustNotes(record.manifest))
        } ?: PackMetrics()
    }

    // ------------------------------------------------------------------
    // X3: read-only live metrics snapshot
    // ------------------------------------------------------------------

    override fun readMetrics(id: PackId): PackMetricsSnapshot? {
        ensureOpen()
        // 阶段 1：stateLock 只抓引用，不做任何 IO/等待。
        val captured = synchronized(stateLock) {
            records[id]?.let { record ->
                CapturedMetrics(
                    ref = record.ref,
                    tracker = record.metrics,
                    worker = record.worker,
                    scope = record.scope,
                    quarantined = record.runtimeNeedsRestart,
                    generation = record.generation,
                )
            }
        } ?: return null                                     // 不存在＝null（禁止假空 0）

        // 阶段 2：全部释放 stateLock 后各自锁/stat。
        val live = captured.tracker.liveCounters()
        val notes = captured.tracker.statusNotes().toMutableList()
        val kvUsedBytes = PackKeyValueStoreImpl.readCommittedBytes(layout.kvDir(id))
        val http = captured.scope?.primitives?.httpCacheStats()
            ?: PackMetricsSnapshot.HttpCacheSnapshot(
                scope = "pack-epoch",
                proxyClientCount = 0,
                proxyClientLimit = PackHttpClientImpl.MaxProxyClients,
                directClientCreated = false,
                namedJarCount = 0,
                reason = "scope-not-initialized",
            )
        val workerStats = captured.worker?.queueStats()      // worker 自身 lock
        val worker = PackMetricsSnapshot.WorkerState(
            queueDepth = workerStats?.queueDepth ?: 0,
            queueCapacity = if (workerStats == null) 0 else executionPolicy.queueCapacity,
            running = workerStats?.running ?: false,
            quarantined = captured.quarantined,
        )
        val runtimeSource = environment as? PackHostRuntimeMetricsSource
        val js = runtimeSource?.jsCacheMetrics()             // app 层，JS cache 锁
        val dex = runtimeSource?.dexCacheMetrics()           // app 层，loaders 锁
        val limitations = ArrayList(DefaultMetricsLimitations)
        if (js == null) limitations += "caches.js=null: host-runtime-metrics-unavailable"
        if (dex == null) limitations += "caches.dex=null: host-runtime-metrics-unavailable"

        // 阶段 3：尾核 ref；换代/卸载期间不把两代数据拼在一起。
        val stillCurrent = synchronized(stateLock) { records[id]?.ref == captured.ref }
        if (!stillCurrent) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.CANCELLED,
                    message = "pack revision changed while metrics were being read",
                ),
            )
        }
        return PackMetricsSnapshot(
            schemaVersion = 1,
            ref = captured.ref,
            recordGeneration = captured.generation,
            counters = live,
            kv = PackMetricsSnapshot.KvUsage(
                usedBytes = kvUsedBytes,
                limitBytes = PackKeyValueStoreImpl.MAX_TOTAL_KV_BYTES,
                basis = "committed-kv-file-bytes",
            ),
            worker = worker,
            httpCache = http,
            jsCache = js,
            dexCache = dex,
            notes = notes,
            limitations = limitations,
        )
    }

    private class CapturedMetrics(
        val ref: PackRef,
        val tracker: PackMetricsTracker,
        val worker: PackWorker?,
        val scope: PackRuntimeScope?,
        val quarantined: Boolean,
        val generation: Long,
    )

    // ------------------------------------------------------------------
    // Close
    // ------------------------------------------------------------------

    override fun close() {
        mutationLock.withLock {
            if (closed) return
            closed = true
            // Uncommitted staging is discarded now (same discard path as
            // prepareImport eviction) instead of waiting for the next
            // construction's scanAndRecover to reclaim it.
            val pendingPreviews = synchronized(stateLock) {
                val pending = previews.values.toList()
                previews.clear()
                pending
            }
            pendingPreviews.forEach { prepared ->
                runCatching { importer.discard(prepared) }.onFailure { error ->
                    diagnosticsStore.record(
                        null,
                        null,
                        PackErrorCode.IO_FAILED,
                        "cannot discard pending import staging during close: ${error.message}",
                        path = "staging/${prepared.preview.token}",
                    )
                }
            }
            val snapshot = synchronized(stateLock) { records.values.toList() }
            snapshot.forEach { cancelActiveCalls(it.id, null) }
            snapshot.forEach { record ->
                val worker = synchronized(stateLock) { record.worker }
                if (worker != null) {
                    val drained = worker.awaitIdle(executionPolicy.closeTimeoutMs)
                    if (drained) {
                        closeRuntimeScope(record.id, synchronized(stateLock) { record.scope }, worker)
                    }
                    worker.shutdownBounded(executionPolicy.closeTimeoutMs)
                }
            }
            logStore.close()
            supportActivity.clear()
        }
    }

    // ------------------------------------------------------------------
    // Recovery / registration
    // ------------------------------------------------------------------

    private fun recoverFromDisk() {
        val recovery = try {
            store.scanAndRecover()
        } catch (e: PackException) {
            throw e
        } catch (e: Exception) {
            throw PackException(
                PackDiagnostic(
                    code = PackErrorCode.IO_FAILED,
                    message = "cannot scan the packs directory: ${e.message}",
                ),
                e,
            )
        }
        recovery.diagnostics.forEach { diagnostic ->
            diagnosticsStore.record(null, null, diagnostic.code, diagnostic.message, diagnostic.path, diagnostic.details)
        }
        recovery.packs.forEach { stored ->
            var fixed = stored
            var runtimeBroken = stored.broken
            // Migration for installations that predate the durable ledger (no
            // .epochs.json on disk): raise the high-water mark to the stored
            // epoch before the pack can be uninstalled, so a reinstall of the
            // same content cannot fall back onto an epoch this installation
            // already used for host-side grant binding. A failed migration
            // fails closed (constructor) instead of restarting the numbering.
            installLedger.reserve(fixed.id, fixed.epoch)
            if (!stored.grantMatchesPermissions ||
                (stored.enabled && !stored.grant.approves(stored.manifest.permissions))
            ) {
                fixed = fixed.copy(enabled = false)
                runtimeBroken = runtimeBroken ?: PackDiagnostic(
                    code = PackErrorCode.PERMISSION_DENIED,
                    message = "stored grant no longer matches the manifest",
                    path = "grant",
                )
            }
            val record = PackRecord(
                stored = fixed,
                runtimeNeedsRestart = false,
                runtimeBroken = runtimeBroken,
                generation = recordGenerationCounter.incrementAndGet(),
            )
            records[fixed.id] = record
            if (fixed != stored) {
                persistRecord(record)
            }
        }
        publishInitialRegistrations()
    }

    private fun publishInitialRegistrations() {
        val candidates = currentRegistrations()
        val full = replaceRegistrations(candidates)
        if (full is RegistrationResult.Applied) {
            recordSinkFailures(full)
            return
        }
        val rejected = full as RegistrationResult.Rejected
        rejected.diagnostics.forEach { diagnostic ->
            diagnosticsStore.record(null, null, diagnostic.code, diagnostic.message, diagnostic.path, diagnostic.details)
        }
        // One conflicting pack must not prevent every other pack from being
        // registered; fall back to incremental acceptance.
        replaceRegistrations(emptyList())
        val accepted = ArrayList<PackRegistration>()
        candidates.forEach { candidate ->
            val attempt = replaceRegistrations(accepted + candidate)
            if (attempt is RegistrationResult.Applied) {
                accepted += candidate
            } else {
                (attempt as RegistrationResult.Rejected).diagnostics.forEach { diagnostic ->
                    diagnosticsStore.record(
                        candidate.ref,
                        null,
                        diagnostic.code,
                        diagnostic.message,
                        diagnostic.path,
                        diagnostic.details,
                    )
                }
            }
        }
    }

    private fun currentRegistrations(
        extra: StoredPack? = null,
        excludeId: PackId? = null,
    ): List<PackRegistration> {
        val result = ArrayList<PackRegistration>()
        synchronized(stateLock) {
            records.values.forEach { record ->
                if (record.id == excludeId) return@forEach
                val stored = record.stored
                if (stored.enabled) {
                    result += PackRegistration(stored.ref, stored.manifest)
                }
            }
        }
        if (extra != null && extra.enabled) {
            result.removeAll { it.ref.id == extra.id }
            result += PackRegistration(extra.ref, extra.manifest)
        }
        return result.sortedBy { it.ref.id.value }
    }

    private fun replaceRegistrations(candidates: List<PackRegistration>): RegistrationResult {
        return try {
            registry.replaceAll(candidates)
        } catch (e: Exception) {
            RegistrationResult.Rejected(
                listOf(
                    PackDiagnostic(
                        code = PackErrorCode.INTERNAL,
                        message = "registration update failed: ${e.javaClass.simpleName}",
                    ),
                ),
                runCatching { registry.snapshot() }
                    .getOrElse { io.legado.pack.registry.PackRegistrationSnapshot(0L, emptyMap()) },
            )
        }
    }

    private fun recordSinkFailures(applied: RegistrationResult.Applied) {
        applied.sinkFailures.forEach { diagnostic ->
            diagnosticsStore.record(null, null, diagnostic.code, diagnostic.message, diagnostic.path, diagnostic.details)
        }
    }

    // ------------------------------------------------------------------
    // Runtime release
    // ------------------------------------------------------------------

    private data class CloseSummary(
        val released: Boolean,
        val stillResident: Boolean,
        val needsRestart: Boolean,
        val failure: PackDiagnostic?,
    ) {
        companion object {
            fun released(): CloseSummary = CloseSummary(true, false, false, null)

            fun resident(message: String): CloseSummary = CloseSummary(
                released = false,
                stillResident = true,
                needsRestart = true,
                failure = PackDiagnostic(PackErrorCode.NEEDS_RESTART, message),
            )
        }
    }

    private fun closeRuntimeScope(
        id: PackId,
        scope: PackRuntimeScope?,
        worker: PackWorker?,
    ): CloseSummary {
        if (scope == null) return CloseSummary.released()
        if (worker == null) return CloseSummary.resident("pack worker is unavailable")
        if (!worker.awaitIdle(executionPolicy.closeTimeoutMs)) {
            return CloseSummary.resident("pack calls did not stop within ${executionPolicy.closeTimeoutMs} ms")
        }
        val future = try {
            worker.submit { closeScopeBlocking(scope) }
        } catch (_: RejectedExecutionException) {
            return CloseSummary.resident("pack worker refused its close task")
        }
        return try {
            future.get(executionPolicy.closeTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.interruptWorker()
            CloseSummary.resident("component close did not finish within ${executionPolicy.closeTimeoutMs} ms")
        } catch (e: ExecutionException) {
            CloseSummary(
                released = false,
                stillResident = true,
                needsRestart = true,
                failure = PackDiagnostic(
                    code = PackErrorCode.LOAD_FAILED,
                    message = "component close failed: ${e.cause?.javaClass?.simpleName ?: "unknown"}",
                ),
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            CloseSummary.resident("interrupted while closing pack code")
        } catch (e: CancellationException) {
            CloseSummary.resident("pack close task was cancelled")
        }
    }

    private fun closeScopeBlocking(scope: PackRuntimeScope): CloseSummary {
        var released = true
        var resident = false
        var needsRestart = false
        var failure: PackDiagnostic? = null
        scope.instances.values.toList().forEach { instance ->
            try {
                val outcome = instance.close()
                if (!outcome.released) released = false
                if (outcome.stillResident) resident = true
                if (outcome.needsRestart) needsRestart = true
                if (outcome.failure != null && failure == null) failure = outcome.failure
            } catch (e: Exception) {
                released = false
                resident = true
                needsRestart = true
                if (failure == null) {
                    failure = PackDiagnostic(
                        code = PackErrorCode.LOAD_FAILED,
                        message = "component close threw ${e.javaClass.simpleName}",
                    )
                }
            }
        }
        scope.instances.clear()
        try {
            scope.primitives.close()
        } catch (e: Exception) {
            if (failure == null) {
                failure = PackDiagnostic(
                    code = PackErrorCode.LOAD_FAILED,
                    message = "primitive close failed: ${e.javaClass.simpleName}",
                )
            }
        }
        return if (released && !resident && !needsRestart) {
            CloseSummary.released()
        } else {
            CloseSummary(
                released = false,
                stillResident = true,
                needsRestart = true,
                failure = failure ?: PackDiagnostic(
                    code = PackErrorCode.NEEDS_RESTART,
                    message = "pack code did not report a clean release",
                ),
            )
        }
    }

    // ------------------------------------------------------------------
    // Epoch / persistence helpers
    // ------------------------------------------------------------------

    private fun isRefActive(ref: PackRef): Boolean = synchronized(stateLock) { isRefActiveLocked(ref) }

    private fun isRefActiveLocked(ref: PackRef): Boolean {
        if (closed) return false
        val record = records[ref.id] ?: return false
        return record.ref == ref &&
            record.stored.enabled &&
            !record.transition &&
            !record.runtimeNeedsRestart
    }

    private fun isOnOwnWorker(id: PackId): Boolean {
        val worker = synchronized(stateLock) { records[id]?.worker } ?: return false
        return worker.isWorkerThread()
    }

    private fun cancelActiveCalls(id: PackId, ref: PackRef?) {
        val calls = synchronized(stateLock) {
            activeCalls.values.filter { call ->
                call.packId == id && (ref == null || call.ref == ref)
            }
        }
        calls.forEach { it.cancellation.cancel("pack state changed") }
    }

    private fun trackerAddElapsed(plan: InvocationPlan, elapsedMs: Long) {
        synchronized(stateLock) {
            records[plan.packId]?.takeIf { it.ref == plan.ref }?.metrics?.addElapsed(elapsedMs)
        }
    }

    private fun trackerAddTimeoutOnce(plan: InvocationPlan) {
        if (!plan.timeoutLatch.compareAndSet(false, true)) return
        synchronized(stateLock) {
            records[plan.packId]?.takeIf { it.ref == plan.ref }?.metrics?.addTimeout()
        }
    }

    private fun trackerAddQueueRejection(plan: InvocationPlan) {
        synchronized(stateLock) {
            records[plan.packId]?.takeIf { it.ref == plan.ref }?.metrics?.addQueueRejected()
        }
    }

    private fun applyFailureSideEffects(plan: InvocationPlan, diagnostic: PackDiagnostic) {
        if (!diagnostic.isRedCard) return
        val fatal = diagnostic.code == PackErrorCode.COMPONENT_MISSING ||
            diagnostic.code == PackErrorCode.LOAD_FAILED ||
            diagnostic.code == PackErrorCode.NATIVE_PLATFORM ||
            diagnostic.code == PackErrorCode.TIMEOUT ||
            plan.caller is PackCaller.SelfTest
        if (fatal) {
            markBroken(plan.packId, plan.ref, diagnostic)
        }
    }

    private fun recordExecutionDiagnostic(plan: InvocationPlan, diagnostic: PackDiagnostic) {
        if (diagnostic.severity == io.legado.pack.api.PackSeverity.INFO) return
        diagnosticsStore.recordDiagnostic(plan.ref, plan.requestId, diagnostic)
    }

    private fun markBroken(id: PackId, ref: PackRef, diagnostic: PackDiagnostic) {
        val captured = synchronized(stateLock) {
            val record = records[id]?.takeIf { it.ref == ref } ?: return
            if (record.runtimeBroken == diagnostic) return
            record.runtimeBroken = diagnostic
            record.persisted() to record.persistSeq
        }
        persistMetadata(captured.first, captured.second)
        diagnosticsStore.recordDiagnostic(ref, null, diagnostic)
    }

    private fun markHealthy(id: PackId, ref: PackRef) {
        val captured = synchronized(stateLock) {
            val record = records[id]?.takeIf { it.ref == ref } ?: return
            if (record.runtimeBroken == null) return
            record.runtimeBroken = null
            record.persisted() to record.persistSeq
        }
        persistMetadata(captured.first, captured.second)
    }

    private fun markNeedsRestart(id: PackId, ref: PackRef, diagnostic: PackDiagnostic) {
        val captured = synchronized(stateLock) {
            val record = records[id]?.takeIf { it.ref == ref } ?: return
            record.runtimeNeedsRestart = true
            record.persisted() to record.persistSeq
        }
        persistMetadata(captured.first, captured.second)
        diagnosticsStore.recordDiagnostic(ref, null, diagnostic)
    }

    /**
     * Records the manager-scoped witness for a load failure whose trusted
     * code stayed mapped in this process. Unlike [markNeedsRestart] this
     * write is unconditional: it must succeed while a concurrent disable has
     * already advanced the admission epoch or a concurrent uninstall has
     * already removed the record — exactly the interleavings in which the
     * record-scoped mark is rejected.
     */
    private fun recordResidentLoadFailure(id: PackId, diagnostic: PackDiagnostic) {
        synchronized(stateLock) { residentLoadFailures[id] = diagnostic }
    }

    /**
     * Non-destructive read of the resident-load witness; disable is a
     * transient transition, so the entry stays available to the eventual
     * uninstall (and to a disable retry) until the record is really gone.
     */
    private fun peekResidentLoadFailure(id: PackId): PackDiagnostic? =
        synchronized(stateLock) { residentLoadFailures[id] }

    /**
     * Reads and clears the resident-load witness. Uninstall is the terminal
     * aggregation point: the restart it demands is the only real cleanup for
     * a pinned mapping, and consuming the witness here keeps a reinstall of
     * the same id from inheriting the previous installation's failure report
     * (a fresh load of the same path re-reports through the runtime anyway).
     */
    private fun takeResidentLoadFailure(id: PackId): PackDiagnostic? =
        synchronized(stateLock) { residentLoadFailures.remove(id) }

    private fun persistRecord(record: PackRecord): Boolean {
        val captured = synchronized(stateLock) { record.persisted() to record.persistSeq }
        return persistMetadata(captured.first, captured.second)
    }

    /**
     * Writes one record snapshot to `current.json` under the persist lock.
     *
     * Visible for the persistence-ordering white-box test only; production
     * callers go through [persistRecord] / the mark* helpers.
     *
     * Ordering guard: deliver-side markBroken/markHealthy run on their
     * callers' coroutines, so two snapshots of the same epoch can reach this
     * lock in reverse snapshot order (the older one persisted last). A
     * generation older than the live record — or an epoch below the live
     * epoch, which covers snapshots taken before a commit replacement — must
     * not reach the file; its state is superseded by the newer snapshot
     * derived from the same mutable record, so skipping it can only leave the
     * file at a state that the newer snapshot already wrote or will write.
     * A skipped write is not a failure: the lifecycle flows that roll back on
     * `false` must not revert an in-memory state that a newer snapshot has
     * already persisted. A record that no longer exists (uninstalled) also
     * skips: writing would resurrect metadata for a deleted pack.
     */
    internal fun persistMetadata(stored: StoredPack, seq: Long): Boolean {
        synchronized(persistLock) {
            val live = synchronized(stateLock) { records[stored.id] }
            if (live == null ||
                live.persistSeq > seq ||
                stored.epoch < live.stored.epoch
            ) {
                return true
            }
            try {
                store.writeMetadata(stored)
            } catch (e: Exception) {
                diagnosticsStore.record(
                    stored.ref,
                    null,
                    PackErrorCode.IO_FAILED,
                    "cannot persist pack metadata: ${e.message}",
                    path = "current.json",
                )
                return false
            }
        }
        return true
    }

    private fun ensureOpen() {
        if (closed) {
            throw PackException(PackDiagnostic(PackErrorCode.INTERNAL, "pack manager is closed"))
        }
    }

    private fun elapsed(startNanos: Long): Long =
        ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(0L)

    private fun newRequestId(): String = "req-" + randomHex(12)

    private fun newRunId(): String =
        System.currentTimeMillis().toString(16).padStart(16, '0') + "-" + randomHex(8)

    private fun randomHex(bytes: Int): String {
        val buffer = ByteArray(bytes)
        random.nextBytes(buffer)
        return PackHex.encode(buffer)
    }

    private fun trustNotes(manifest: PackManifest): List<String> {
        val notes = ArrayList<String>()
        if (manifest.components.any { it.kind != ComponentKind.JS }) {
            notes += "DEX/native components are trusted in-process code; metrics only cover framework primitives"
        }
        return notes
    }

    private fun cancelledDiagnostic(reason: String): PackDiagnostic =
        PackDiagnostic(PackErrorCode.CANCELLED, "pack call cancelled: $reason")

    private fun commandNotFound(name: String): PackDiagnostic =
        PackDiagnostic(
            code = PackErrorCode.COMMAND_NOT_FOUND,
            message = "pack command '$name' is not declared",
            path = "commands/$name",
        )

    private fun permissionDenied(message: String): PackDiagnostic =
        PackDiagnostic(code = PackErrorCode.PERMISSION_DENIED, message = message)

    private fun failure(
        requestId: String,
        code: PackErrorCode,
        message: String,
        startNanos: Long,
    ): PackResult = PackResult.failure(
        requestId,
        PackDiagnostic(code = code, message = message),
        elapsed(startNanos),
    )

    private companion object {
        const val MaxPendingPreviews = 16
        const val PendingPreviewTtlMs = 60L * 60 * 1_000
        const val MaxComponentCallDepth = 16
        const val MaxGlobalDiagnosticEvents = 2_000
        const val MaxPerPackDiagnosticEvents = 500
        val PACK_NOT_FOUND = PackErrorCode.PACK_NOT_FOUND
        val NEEDS_RESTART = PackErrorCode.NEEDS_RESTART
        val INVALID_REQUEST = PackErrorCode.INVALID_REQUEST
        val IO_FAILED = PackErrorCode.IO_FAILED
        val COMPONENT_MISSING = PackErrorCode.COMPONENT_MISSING
        val PERMISSION_DENIED = PackErrorCode.PERMISSION_DENIED
        val NETWORK_OPEN_REQUIRES_CONSENT = PackErrorCode.NETWORK_OPEN_REQUIRES_CONSENT
        val DefaultMetricsLimitations = listOf(
            "trusted DEX/native code can bypass framework primitives; counters are lower bounds",
            "workerCpuMs covers only the pack worker's current thread",
            "JS/DEX caches are host-shared provider state and are not owned by this pack",
            "snapshot sub-items are read under their own locks; not globally atomic",
        )
    }
}

internal sealed interface TaskOutcome {
    data class Success(val dataJson: String) : TaskOutcome
    data class Failure(val diagnostic: PackDiagnostic) : TaskOutcome
}
