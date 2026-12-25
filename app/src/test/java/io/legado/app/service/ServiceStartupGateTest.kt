package io.legado.app.service

import io.legado.app.constant.PreferKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class ServiceStartupGateTest {
    @Test
    fun disabledOrAlreadyRunningDoesNotStartLaterInTheSameProcess() {
        for ((enabled, running) in listOf(false to false, false to true, true to true)) {
            val gate = ServiceStartupGate()
            gate.attempt(enabled, running, { error("unexpected start") }, { throw it })
            assertFalse(gate.pending)
            gate.attempt(true, false, { error("unexpected restart") }, { throw it })
        }
    }

    @Test
    fun consumesBeforeDispatchAndOnlyANewProcessCanStartAgain() {
        var attempts = 0
        repeat(2) {
            val gate = ServiceStartupGate()
            gate.attempt(true, false, {
                attempts++
                gate.attempt(true, false, { attempts++ }, { throw it })
            }, { throw it })
            // The service was stopped manually before returning to the app.
            gate.attempt(true, false, { attempts++ }, { throw it })
        }
        assertEquals(2, attempts)
    }

    @Test
    fun tileActionDoesNotPreventTheOtherServiceFromStarting() {
        val web = ServiceStartupGate()
        val mcp = ServiceStartupGate()
        val started = mutableListOf<String>()
        web.skip()
        web.attempt(true, false, { started.add("web") }, { throw it })
        mcp.attempt(true, false, { started.add("mcp") }, { throw it })
        assertEquals(listOf("mcp"), started)
    }

    @Test
    fun systemDenialIsReportedOnceAndDoesNotBlockTheOtherService() {
        for (denial in listOf(IllegalStateException(), SecurityException())) {
            val web = ServiceStartupGate()
            val mcp = ServiceStartupGate()
            val errors = mutableListOf<RuntimeException>()
            var starts = 0
            repeat(2) {
                web.attempt(true, false, { throw denial }, { errors.add(it) })
                mcp.attempt(true, false, { starts++ }, { throw it })
            }
            assertEquals(listOf(denial), errors)
            assertEquals(1, starts)
        }
    }

    @Test
    fun systemBackupAndTransferExcludeLocalConsentAndItsBackupCopy() {
        val xml = listOf(File("src/main/res/xml"), File("app/src/main/res/xml")).first { it.isDirectory }
        val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val backup = parser.parse(File(xml, "backup_rules.xml"))
        val transfer = parser.parse(File(xml, "data_extraction_rules.xml"))
        val scopes = listOf(
            backup.documentElement,
            transfer.getElementsByTagName("cloud-backup").item(0),
            transfer.getElementsByTagName("device-transfer").item(0)
        )
        for (scope in scopes) {
            val exclusions = scope.childNodes
            val paths = (0 until exclusions.length).map { exclusions.item(it) }
                .filter { it.nodeName == "exclude" }
                .filter { it.attributes.getNamedItem("domain").nodeValue == "sharedpref" }
                .map { it.attributes.getNamedItem("path").nodeValue }
            assertEquals(
                setOf("service_auto_start.xml", "service_auto_start.xml.bak"),
                paths.filter { it.startsWith("service_auto_start.") }.toSet()
            )
        }
    }

    // ------------------------------------------------------------------
    // fork 适配（上游同步决策 v2 D7）
    // ------------------------------------------------------------------

    @Test
    fun mcpAutoStartNeedsSwitchConsentAndEitherNoProtectionOrAConfiguredToken() {
        // 访问令牌保护开启时，必须已由用户配置令牌才自动开启 MCP。
        assertFalse(
            ServiceAutoStart.mcpAutoStartAllowed(
                switchOn = true, consent = true, tokenRequired = true, tokenConfigured = false
            )
        )
        assertTrue(
            ServiceAutoStart.mcpAutoStartAllowed(
                switchOn = true, consent = true, tokenRequired = true, tokenConfigured = true
            )
        )
        // 访问令牌保护关闭时不需要令牌。
        assertTrue(
            ServiceAutoStart.mcpAutoStartAllowed(
                switchOn = true, consent = true, tokenRequired = false, tokenConfigured = false
            )
        )
        assertTrue(
            ServiceAutoStart.mcpAutoStartAllowed(
                switchOn = true, consent = true, tokenRequired = false, tokenConfigured = true
            )
        )
        // 本机开关关闭或未同意隐私政策时一律不放行，即使令牌已配置。
        for (tokenRequired in listOf(true, false)) {
            for (tokenConfigured in listOf(true, false)) {
                assertFalse(
                    ServiceAutoStart.mcpAutoStartAllowed(
                        switchOn = false, consent = true,
                        tokenRequired = tokenRequired, tokenConfigured = tokenConfigured
                    )
                )
                assertFalse(
                    ServiceAutoStart.mcpAutoStartAllowed(
                        switchOn = true, consent = false,
                        tokenRequired = tokenRequired, tokenConfigured = tokenConfigured
                    )
                )
            }
        }
    }

    @Test
    fun autoStartSwitchesDefaultOffAndLiveOutsideRegularSettingsAndBackup() {
        val preferences = projectFile("src/main/res/xml/pref_config_other.xml").readText()
        for (key in listOf(PreferKey.webServiceAutoStart, PreferKey.mcpServiceAutoStart)) {
            val keyIndex = preferences.indexOf("android:key=\"$key\"")
            assertTrue("missing switch $key", keyIndex >= 0)
            val start = preferences.lastIndexOf(
                "<io.legado.app.lib.prefs.SwitchPreference", keyIndex
            )
            val element = preferences.substring(start, preferences.indexOf("/>", keyIndex))
            assertTrue("$key must default to off", element.contains("android:defaultValue=\"false\""))
            // 授权不写入默认配置，只保存在本机独立偏好文件。
            assertTrue("$key must not persist to the default preferences", element.contains("android:persistent=\"false\""))
        }

        val autoStart = projectFile("src/main/java/io/legado/app/service/ServiceAutoStart.kt").readText()
        assertTrue(
            autoStart.contains(
                "context.getSharedPreferences(\"service_auto_start\", Context.MODE_PRIVATE)"
            )
        )
        assertTrue(autoStart.contains("LocalConfig.privacyPolicyOk"))
        assertTrue(autoStart.contains("prefs.getBoolean(PreferKey.webServiceAutoStart, false)"))
        assertTrue(autoStart.contains("prefs.getBoolean(PreferKey.mcpServiceAutoStart, false)"))

        // 服务运行状态与自动开启授权都不随配置备份导出或恢复。
        val backupConfig = projectFile(
            "src/main/java/io/legado/app/help/storage/BackupConfig.kt"
        ).readText()
        val ignored = backupConfig.substringAfter("private val ignorePrefKeys = arrayOf(")
            .substringBefore(')')
        for (key in listOf(
            "webService",
            "mcpService",
            "webServiceAutoStart",
            "mcpServiceAutoStart"
        )) {
            assertTrue("$key must be ignored by config backup", ignored.contains("PreferKey.$key,"))
        }
    }

    @Test
    fun autoStartNeverWritesATokenAndAddsNoBootReceiver() {
        val autoStart = projectFile("src/main/java/io/legado/app/service/ServiceAutoStart.kt").readText()
        // 稳定令牌契约（I-02）：自动开启只判断令牌是否已配置，不生成、不轮换、不写入。
        assertFalse(autoStart.contains("AppConfig.jsSourceApiToken ="))
        assertFalse(autoStart.contains("AppConfig.jsSourceApiTokenRequired ="))
        for (marker in listOf(
            "ensureJsSourceApiToken",
            "onServiceStartToken",
            "regenerateJsSourceApiToken",
            "mirrorJsSourceApiToken",
            "syncTokenMirror",
            "setManualJsSourceApiToken"
        )) {
            assertFalse("forbidden token marker $marker", autoStart.contains(marker))
        }
        assertTrue(autoStart.contains("AppConfig.mcpAuthSnapshot()"))

        // 不新增开机广播（I-18 / I-05）。
        val manifest = projectFile("src/main/AndroidManifest.xml").readText()
        assertFalse(manifest.contains("android.intent.action.BOOT_COMPLETED"))
    }

    @Test
    fun onlyTheFirstForegroundActivityTriggersTheAttempt() {
        val lifecycle = projectFile(
            "src/main/java/io/legado/app/help/LifecycleHelp.kt"
        ).readText()
        val resumed = lifecycle.substringAfter("override fun onActivityResumed(activity: Activity)")
            .substringBefore("override fun onActivityStarted(activity: Activity)")
        assertTrue(resumed.contains("ServiceAutoStart.process.onForeground(activity)"))
        // 欢迎页（可能仍在展示隐私政策）不触发；正在退出或已销毁的页面也不触发。
        assertTrue(resumed.contains("activity !is WelcomeActivity"))
        assertTrue(resumed.contains("!activity.isFinishing && !activity.isDestroyed"))
        assertEquals(
            "ServiceAutoStart.onForeground must only be wired into onActivityResumed",
            1,
            Regex("ServiceAutoStart\\.process\\.onForeground\\(").findAll(lifecycle).count()
        )
    }

    private fun projectFile(relative: String): File =
        listOf(File(relative), File("app/$relative")).first { it.isFile }
}
