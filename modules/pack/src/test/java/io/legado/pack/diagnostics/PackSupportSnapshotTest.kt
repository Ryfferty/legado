package io.legado.pack.diagnostics

import io.legado.pack.TestPacks
import io.legado.pack.api.ComponentKind
import io.legado.pack.api.PackCaller
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.PackException
import io.legado.pack.api.PackId
import io.legado.pack.api.PackMetrics
import io.legado.pack.api.PackResult
import io.legado.pack.api.SelfTestCaseResult
import io.legado.pack.api.SelfTestReport
import io.legado.pack.api.SelfTestStatus
import io.legado.pack.manager.DefaultPackManager
import io.legado.pack.manager.FakeEnvironment
import io.legado.pack.manager.FakeInstance
import io.legado.pack.manager.FakeRuntimeProvider
import io.legado.pack.manager.PackFixtures
import io.legado.pack.registry.PackRegistry
import io.legado.pack.storage.PackJsonText
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Batch 6 C1/C2 unit and manager-integration coverage:
 * in-flight/recent/concurrent activity, 32-entry bound, uninstall/disable/
 * epoch removal, existing-report selection and safe export projection.
 */
class PackSupportSnapshotTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private val folderCounter = AtomicInteger()
    private lateinit var manager: DefaultPackManager
    private lateinit var registry: PackRegistry
    private lateinit var provider: FakeRuntimeProvider

    @Before
    fun setUp() {
        PackSupportSnapshotPublisher.clear()
        provider = FakeRuntimeProvider()
        createManager(provider)
    }

    @After
    fun tearDown() {
        runCatching { manager.close() }
        runCatching { registry.close() }
        PackSupportSnapshotPublisher.clear()
    }

    private fun createManager(
        provider: FakeRuntimeProvider,
        executionPolicy: io.legado.pack.api.PackExecutionPolicy =
            io.legado.pack.api.PackExecutionPolicy(),
    ) {
        if (::manager.isInitialized) {
            runCatching { manager.close() }
            runCatching { registry.close() }
        }
        val root = temp.newFolder("packs-${folderCounter.incrementAndGet()}")
        registry = PackRegistry()
        manager = DefaultPackManager(
            environment = FakeEnvironment(root, mapOf(ComponentKind.JS to provider)),
            registry = registry,
            executionPolicy = executionPolicy,
        )
    }

    // ------------------------------------------------------------- C1 lifecycle

    @Test
    fun installedButNeverInvokedPackIsNotActive() = runBlocking {
        PackFixtures.install(manager, PackFixtures.userscript())
        assertEquals(0, provider.loadCount.get())
        assertTrue(
            "import alone must not create an active event",
            PackSupportSnapshotPublisher.current()?.entries.isNullOrEmpty(),
        )
    }

    @Test
    fun realCallIsActiveThenCompleted() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blockingProvider = FakeRuntimeProvider(
            loader = { ref, component, _, _ ->
                FakeInstance(ref, component.id, invoker = { _, arg, _ ->
                    started.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    arg
                })
            },
        )
        createManager(blockingProvider)
        val id = PackId.require("active-pack")
        PackFixtures.install(
            manager,
            PackFixtures.userscript(id = id.value, commands = listOf("hello")),
        )

        var result: PackResult? = null
        val thread = Thread {
            result = manager.invokeBlocking(id, "hello", "{}", PackCaller.Host)
        }
        thread.start()
        assertTrue("call should reach the worker", started.await(5, TimeUnit.SECONDS))
        val active = awaitSnapshot { snapshot ->
            snapshot?.entries?.firstOrNull()?.state == PackSupportState.ACTIVE
        }
        val activeEntry = active?.entries?.single()
        assertEquals(id.value, activeEntry?.packId)
        assertEquals(PackSupportEventType.CALL, activeEntry?.lastEventType)
        assertTrue("active entry must carry a positive wall clock", (activeEntry?.lastEventTimeMillis ?: 0L) > 0L)

        release.countDown()
        thread.join(5_000)
        assertFalse(result!!.isError)
        val completed = awaitSnapshot { snapshot ->
            snapshot?.entries?.singleOrNull()?.state == PackSupportState.COMPLETED
        }
        assertEquals(PackSupportState.COMPLETED, completed?.entries?.single()?.state)
        assertEquals(1, blockingProvider.loadCount.get())
    }

    @Test
    fun failedCallIsReportedAsFailed() = runBlocking {
        val failingProvider = FakeRuntimeProvider(
            loader = { ref, component, _, _ ->
                FakeInstance(ref, component.id, invoker = { _, _, _ ->
                    throw PackException(
                        PackDiagnostic(PackErrorCode.INTERNAL, "expected failure"),
                    )
                })
            },
        )
        createManager(failingProvider)
        val id = PackId.require("failed-pack")
        PackFixtures.install(
            manager,
            PackFixtures.userscript(id = id.value, commands = listOf("hello")),
        )
        val result = manager.invokeBlocking(id, "hello", "{}", PackCaller.Host)
        assertTrue(result.isError)
        val snapshot = awaitSnapshot { it?.entries?.singleOrNull()?.state == PackSupportState.FAILED }
        assertEquals(PackSupportState.FAILED, snapshot?.entries?.single()?.state)
    }

    @Test
    fun concurrentCallsKeepThePackActiveUntilBothComplete() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blockingProvider = FakeRuntimeProvider(
            loader = { ref, component, _, _ ->
                FakeInstance(ref, component.id, invoker = { _, arg, _ ->
                    started.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    arg
                })
            },
        )
        createManager(
            blockingProvider,
            io.legado.pack.api.PackExecutionPolicy(queueCapacity = 4),
        )
        val id = PackId.require("concurrent-pack")
        PackFixtures.install(
            manager,
            PackFixtures.userscript(id = id.value, commands = listOf("hello")),
        )
        val results = arrayOfNulls<PackResult>(2)
        val threads = (0..1).map { index ->
            Thread {
                results[index] = manager.invokeBlocking(id, "hello", "{}", PackCaller.Host)
            }.also { it.start() }
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        Thread.sleep(100)
        assertEquals(
            PackSupportState.ACTIVE,
            PackSupportSnapshotPublisher.current()?.entries?.singleOrNull()?.state,
        )
        release.countDown()
        threads.forEach { it.join(5_000) }
        assertTrue(results.all { it != null && !it.isError })
        assertEquals(
            PackSupportState.COMPLETED,
            PackSupportSnapshotPublisher.current()?.entries?.singleOrNull()?.state,
        )
    }

    @Test
    fun selfTestUsesSelfTestEventTypeWithoutExecutingImplicitly() = runBlocking {
        val id = PackId.require("selftest-pack")
        PackFixtures.install(
            manager,
            PackFixtures.userscript(
                id = id.value,
                capabilities = listOf("SELF_TEST"),
                commands = listOf("hello"),
                selfTests = listOf("smoke hello 1000"),
            ),
        )
        assertEquals(0, provider.loadCount.get())
        val report = manager.selfTest(id)
        assertTrue(report.passed)
        val entry = PackSupportSnapshotPublisher.current()?.entries?.singleOrNull()
        assertEquals(PackSupportEventType.SELF_TEST, entry?.lastEventType)
        assertEquals(PackSupportState.COMPLETED, entry?.state)
    }

    @Test
    fun scheduledTaskHintLabelsTheAdmissionAsTask() = runBlocking {
        val id = PackId.require("task-pack")
        PackFixtures.install(
            manager,
            PackFixtures.userscript(id = id.value, commands = listOf("hello")),
        )
        val result = PackScheduledTaskContext.asScheduledTask {
            manager.invokeBlocking(id, "hello", "{}", PackCaller.Host)
        }
        assertFalse(result.isError)
        val entry = PackSupportSnapshotPublisher.current()?.entries?.singleOrNull()
        assertEquals(PackSupportEventType.TASK, entry?.lastEventType)
        // The hint is thread-local and must not leak to later calls.
        assertFalse(PackScheduledTaskContext.isScheduledTask())
    }

    @Test
    fun disableUninstallAndRevisionChangeRemoveTheEntry() = runBlocking {
        val id = PackId.require("lifecycle-pack")
        PackFixtures.install(
            manager,
            PackFixtures.userscript(id = id.value, commands = listOf("hello")),
        )
        manager.invokeBlocking(id, "hello", "{}", PackCaller.Host)
        assertEquals(1, PackSupportSnapshotPublisher.current()?.entries?.size)

        assertFalse(manager.setEnabled(id, false).isError)
        assertTrue(PackSupportSnapshotPublisher.current()?.entries.isNullOrEmpty())

        assertFalse(manager.setEnabled(id, true).isError)
        manager.invokeBlocking(id, "hello", "{}", PackCaller.Host)
        assertEquals(1, PackSupportSnapshotPublisher.current()?.entries?.size)

        // A new revision/epoch replaces the identity and must drop the old one.
        PackFixtures.install(
            manager,
            PackFixtures.userscript(
                id = id.value,
                versionCode = 2,
                commands = listOf("hello"),
                body = "globalThis.__packExports = { hello: function (arg) { return arg; } };\n// v2",
            ),
        )
        assertTrue(PackSupportSnapshotPublisher.current()?.entries.isNullOrEmpty())

        manager.invokeBlocking(id, "hello", "{}", PackCaller.Host)
        assertEquals(1, PackSupportSnapshotPublisher.current()?.entries?.size)
        val uninstall = manager.uninstall(id)
        assertTrue(uninstall.clean)
        assertTrue(PackSupportSnapshotPublisher.current()?.entries.isNullOrEmpty())
    }

    // ------------------------------------------------------------ tracker bounds

    @Test
    fun trackerKeepsOnlyTheMostRecent32Entries() {
        val clock = AtomicInteger(1)
        val tracker = PackSupportActivityTracker(clock = { clock.getAndIncrement().toLong() })
        val ref = TestPacks.ref("bound-pack")
        repeat(40) { index ->
            tracker.onAdmission(
                PackId.require("bound-$index"),
                ref.copy(id = PackId.require("bound-$index")),
                PackSupportEventType.CALL,
            )
        }
        val entries = tracker.current().entries
        assertEquals(PackSupportSnapshot.MAX_ENTRIES, entries.size)
        assertEquals("bound-39", entries.first().packId)
        assertEquals("bound-8", entries.last().packId)
        assertFalse(entries.any { it.packId == "bound-0" })
    }

    @Test
    fun staleCompletionAfterRemovalDoesNotResurrectTheEntry() {
        val tracker = PackSupportActivityTracker()
        val id = PackId.require("stale-pack")
        val ref = TestPacks.ref(id.value)
        tracker.onAdmission(id, ref, PackSupportEventType.CALL)
        tracker.onRemoved(id)
        tracker.onCompletion(id, ref, succeeded = true)
        assertNull(tracker.current().entries.singleOrNull())
    }

    @Test
    fun lastInFlightCompletionWinsState() {
        val tracker = PackSupportActivityTracker()
        val id = PackId.require("double-pack")
        val ref = TestPacks.ref(id.value)
        tracker.onAdmission(id, ref, PackSupportEventType.CALL)
        tracker.onAdmission(id, ref, PackSupportEventType.CALL)
        tracker.onCompletion(id, ref, succeeded = true)
        assertEquals(PackSupportState.ACTIVE, tracker.current().entries.single().state)
        tracker.onCompletion(id, ref, succeeded = false)
        assertEquals(PackSupportState.FAILED, tracker.current().entries.single().state)
    }

    @Test
    fun staleCompletionOfThePreviousIdentityCannotConsumeTheNewInFlightCount() {
        val tracker = PackSupportActivityTracker()
        val id = PackId.require("epoch-pack")
        val oldRef = TestPacks.ref(id.value, epoch = 1)
        val newRef = TestPacks.ref(id.value, epoch = 2)

        // Old identity admission, then the removal that replaces it, then two
        // admissions of the new identity.
        tracker.onAdmission(id, oldRef, PackSupportEventType.CALL)
        tracker.onRemoved(id)
        tracker.onAdmission(id, newRef, PackSupportEventType.CALL)
        tracker.onAdmission(id, newRef, PackSupportEventType.CALL)

        // The old completion must not decrement the new identity's count.
        tracker.onCompletion(id, oldRef, succeeded = true)
        assertEquals(PackSupportState.ACTIVE, tracker.current().entries.single().state)

        // The first new completion leaves one call in flight: still ACTIVE.
        tracker.onCompletion(id, newRef, succeeded = true)
        assertEquals(PackSupportState.ACTIVE, tracker.current().entries.single().state)

        // Only the last new completion may publish the terminal state.
        tracker.onCompletion(id, newRef, succeeded = true)
        assertEquals(PackSupportState.COMPLETED, tracker.current().entries.single().state)
    }

    @Test
    fun staleCompletionWithoutAdmissionIsIgnoredAndDoesNotRelabelTheEntry() {
        val tracker = PackSupportActivityTracker()
        val id = PackId.require("no-admission-pack")
        val ref = TestPacks.ref(id.value)
        tracker.onAdmission(id, ref, PackSupportEventType.CALL)
        val otherRef = ref.copy(epoch = ref.epoch + 1)
        tracker.onCompletion(id, otherRef, succeeded = true)
        assertEquals(PackSupportState.ACTIVE, tracker.current().entries.single().state)
        tracker.onCompletion(id, ref, succeeded = true)
        assertEquals(PackSupportState.COMPLETED, tracker.current().entries.single().state)
    }

    @Test
    fun snapshotWireStaysWithinPerEntryAndTotalBounds() {
        val longId = "a".repeat(64)
        val revision = "b".repeat(64)
        val entries = (0 until PackSupportSnapshot.MAX_ENTRIES).map {
            PackSupportEntry(
                packId = longId,
                revision = revision,
                epoch = Long.MAX_VALUE,
                state = PackSupportState.COMPLETED,
                lastEventType = PackSupportEventType.SELF_TEST,
                lastEventTimeMillis = Long.MAX_VALUE,
            )
        }
        val snapshot = PackSupportSnapshot(entries, generatedAtEpochMillis = Long.MAX_VALUE)
        entries.forEach { entry ->
            assertTrue(entry.wireBytes() <= PackSupportEntry.MAX_ENTRY_BYTES)
        }
        assertTrue(snapshot.serializedBytes() <= PackSupportSnapshot.MAX_TOTAL_BYTES)
        assertEquals(PackSupportSnapshot.MAX_ENTRIES, snapshot.renderLines().size)
    }

    @Test
    fun publisherOnlyExposesTheLastPublishedSnapshot() {
        assertNull(PackSupportSnapshotPublisher.current())
        val snapshot = PackSupportSnapshot(emptyList(), generatedAtEpochMillis = 7L)
        PackSupportSnapshotPublisher.publish(snapshot)
        assertEquals(snapshot, PackSupportSnapshotPublisher.current())
        assertEquals(7L, PackSupportSnapshotPublisher.current()?.generatedAtEpochMillis)
        PackSupportSnapshotPublisher.clear()
        assertNull(PackSupportSnapshotPublisher.current())
    }

    // -------------------------------------------------------- report selection

    private fun report(runId: String, finishedAt: Long, message: String? = null): SelfTestReport =
        SelfTestReport(
            runId = runId,
            packRef = TestPacks.ref("report-pack", epoch = 3),
            startedAtEpochMs = finishedAt - 10,
            finishedAtEpochMs = finishedAt,
            cases = listOf(
                SelfTestCaseResult("case-a", SelfTestStatus.PASS, message = message, elapsedMs = 3),
            ),
        )

    @Test
    fun latestReportPrefersThePointerThenFinishedAt() {
        val pointer = report("run-pointer", finishedAt = 100)
        val newerFile = report("run-newer", finishedAt = 200)
        val selected = SelfTestReportProjector.selectLatest(pointer, listOf(newerFile, pointer))
        assertEquals("run-pointer", selected?.runId)

        val noPointer = SelfTestReportProjector.selectLatest(null, listOf(pointer, newerFile))
        assertEquals("run-newer", noPointer?.runId)

        val sameTimeA = report("run-a", finishedAt = 300)
        val sameTimeB = report("run-b", finishedAt = 300)
        assertEquals(
            "run-b",
            SelfTestReportProjector.selectLatest(null, listOf(sameTimeA, sameTimeB))?.runId,
        )
    }

    @Test
    fun projectedReportKeepsWhitelistAndRedactsFreeText() {
        val sentinel = "BATCH6-SENTINEL-REPORT-9f2c"
        val report = SelfTestReport(
            runId = "run-safe-1",
            packRef = TestPacks.ref("safe-report", epoch = 4),
            startedAtEpochMs = 100,
            finishedAtEpochMs = 200,
            cases = listOf(
                SelfTestCaseResult(
                    name = "case-safe",
                    status = SelfTestStatus.PASS,
                    message = "Authorization: Bearer $sentinel",
                    dataJson = """{"token":"$sentinel","visible":"ok","nested":{"password":"$sentinel"}}""",
                    elapsedMs = 5,
                ),
            ),
            metrics = PackMetrics(
                elapsedMs = 5,
                workerCpuMs = 2,
                networkBytesIn = 7,
                networkBytesOut = 8,
                logBytes = 9,
                notes = listOf("note token=$sentinel"),
            ),
            diagnostics = listOf(
                PackDiagnostic(
                    code = PackErrorCode.PERMISSION_DENIED,
                    message = "denied Bearer $sentinel",
                    path = "https://user:pass@example.invalid/path?secret=$sentinel",
                    details = mapOf(
                        "Authorization" to "Bearer $sentinel",
                        "visible" to "ok",
                    ),
                ),
            ),
        )
        val json = SelfTestReportProjector.project(report)
        assertFalse("free-text secret must not leak", json.contains(sentinel))
        assertTrue(json.contains("\"runId\":\"run-safe-1\""))
        assertTrue(json.contains("\"status\":\"failed\""))
        assertTrue(json.contains("\"kind\":\"self_test\""))
        assertTrue(json.contains("\"elapsedMs\":5"))
        assertTrue(json.contains("\"visible\":\"ok\""))
        assertTrue(json.contains("https://example.invalid"))
        assertTrue("reported diagnostics stay visible", json.contains("PERMISSION_DENIED"))
        assertTrue(json.toByteArray(Charsets.UTF_8).size <= SelfTestReportProjector.MAX_PROJECTED_BYTES)
    }

    @Test
    fun projectedReportAppliesNestedJsonKeyOmissionToEveryFreeTextField() {
        val sentinel = "B6_SYNTHETIC_JSON_SENTINEL"
        val report = SelfTestReport(
            runId = "run-json-fields",
            packRef = TestPacks.ref("json-report", epoch = 2),
            startedAtEpochMs = 10,
            finishedAtEpochMs = 20,
            cases = listOf(
                SelfTestCaseResult(
                    name = """{"apiKey":"$sentinel","name-marker":"visible-name"}""",
                    status = SelfTestStatus.PASS,
                    message = """{"token":"$sentinel","safe":"marker"}""",
                    dataJson = """{"password":"$sentinel","nested":{"cookie":"$sentinel","data-marker":"ok"}}""",
                    elapsedMs = 1,
                ),
                SelfTestCaseResult(
                    name = "case-embedded-json",
                    status = SelfTestStatus.PASS,
                    message = """failed with {"credential":"$sentinel","inline-marker":"ok"} and tail""",
                    elapsedMs = 1,
                ),
            ),
            metrics = PackMetrics(
                elapsedMs = 1,
                notes = listOf("""{"secret":"$sentinel","note-marker":"ok"}"""),
            ),
            diagnostics = listOf(
                PackDiagnostic(
                    code = PackErrorCode.INTERNAL,
                    message = """{"cookie":"$sentinel","diag-marker":"ok"}""",
                    path = """{"credential":"$sentinel","path-marker":"ok"}""",
                ),
            ),
        )
        val json = SelfTestReportProjector.project(report)
        assertFalse("JSON sentinel must not leak from any free-text field", json.contains(sentinel))
        assertFalse(json.contains("\"token\""))
        assertFalse(json.contains("\"apiKey\""))
        assertFalse(json.contains("\"password\""))
        assertFalse(json.contains("\"cookie\""))
        assertFalse(json.contains("\"credential\""))
        assertFalse(json.contains("\"secret\""))
        assertTrue(json.contains("marker"))
        assertTrue(json.contains("visible-name"))
        assertTrue(json.contains("inline-marker"))
        assertTrue(json.contains("note-marker"))
        assertTrue(json.contains("diag-marker"))
        assertTrue(json.contains("path-marker"))
        assertTrue(json.toByteArray(Charsets.UTF_8).size <= SelfTestReportProjector.MAX_PROJECTED_BYTES)
    }

    @Test
    fun projectedReportAppliesRedactionToJsonEncodedStringValues() {
        val sentinel = "B6_R1_RECHECK_ENCODED_SYNTHETIC"
        // A legal free-text field: the sensitive pair sits one JSON string
        // encoding deeper (JSON.stringify payload under a non-sensitive key).
        val encodedField =
            """{"payload":"{\"token\":\"$sentinel\",\"safe\":\"inner-marker\"}","safe":"outer-marker"}"""
        val quotedEncodedField =
            PackJsonText.quote("""{"token":"$sentinel","data-json-marker":"kept"}""")
        val report = SelfTestReport(
            runId = "run-encoded-fields",
            packRef = TestPacks.ref("encoded-report", epoch = 3),
            startedAtEpochMs = 1,
            finishedAtEpochMs = 2,
            cases = listOf(
                SelfTestCaseResult(
                    name = encodedField,
                    status = SelfTestStatus.PASS,
                    message = encodedField,
                    dataJson = quotedEncodedField,
                    elapsedMs = 1,
                ),
            ),
            metrics = PackMetrics(
                elapsedMs = 1,
                notes = listOf(encodedField),
            ),
            diagnostics = listOf(
                PackDiagnostic(
                    code = PackErrorCode.INTERNAL,
                    message = encodedField,
                    path = encodedField,
                    details = mapOf(
                        "visible" to encodedField,
                        "token" to sentinel,
                    ),
                ),
            ),
        )
        val json = SelfTestReportProjector.project(report)
        assertFalse("encoded JSON sentinel must not leak from any field", json.contains(sentinel))
        assertFalse(json.contains("\"token\""))
        assertTrue(json.contains("inner-marker"))
        assertTrue(json.contains("outer-marker"))
        // The JSON-string-literal dataJson was decoded and sanitized, not
        // silently omitted as unparsable content.
        assertTrue(json.contains("data-json-marker"))
        assertTrue(json.contains("\"runId\":\"run-encoded-fields\""))
    }

    @Test
    fun encodedJsonStringValuesAreSanitizedWithABoundedDecodingDepth() {
        val sentinel = "B6_R1_RECHECK_ENCODED_SYNTHETIC"
        val inner = """{"token":"$sentinel","safe":"inner-marker"}"""
        val encodedOnce =
            """{"payload":"{\"token\":\"$sentinel\",\"safe\":\"inner-marker\"}","safe":"outer-marker"}"""
        val direct = PackDiagnosticsRedaction.redactJsonText(encodedOnce)
        assertTrue(direct != null)
        assertFalse(direct!!.contains(sentinel))
        assertTrue(direct.contains("inner-marker"))
        assertTrue(direct.contains("outer-marker"))

        // A JSON string literal wrapping another JSON document is decoded and
        // sanitized instead of being copied through with escaped quotes.
        val quoted = PackDiagnosticsRedaction.redactJsonOrText(PackJsonText.quote(inner))
        assertTrue(quoted != null)
        assertFalse(quoted!!.contains(sentinel))
        assertTrue(quoted.contains("inner-marker"))

        // Nesting deeper than the bound must stop at the bound and omit the
        // structured value conservatively instead of recursing without bound.
        var nested = inner
        repeat(8) { nested = """{"payload":${PackJsonText.quote(nested)}}""" }
        val bounded = PackDiagnosticsRedaction.redactJsonText(nested)
        assertTrue(bounded != null)
        assertFalse(bounded!!.contains(sentinel))
        assertTrue(
            bounded.toByteArray(Charsets.UTF_8).size <= PackDiagnosticsRedaction.MAX_FIELD_BYTES,
        )
    }

    @Test
    fun oversizedReportProjectionFallsBackToTheIdentifyingHeader() {
        val big = "x".repeat(10_000)
        val report = SelfTestReport(
            runId = "run-big-1",
            packRef = TestPacks.ref("big-report"),
            startedAtEpochMs = 1,
            finishedAtEpochMs = 2,
            cases = (0 until 40).map {
                SelfTestCaseResult("case-$it", SelfTestStatus.PASS, dataJson = "\"$big\"")
            },
        )
        val json = SelfTestReportProjector.project(report)
        assertTrue(json.contains("\"runId\":\"run-big-1\""))
        assertFalse("oversized detail is omitted conservatively", json.contains("case-0"))
        assertTrue(json.toByteArray(Charsets.UTF_8).size <= SelfTestReportProjector.MAX_PROJECTED_BYTES)
    }

    // ------------------------------------------------------------- redaction

    @Test
    fun textRedactionCoversHeadersPemUrlsAndSecretAssignments() {
        val sentinel = "BATCH6-SENTINEL-TEXT-77aa"
        val text = buildString {
            appendLine("Authorization: Bearer $sentinel")
            appendLine("Cookie: sid=$sentinel")
            appendLine("secret=$sentinel")
            appendLine("https://user:pass@example.invalid/path?token=$sentinel#frag")
            appendLine("-----BEGIN RSA PRIVATE KEY-----")
            appendLine(sentinel)
            appendLine("-----END RSA PRIVATE KEY-----")
            appendLine("visible-line")
        }
        val redacted = PackDiagnosticsRedaction.redactText(text)
        assertFalse(redacted.contains(sentinel))
        assertTrue(redacted.contains("[redacted-pem]"))
        assertTrue(redacted.contains("https://example.invalid"))
        assertTrue(redacted.contains("visible-line"))
    }

    @Test
    fun nestedJsonSecretKeysAreOmittedInsteadOfMasked() {
        val sentinel = "BATCH6-SENTINEL-JSON-31dc"
        val json = """{"apiKey":"$sentinel","cookie":"$sentinel","nested":{"refreshToken":"$sentinel","ok":"visible"}}"""
        val sanitized = PackDiagnosticsRedaction.redactJsonText(json)
        assertTrue(sanitized != null)
        assertFalse(sanitized!!.contains(sentinel))
        assertFalse(sanitized.contains("apiKey"))
        assertFalse(sanitized.contains("cookie"))
        assertTrue(sanitized.contains("\"ok\":\"visible\""))
    }

    @Test
    fun unparsableJsonIsOmittedConservatively() {
        assertNull(PackDiagnosticsRedaction.redactJsonText("{not json"))
        assertNull(PackDiagnosticsRedaction.redactJsonOrText("{\"apiKey\": $"))
        assertEquals(
            "plain visible",
            PackDiagnosticsRedaction.redactJsonOrText("plain visible"),
        )
    }

    @Test
    fun freeTextFieldTruncationIsBoundedInUtf8Bytes() {
        // 3-byte code points: 2000 characters are 6000 UTF-8 bytes, so a
        // 4096-character cap would violate the C3 "≤4KB per field" bound.
        val wideText = "密".repeat(2_000)
        val truncated = PackDiagnosticsRedaction.redactField(wideText)
        assertTrue(
            truncated.toByteArray(Charsets.UTF_8).size <=
                PackDiagnosticsRedaction.MAX_FIELD_BYTES,
        )
        assertFalse("truncation must not split a UTF-8 sequence", truncated.contains('\uFFFD'))
        assertTrue(truncated.isNotEmpty())
    }

    // -------------------------------------------------------------- helpers

    private fun awaitSnapshot(
        timeoutMs: Long = 5_000,
        predicate: (PackSupportSnapshot?) -> Boolean,
    ): PackSupportSnapshot? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val snapshot = PackSupportSnapshotPublisher.current()
            if (predicate(snapshot)) return snapshot
            Thread.sleep(10)
        }
        return PackSupportSnapshotPublisher.current()
    }
}
