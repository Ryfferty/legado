package io.legado.app.web.mcp

import io.legado.app.help.http.httpHostFromUrl
import io.legado.pack.api.DiagnosticEvent
import io.legado.pack.api.PackId
import io.legado.pack.api.PackLogLevel
import io.legado.pack.api.PackRef
import io.legado.pack.api.RevisionId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class McpLocalLogsTest {

    @Rule
    @JvmField
    val temp = TemporaryFolder()

    private val stackFrames = "at io.legado.app.Foo.bar(Foo.kt:12)\n" +
        "  at com.example.PasswordManager.reset(PasswordManager.java:12)"

    private fun assertRedactedWithoutLeak(label: String, input: String, vararg sentinels: String): String {
        val out = McpDiagnosticRedaction.redactText(input)
        sentinels.forEach { sentinel ->
            assertFalse("$label leaked $sentinel in <$out>", out.contains(sentinel))
        }
        return out
    }

    private fun assertWithStackFrames(
        label: String,
        cases: List<String>,
        sentinels: List<String>,
    ) {
        val out = McpDiagnosticRedaction.redactText(cases.joinToString("\n") + "\n" + stackFrames)
        sentinels.forEach { sentinel ->
            assertFalse("$label leaked $sentinel in <$out>", out.contains(sentinel))
        }
        assertTrue("$label lost stack frames: <$out>", out.endsWith(stackFrames))
    }

    @Test
    fun redactionCoversCompositeCamelCaseKeysQuotedValuesIpv6EscapedUrlsUnclosedPemAndUnicodePaths() {
        val cases = listOf(
            "login_token=SECRET1",
            "{\"user_token\":\"SECRET2\"}",
            "apiToken=SECRET3",
            "password=p@ss w0rd SECRET5",
            "password=\"p@ss w0rd SECRET6\"",
            "{\"token\": \"abc SECRET60\"}",
            "密码=SECRET7",
            "密码：SECRET58",
            "GET https://[::1]:8080/private/path?x=SECRET44",
            "https:\\/\\/h\\/p?SECRET53",
            "/storage/emulated/0/Download/斗破苍穹.txt",
            "sessionid=SECRET67",
            "sign=SECRET37",
            "X-Api-Key: SECRET17",
        )
        cases.forEach { input ->
            val redacted = McpDiagnosticRedaction.redactText(input)
            val sentinel = Regex("SECRET\\d+|斗破苍穹|w0rd").find(input)!!.value
            assertFalse("leaked $sentinel from '$input' in '$redacted'", redacted.contains(sentinel))
        }
        assertEquals(
            "password=[redacted]",
            McpDiagnosticRedaction.redactText("password=p@ss w0rd SECRET5"),
        )
        assertEquals(
            "password=\"[redacted]\"",
            McpDiagnosticRedaction.redactText("password=\"p@ss w0rd SECRET6\""),
        )
        assertEquals(
            "{\"user_token\":\"[redacted]\"}",
            McpDiagnosticRedaction.redactText("{\"user_token\":\"SECRET2\"}"),
        )
        assertEquals(
            "apiToken=[redacted]",
            McpDiagnosticRedaction.redactText("apiToken=SECRET3"),
        )
        assertEquals(
            "{\"token\": \"[redacted]\"}",
            McpDiagnosticRedaction.redactText("{\"token\": \"abc SECRET60\"}"),
        )
        assertEquals("密码=[redacted]", McpDiagnosticRedaction.redactText("密码=SECRET7"))
        assertEquals("密码：[redacted]", McpDiagnosticRedaction.redactText("密码：SECRET58"))
        assertEquals(
            "GET https://[::1]:8080",
            McpDiagnosticRedaction.redactText("GET https://[::1]:8080/private/path?x=SECRET44"),
        )
        assertEquals(
            "https://h",
            McpDiagnosticRedaction.redactText("https:\\/\\/h\\/p?SECRET53"),
        )
        assertEquals(
            "[redacted-path]",
            McpDiagnosticRedaction.redactText("/storage/emulated/0/Download/斗破苍穹.txt"),
        )

        // Truncated PEM block (BEGIN without END): body is redacted while the
        // following stack frame stays readable.
        val truncatedPem = "before\n" +
            "-----BEGIN RSA PRIVATE KEY-----\n" +
            "MIIEowIBAAKCAQEASECRETPEM\n" +
            "Q2VjcmV0\n" +
            "at io.legado.app.Foo.bar(Foo.kt:12)"
        val pemRedacted = McpDiagnosticRedaction.redactText(truncatedPem)
        assertFalse(pemRedacted.contains("SECRETPEM"))
        assertFalse(pemRedacted.contains("Q2VjcmV0"))
        assertTrue(pemRedacted.contains("[redacted-pem]"))
        assertTrue(pemRedacted.contains("at io.legado.app.Foo.bar(Foo.kt:12)"))
        assertTrue(pemRedacted.contains("before"))

        // Stack frames (including class names containing sensitive words) are preserved.
        val frames = "at io.legado.app.Foo.bar(Foo.kt:12)\n" +
            "  at com.example.PasswordManager.reset(PasswordManager.java:12)"
        assertEquals(frames, McpDiagnosticRedaction.redactText(frames))
    }

    @Test
    fun redactionVariantsNeverLeakThroughAppLogsCrashReaderEventsAndPackEvents() = runBlocking {
        val payload = listOf(
            "login_token=SECRET1",
            "{\"user_token\":\"SECRET2\"}",
            "apiToken=SECRET3",
            "password=p@ss w0rd SECRET5",
            "{\"token\": \"abc SECRET60\"}",
            "密码：SECRET58",
            "GET https://[::1]:8080/private/path?x=SECRET44",
            "https:\\/\\/h\\/p?SECRET53",
            "/storage/emulated/0/Download/斗破苍穹.txt",
            "-----BEGIN RSA PRIVATE KEY----- MIIEowSECRETPEM",
        ).joinToString(" ")
        val sentinels = listOf(
            "SECRET1", "SECRET2", "SECRET3", "w0rd", "SECRET5",
            "SECRET60", "SECRET58", "SECRET44", "SECRET53", "斗破苍穹", "SECRETPEM",
        )
        fun assertNoLeaks(label: String, text: String) {
            sentinels.forEach { sentinel ->
                assertFalse("$label leaked $sentinel in $text", text.contains(sentinel))
            }
        }

        // get_app_logs path (message + stack)
        val logsSource = McpDiagnosticsSource(
            processEpoch = "ep-redact",
            wallClock = { 1L },
            appLogsProvider = {
                listOf(
                    McpRawLogEntry(
                        atEpochMs = 10L,
                        message = "app log $payload",
                        errorType = "java.lang.Boom",
                        stack = "java.lang.Boom: $payload\n  at io.legado.app.Foo.bar(Foo.kt:12)",
                    ),
                )
            },
        )
        val logsResult = McpDiagnosticsTools(logsSource).getAppLogs()
        val logEntry = logsResult.dataJson()["entries"]!!.jsonArray[0].jsonObject
        val logMessage = logEntry["message"]!!.jsonPrimitive.content
        val logStack = logEntry["stack"]!!.jsonPrimitive.content
        assertNoLeaks("get_app_logs.message", logMessage)
        assertNoLeaks("get_app_logs.stack", logStack)
        assertTrue(logStack.contains("at io.legado.app.Foo.bar(Foo.kt:12)"))

        // get_crash_logs path (summary + content)
        val crashDir = temp.newFolder("redact-crash")
        val crashFile = File(crashDir, "crash-2026-01-01-00-00-00-1767225600000.log")
        crashFile.writeText("java.lang.Boom: $payload\n\tat io.legado.app.Foo.bar(Foo.kt:12)\n")
        val crashSource = McpDiagnosticsSource(
            processEpoch = "ep-redact",
            wallClock = { 2L },
            crashReader = McpCrashReader(crashDirProvider = { crashDir }),
        )
        val listed = McpDiagnosticsTools(crashSource).getCrashLogs()
        val summary = listed.dataJson()["reports"]!!.jsonArray[0].jsonObject["summary"]!!.jsonPrimitive.content
        assertNoLeaks("get_crash_logs.summary", summary)
        val read = McpDiagnosticsTools(crashSource).getCrashLogs(
            buildJsonObject { put("id", crashFile.name) },
        )
        val readReport = read.dataJson()["reports"]!!.jsonArray[0].jsonObject
        assertNoLeaks("get_crash_logs.summary.read", readReport["summary"]!!.jsonPrimitive.content)
        val content = readReport["content"]!!.jsonPrimitive.content
        assertNoLeaks("get_crash_logs.content", content)
        assertTrue(content.contains("at io.legado.app.Foo.bar(Foo.kt:12)"))

        // Event payload/summary and pack event projection paths
        val sender = RecordingSender()
        val broker = McpEventBroker(
            sender = sender,
            clock = { 5_000L },
            expireScheduler = false,
            processEpoch = "ep-redact",
        )
        try {
            assertTrue(
                broker.subscribe("s1", listOf("app_log", "crash", "pack"), null, null, 60) is McpResult.Ok,
            )
            assertTrue(broker.publishAppLog(1L, payload, null))
            assertTrue(broker.publishCrashRecorded("crash-1.log", 2L, payload))
            val packEvent = DiagnosticEvent(
                timestampEpochMs = 3L,
                level = PackLogLevel.ERROR,
                message = "pack failure $payload",
                packRef = PackRef(
                    id = PackId.require("demo.pack"),
                    revision = RevisionId.require("a".repeat(64)),
                    epoch = 2L,
                ),
                requestId = "login_token=SECRET1",
                path = "/storage/emulated/0/Download/斗破苍穹.txt",
            )
            assertTrue(broker.publishPackEvent(packEvent))
            sender.awaitCount(3, 5_000L)
            (0 until 3).forEach { index ->
                assertNoLeaks("event#$index", sender.dataAt(index).toString())
            }
        } finally {
            broker.closeAll()
        }
    }

    @Test
    fun redactionCoversJsonEscapedQuotesInKeyValuesAndNestedHeaders() {
        val cases = listOf(
            "{\\\"token\\\":\\\"R1TOKEN\\\"}" to "{\\\"token\\\":[redacted]}",
            "{\\\"password\\\":\\\"R1PASS\\\"}" to "{\\\"password\\\":[redacted]}",
            "{\\\"user_token\\\":\\\"R1USER\\\"}" to "{\\\"user_token\\\":[redacted]}",
            "{\\\"token\\\" : \\\"R1SPACED\\\"}" to "{\\\"token\\\" : [redacted]}",
            "\\\"X-Legado-Token\\\":\\\"R1LEGADO\\\"" to "\\\"X-Legado-Token\\\":[redacted]",
            "token=\\\"R1VALUE\\\"" to "token=[redacted]",
            "{\"token\":\"abc \\\"quoted\\\" R1ESCAPED\"}" to "{\"token\":\"[redacted]\"}",
        )
        cases.forEach { (input, expected) ->
            assertEquals(
                expected,
                assertRedactedWithoutLeak(
                    "R1",
                    input,
                    "R1TOKEN", "R1PASS", "R1USER", "R1SPACED", "R1LEGADO", "R1VALUE", "R1ESCAPED",
                ),
            )
        }
        val nested = "header=\\\"{\\\"Cookie\\\":\\\"sid=R1COOKIE\\\"}\\\""
        val nestedOut = assertRedactedWithoutLeak("R1-nested", nested, "R1COOKIE")
        assertTrue(nestedOut.contains("Cookie"))
        assertWithStackFrames(
            "R1-frames",
            cases.map { it.first } + nested,
            listOf("R1TOKEN", "R1PASS", "R1USER", "R1SPACED", "R1LEGADO", "R1VALUE", "R1ESCAPED", "R1COOKIE"),
        )
    }

    @Test
    fun redactionCoversDottedAndSpacedCompoundKeys() {
        val cases = listOf(
            "api.key=R2APIKEY" to "api.key=[redacted]",
            "API Key: R2APIKEY2" to "API Key: [redacted]",
            "api key = R2APIKEY3" to "api key = [redacted]",
            "private.key=R2PRIVATE" to "private.key=[redacted]",
            "secret.key=R2SECRET" to "secret.key=[redacted]",
            "access.key=R2ACCESS" to "access.key=[redacted]",
            "auth.key=R2AUTH" to "auth.key=[redacted]",
            "session.id=R2SESSION" to "session.id=[redacted]",
            "Private Key: R2PRIVATEKEY" to "Private Key: [redacted]",
            "{\"api.key\":\"R2JSON\"}" to "{\"api.key\":\"[redacted]\"}",
        )
        cases.forEach { (input, expected) ->
            assertEquals(
                expected,
                assertRedactedWithoutLeak(
                    "R2",
                    input,
                    "R2APIKEY", "R2APIKEY2", "R2APIKEY3", "R2PRIVATE", "R2SECRET",
                    "R2ACCESS", "R2AUTH", "R2SESSION", "R2PRIVATEKEY", "R2JSON",
                ),
            )
        }
        assertWithStackFrames(
            "R2-frames",
            cases.map { it.first },
            listOf(
                "R2APIKEY", "R2APIKEY2", "R2APIKEY3", "R2PRIVATE", "R2SECRET",
                "R2ACCESS", "R2AUTH", "R2SESSION", "R2PRIVATEKEY", "R2JSON",
            ),
        )
    }

    @Test
    fun redactionCoversArrayValuesAndPluralSensitiveKeyCompounds() {
        val cases = listOf(
            "{\"passwords\":[\"R3PASSWORD1\",\"R3PASSWORD2\"]}" to "{\"passwords\":[redacted]}",
            "{\"apiKeys\":[\"R3APIKEY1\",\"R3APIKEY2\"]}" to "{\"apiKeys\":[redacted]}",
            "{\"accessTokens\":[\"R3TOKEN\"]}" to "{\"accessTokens\":[redacted]}",
            "{\"refresh_tokens\":[\"R3REFRESH\"]}" to "{\"refresh_tokens\":[redacted]}",
            "{\"passwords\": [\"R3SPACED1\", \"R3SPACED2\"]}" to "{\"passwords\": [redacted]}",
            "{\"items\":[{\"token\":\"R3NESTED\"}]}" to "{\"items\":[{\"token\":\"[redacted]\"}]}",
        )
        cases.forEach { (input, expected) ->
            assertEquals(
                expected,
                assertRedactedWithoutLeak(
                    "R3",
                    input,
                    "R3PASSWORD1", "R3PASSWORD2", "R3APIKEY1", "R3APIKEY2",
                    "R3TOKEN", "R3REFRESH", "R3SPACED1", "R3SPACED2", "R3NESTED",
                ),
            )
        }
        assertWithStackFrames(
            "R3-frames",
            cases.map { it.first },
            listOf(
                "R3PASSWORD1", "R3PASSWORD2", "R3APIKEY1", "R3APIKEY2",
                "R3TOKEN", "R3REFRESH", "R3SPACED1", "R3SPACED2", "R3NESTED",
            ),
        )
    }

    @Test
    fun redactionCoversExtendedKeyVocabularyTraditionalAndMixedChineseKeys() {
        val cases = listOf(
            "app_key=R4APPKEY" to "app_key=[redacted]",
            "appkey=R4APPKEY2" to "appkey=[redacted]",
            "jwt=R4JWT" to "jwt=[redacted]",
            "pass=R4PASS" to "pass=[redacted]",
            "auth=R4AUTH" to "auth=[redacted]",
            "key=R4KEY" to "key=[redacted]",
            "sid=R4SID" to "sid=[redacted]",
            "phpsessid=R4PHPSESSID" to "phpsessid=[redacted]",
            "X-Auth: R4XAUTH" to "X-Auth: [redacted]",
            "sk_live=R4SKLIVE" to "sk_live=[redacted]",
            "sk_live_R4BAREKEY" to "[redacted]",
            "{\"app_key\":\"R4JSONAPPKEY\"}" to "{\"app_key\":\"[redacted]\"}",
            "密碼=R4TRADPWD" to "密碼=[redacted]",
            "帐号=R4TRADACCOUNT" to "帐号=[redacted]",
            "邮箱=R4EMAIL" to "邮箱=[redacted]",
            "手机号=R4PHONE" to "手机号=[redacted]",
            "login密码=R4MIXEDPWD" to "login密码=[redacted]",
        )
        cases.forEach { (input, expected) ->
            assertEquals(
                expected,
                assertRedactedWithoutLeak(
                    "R4",
                    input,
                    "R4APPKEY", "R4APPKEY2", "R4JWT", "R4PASS", "R4AUTH", "R4KEY",
                    "R4SID", "R4PHPSESSID", "R4XAUTH", "R4SKLIVE", "R4BAREKEY",
                    "R4JSONAPPKEY", "R4TRADPWD", "R4TRADACCOUNT", "R4EMAIL", "R4PHONE",
                    "R4MIXEDPWD",
                ),
            )
        }
        assertWithStackFrames(
            "R4-frames",
            cases.map { it.first },
            listOf(
                "R4APPKEY", "R4APPKEY2", "R4JWT", "R4PASS", "R4AUTH", "R4KEY",
                "R4SID", "R4PHPSESSID", "R4XAUTH", "R4SKLIVE", "R4BAREKEY",
                "R4JSONAPPKEY", "R4TRADPWD", "R4TRADACCOUNT", "R4EMAIL", "R4PHONE",
                "R4MIXEDPWD",
            ),
        )
    }

    @Test
    fun redactionCoversXmlHtmlQuoteResidueUnclosedQuotesDoubleEscapedUrlsUncPathsAndFullWidthEquals() {
        val cases = listOf(
            "<token>R5XMLTOKEN</token>" to "<token>[redacted]</token>",
            "<password>R5XMLPASS</password>" to "<password>[redacted]</password>",
            "<input type=\"password\" value=\"R5HTML1\">" to "<input type=\"password\" value=\"[redacted]\">",
            "<input type='password' value='R5HTML2'>" to "<input type='password' value='[redacted]'>",
            "<input type=password value=R5HTML3>" to "<input type=password value=[redacted]>",
            "<input token=\"R5XMLATTR\">" to "<input token=\"[redacted]\">",
            "password=\"R5ATTR\"" to "password=\"[redacted]\"",
            "password=abc\"def R5RESIDUE" to "password=[redacted]",
            "{\"token\": \"R5UNCLOSED" to "{\"token\": [redacted]",
            "token='R5UNCLOSED2" to "token=[redacted]",
            "https:\\\\/\\\\/h/p?R5URL" to "https://h",
            "\\\\server\\share\\R5UNC" to "[redacted-path]",
            "password＝R5FULLWIDTH" to "password＝[redacted]",
        )
        cases.forEach { (input, expected) ->
            assertEquals(
                expected,
                assertRedactedWithoutLeak(
                    "R5",
                    input,
                    "R5XMLTOKEN", "R5XMLPASS", "R5HTML1", "R5HTML2", "R5HTML3",
                    "R5XMLATTR", "R5ATTR", "R5RESIDUE", "R5UNCLOSED", "R5UNCLOSED2",
                    "R5URL", "R5UNC", "R5FULLWIDTH",
                ),
            )
        }
        assertWithStackFrames(
            "R5-frames",
            cases.map { it.first },
            listOf(
                "R5XMLTOKEN", "R5XMLPASS", "R5HTML1", "R5HTML2", "R5HTML3",
                "R5XMLATTR", "R5ATTR", "R5RESIDUE", "R5UNCLOSED", "R5UNCLOSED2",
                "R5URL", "R5UNC", "R5FULLWIDTH",
            ),
        )
    }

    @Test
    fun redactionSanitizesSecretsPathsAndUrlsButKeepsStackFrames() {
        val raw = listOf(
            "Authorization: Bearer topsecret-token",
            "Cookie: sid=cookie-secret",
            "GET https://alice:pass@example.com:8443/path?token=query-secret&x=1",
            "password=password-secret",
            "{\"token\":\"json-secret\",\"user\":\"alice\"}",
            "C:\\Users\\alice\\secret.txt",
            "/data/user/0/io.legado.ryz/secret",
            "file:///storage/emulated/0/secret.txt",
            "-----BEGIN PRIVATE KEY-----",
            "pem-secret-body",
            "-----END PRIVATE KEY-----",
            "at io.legado.app.Foo.bar(Foo.kt:12)",
        ).joinToString("\n")
        val redacted = McpDiagnosticRedaction.redactText(raw)
        listOf(
            "topsecret-token",
            "cookie-secret",
            "query-secret",
            "password-secret",
            "json-secret",
            "alice",
            "pass@",
            "C:\\\\Users",
            "/data/user",
            "file:///storage",
            "pem-secret-body",
        ).forEach { sentinel ->
            assertFalse("leaked $sentinel in $redacted", redacted.contains(sentinel))
        }
        assertTrue(redacted.contains("https://example.com:8443"))
        assertTrue(redacted.contains("at io.legado.app.Foo.bar(Foo.kt:12)"))
    }

    @Test
    fun truncateUtf8DoesNotSplitMultibyteSequences() {
        val (one, cutOne) = McpDiagnosticRedaction.truncateUtf8("a你b", 2)
        assertEquals("a", one)
        assertTrue(cutOne)
        val (two, cutTwo) = McpDiagnosticRedaction.truncateUtf8("你", 2)
        assertEquals("", two)
        assertTrue(cutTwo)
        val (three, cutThree) = McpDiagnosticRedaction.truncateUtf8("你", 3)
        assertEquals("你", three)
        assertFalse(cutThree)
        val (longChinese, cutLong) = McpDiagnosticRedaction.truncateUtf8("你".repeat(5000), 8_192)
        assertTrue(cutLong)
        assertTrue(longChinese.toByteArray(Charsets.UTF_8).size <= 8_192)
        assertFalse(longChinese.contains('\uFFFD'))
        assertTrue(longChinese.all { it == '你' })
    }

    @Test
    fun urlAndHostHelpersNeverLeakQueryUserinfoOrPath() {
        val safeUrl = McpDiagnosticRedaction.sanitizeUrlKeepPath(
            "https://user:pass@book.example.com/book/123?token=secret#frag",
        )
        assertEquals("https://book.example.com/book/123", safeUrl)
        assertEquals(
            "api.example.com",
            httpHostFromUrl("https://user:pass@api.example.com:8443/secret/path?token=abc#frag"),
        )
        assertEquals("unknown", httpHostFromUrl("   "))
        assertEquals("[2001:db8::1]", httpHostFromUrl("https://[2001:db8::1]:443/x"))
        assertEquals(null, McpDiagnosticRedaction.sanitizeHost("   "))
        assertEquals(
            "example.com",
            McpDiagnosticRedaction.sanitizeHost("user:pass@example.com/secret?token=1"),
        )
    }

    @Test
    fun appLogsReturnsDefensivelyRedactedEntriesInProviderOrder() = runBlocking {
        val requestedLimit = AtomicInteger(-1)
        val entries = listOf(
            McpRawLogEntry(
                atEpochMs = 300L,
                message = "token=msg-secret https://u:p@example.com/x?token=q",
                errorType = "java.lang.IllegalStateException",
                stack = "java.lang.IllegalStateException: token=stack-secret\n  at io.legado.app.Foo.bar(Foo.kt:12)",
            ),
            McpRawLogEntry(
                atEpochMs = 200L,
                message = "second normal message",
                errorType = null,
                stack = null,
            ),
            McpRawLogEntry(
                atEpochMs = 100L,
                message = "third",
                errorType = null,
                stack = null,
            ),
        )
        val source = McpDiagnosticsSource(
            wallClock = { 999L },
            appLogsProvider = { limit ->
                requestedLimit.set(limit)
                entries
            },
        )
        val result = McpDiagnosticsTools(source).getAppLogs(buildJsonObject { put("limit", 2) })
        assertEquals(2, requestedLimit.get())
        val data = result.structuredContent!!["data"]!!.jsonObject
        assertEquals(1, data["schemaVersion"]!!.jsonPrimitive.content.toInt())
        assertEquals(999L, data["capturedAtEpochMs"]!!.jsonPrimitive.content.toLong())
        assertEquals("process-memory", data["retention"]!!.jsonPrimitive.content)
        assertFalse(data["truncated"]!!.jsonPrimitive.content.toBoolean())
        val out = data["entries"]!!.jsonArray
        assertEquals(2, out.size)
        assertEquals(300L, out[0].jsonObject["atEpochMs"]!!.jsonPrimitive.content.toLong())
        assertEquals(200L, out[1].jsonObject["atEpochMs"]!!.jsonPrimitive.content.toLong())
        val first = out[0].jsonObject
        val message = first["message"]!!.jsonPrimitive.content
        val stack = first["stack"]!!.jsonPrimitive.content
        assertFalse(message.contains("msg-secret"))
        assertFalse(message.contains("q"))
        assertFalse(stack.contains("stack-secret"))
        assertTrue(stack.contains("at io.legado.app.Foo.bar(Foo.kt:12)"))
        assertEquals("java.lang.IllegalStateException", first["errorType"]!!.jsonPrimitive.content)
        assertFalse(first["truncated"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(out[1].jsonObject["errorType"] is JsonNull)
        assertTrue(out[1].jsonObject["stack"] is JsonNull)
    }

    @Test
    fun appLogsTruncatesEachMessageAndStackTo8192Utf8Bytes() {
        val source = McpDiagnosticsSource(
            wallClock = { 5L },
            appLogsProvider = {
                listOf(
                    McpRawLogEntry(
                        atEpochMs = 1L,
                        message = "你".repeat(5_000),
                        errorType = "java.lang.Boom",
                        stack = "a".repeat(9_000),
                    ),
                )
            },
        )
        val outcome = source.appLogs(limit = 50)
        val data = when (outcome) {
            is McpResult.Ok -> outcome.value
            is McpResult.Failure -> error("unexpected failure: ${outcome.failure.reason}")
        }
        val entry = data["entries"]!!.jsonArray[0].jsonObject
        val message = entry["message"]!!.jsonPrimitive.content
        val stack = entry["stack"]!!.jsonPrimitive.content
        assertTrue(message.toByteArray(Charsets.UTF_8).size <= 8_192)
        assertTrue(stack.toByteArray(Charsets.UTF_8).size <= 8_192)
        assertFalse(message.contains('\uFFFD'))
        assertTrue(message.all { it == '你' })
        assertTrue(entry["truncated"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(data["truncated"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun appLogsEnforcesTotal256KiBBudget() {
        val entries = (0 until 40).map { index ->
            McpRawLogEntry(
                atEpochMs = index.toLong(),
                message = "x".repeat(8_192),
                errorType = null,
                stack = null,
            )
        }
        val source = McpDiagnosticsSource(
            wallClock = { 7L },
            appLogsProvider = { entries },
        )
        val outcome = source.appLogs(limit = 50)
        val data = when (outcome) {
            is McpResult.Ok -> outcome.value
            is McpResult.Failure -> error("unexpected failure: ${outcome.failure.reason}")
        }
        val out = data["entries"]!!.jsonArray
        assertEquals(32, out.size)
        val totalBytes = out.sumOf { entry ->
            entry.jsonObject["message"]!!.jsonPrimitive.content.toByteArray(Charsets.UTF_8).size
        }
        assertTrue(totalBytes <= 256 * 1024)
        assertTrue(data["truncated"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun appLogsToolRejectsInvalidLimitAndUnknownArguments() = runBlocking {
        val source = McpDiagnosticsSource(
            wallClock = { 1L },
            appLogsProvider = { emptyList() },
        )
        val tools = McpDiagnosticsTools(source)
        suspend fun invalid(args: JsonObject) {
            val result = tools.getAppLogs(args)
            assertEquals("INVALID_REQUEST", result.structuredContent!!["code"]!!.jsonPrimitive.content)
            assertTrue(result.isError == true)
            val data = result.structuredContent!!["data"]!!.jsonObject
            assertEquals(1, data["schemaVersion"]!!.jsonPrimitive.content.toInt())
            assertTrue(data["reason"]!!.jsonPrimitive.content.isNotBlank())
            assertTrue(data["guidance"] is JsonNull)
        }
        invalid(buildJsonObject { put("limit", 101) })
        invalid(buildJsonObject { put("limit", 0) })
        invalid(buildJsonObject { put("limit", "5") })
        invalid(buildJsonObject { put("unexpected", 1) })
        invalid(JsonObject(mapOf("limit" to JsonPrimitive(1.5))))
    }

    @Test
    fun appLogsProviderFailureIsReportedAsUnavailable() = runBlocking {
        val source = McpDiagnosticsSource(
            appLogsProvider = { throw IllegalStateException("logs down") },
        )
        val result = McpDiagnosticsTools(source).getAppLogs()
        assertEquals(
            "DIAGNOSTICS_UNAVAILABLE",
            result.structuredContent!!["code"]!!.jsonPrimitive.content,
        )
        assertTrue(result.isError == true)
        val data = result.structuredContent!!["data"]!!.jsonObject
        assertEquals(1, data["schemaVersion"]!!.jsonPrimitive.content.toInt())
        assertTrue(data["reason"]!!.jsonPrimitive.content.isNotBlank())
    }
}
