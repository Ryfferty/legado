package io.legado.app.ui.pack

import android.content.Context
import android.net.Uri
import io.legado.app.R
import io.legado.app.help.pack.PackDownloadInfo
import io.legado.pack.api.ComponentSpec
import io.legado.pack.api.ImportPreview
import io.legado.pack.api.PackDeviceProfile
import io.legado.pack.api.NetworkPolicy
import io.legado.pack.api.PackCapability
import io.legado.pack.api.PackDiagnostic
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackManifest
import io.legado.pack.api.PackState
import io.legado.pack.api.PackValidationReport
import io.legado.pack.api.PackValidationStatus
import io.legado.pack.api.PackValidationStep
import io.legado.pack.api.SelfTestReport
import io.legado.pack.api.SelfTestStatus
import io.legado.pack.api.UninstallReport
import java.text.DateFormat
import java.util.Date

/**
 * 扩展包界面的纯文本组装器。全部文本来自 strings_pack 资源,
 * 只呈现 PackManager 公共契约中真实存在的字段:
 * 不虚构 CPU/流量/日志量等配额数值(那需要诊断 API, 见集成说明)。
 */
object PackTextFormat {

    fun diagnosticText(context: Context, diagnostic: PackDiagnostic): String {
        return buildString {
            append('[').append(diagnostic.code.wire).append("] ")
            append(diagnostic.message)
            diagnostic.path?.let { append("\n").append(it) }
            if (diagnostic.details.isNotEmpty()) {
                append('\n')
                diagnostic.details.entries.joinTo(this, "\n") { (key, value) -> "$key=$value" }
            }
        }
    }

    fun stateText(context: Context, state: PackState): String = when (state) {
        PackState.ENABLED -> context.getString(R.string.pack_state_enabled)
        PackState.DISABLED -> context.getString(R.string.pack_state_disabled)
        PackState.NEEDS_RESTART -> context.getString(R.string.pack_state_needs_restart)
        PackState.BROKEN -> context.getString(R.string.pack_state_broken)
    }

    fun selfTestStatusText(context: Context, status: SelfTestStatus): String = when (status) {
        SelfTestStatus.PASS -> context.getString(R.string.pack_self_test_status_pass)
        SelfTestStatus.FAIL -> context.getString(R.string.pack_self_test_status_fail)
        SelfTestStatus.ERROR -> context.getString(R.string.pack_self_test_status_error)
        SelfTestStatus.TIMEOUT -> context.getString(R.string.pack_self_test_status_timeout)
        SelfTestStatus.SKIP -> context.getString(R.string.pack_self_test_status_skip)
    }

    fun timeText(epochMs: Long): String =
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM).format(Date(epochMs))

    /**
     * 导入确认对话框: manifest + 网络下载来源/原始字节摘要 + 权限摘要 +
     * 内容指纹/警告。
     *
     * [download] 非空表示内容来自受限下载器（URL/粘贴/扫码/深链）：
     * 分别展示初始与重定向后的来源主机，以及下载字节 SHA-256。它和
     * [ImportPreview.contentSha256]（`pack-content/v1` 内容树摘要）是两种
     * 不同口径，必须各自带标签展示，不能互相替代或比对。
     */
    fun importSummary(
        context: Context,
        preview: ImportPreview,
        download: PackDownloadInfo? = null,
    ): String {
        return buildString {
            append(manifestSummary(context, preview.manifest))
            if (preview.manifest.tasks.isNotEmpty()) {
                appendLine(
                    context.getString(
                        R.string.pack_tasks_import_warning,
                        preview.manifest.tasks.size,
                    ),
                )
            }
            if (download != null) {
                appendLine(
                    label(context, R.string.pack_field_source_initial, sourceHost(download.sourceUrl))
                )
                appendLine(
                    label(context, R.string.pack_field_source_final, sourceHost(download.finalUrl))
                )
                appendLine(label(context, R.string.pack_field_download_sha, download.sha256))
            }
            appendLine(label(context, R.string.pack_field_content_sha, preview.contentSha256.value))
            if (preview.warnings.isNotEmpty()) {
                appendLine(label(context, R.string.pack_field_warnings))
                preview.warnings.forEach { warning ->
                    appendLine("  ${diagnosticText(context, warning)}")
                }
            }
        }
    }

    /** 来源只展示主机（重定向前后对比）；解析失败时回退完整地址便于人工核对。 */
    private fun sourceHost(url: String): String =
        Uri.parse(url).host?.takeIf { it.isNotBlank() } ?: url

    /** 已安装包详情。 */
    fun manifestDetail(context: Context, info: PackInfo): String {
        return buildString {
            append(manifestSummary(context, info.manifest))
            appendLine(label(context, R.string.pack_field_state, stateText(context, info.state)))
            appendLine(label(context, R.string.pack_field_installed_at, timeText(info.installedAtEpochMs)))
            appendLine(label(context, R.string.pack_field_revision, info.ref.revision.value.take(16)))
        }
    }

    private fun manifestSummary(context: Context, manifest: PackManifest): String {
        return buildString {
            appendLine(label(context, R.string.pack_field_name, manifest.name))
            appendLine(label(context, R.string.pack_field_id, manifest.id.value))
            appendLine(
                label(
                    context,
                    R.string.pack_field_version,
                    context.getString(R.string.pack_version_code_s, manifest.version, manifest.versionCode),
                )
            )
            if (manifest.author.isNotBlank()) {
                appendLine(label(context, R.string.pack_field_author, manifest.author))
            }
            if (manifest.description.isNotBlank()) {
                appendLine(label(context, R.string.pack_field_description, manifest.description))
            }
            appendLine(label(context, R.string.pack_field_pack_lib, manifest.packLib.toString()))
            append(componentLines(context, manifest))
            appendLine(label(context, R.string.pack_field_capabilities, capabilitiesText(context, manifest)))
            append(networkLines(context, manifest))
            if (manifest.commands.isNotEmpty()) {
                appendLine(label(context, R.string.pack_field_commands_list))
                manifest.commands.forEach { command ->
                    val suffix = if (command.sourceExported) {
                        " " + context.getString(R.string.pack_command_source_exported)
                    } else {
                        ""
                    }
                    appendLine("  ${command.name} -> ${command.componentId}$suffix")
                }
            }
            if (manifest.mcpTools.isNotEmpty()) {
                appendLine(label(context, R.string.pack_field_tools))
                manifest.mcpTools.forEach { tool ->
                    val suffix = if (tool.isWrite) {
                        " " + context.getString(R.string.pack_tool_write_suffix)
                    } else {
                        ""
                    }
                    appendLine("  ${tool.name} -> ${tool.command}$suffix")
                }
            }
            if (manifest.apiRoutes.isNotEmpty()) {
                appendLine(label(context, R.string.pack_field_routes))
                manifest.apiRoutes.forEach { route ->
                    appendLine("  ${route.name} ${route.method} -> ${route.command}")
                }
            }
            if (manifest.selfTests.isNotEmpty()) {
                appendLine(
                    label(
                        context,
                        R.string.pack_field_self_tests,
                        manifest.selfTests.joinToString(", ") { it.name },
                    )
                )
            }
            if (manifest.ttsEngines.isNotEmpty()) {
                appendLine(
                    label(
                        context,
                        R.string.pack_field_tts_engines,
                        manifest.ttsEngines.joinToString(", ") { "${it.name} -> ${it.command}" },
                    )
                )
            }
            if (manifest.hooks.isNotEmpty()) {
                appendLine(
                    label(
                        context,
                        R.string.pack_field_hooks,
                        manifest.hooks.joinToString(", ") { "${it.name} -> ${it.command}" },
                    )
                )
            }
            if (manifest.tasks.isNotEmpty()) {
                appendLine(label(context, R.string.pack_field_tasks))
                manifest.tasks.forEach { task ->
                    appendLine("  ${task.name} ${task.cron} -> ${task.command}")
                }
            }
            // 段存在即显示（含空对象——它同样挂载只读透传面）：导入/更新确认
            // 明示 deviceProfile 声明与覆盖值，作为不入权限摘要的可见性兜底。
            val deviceProfile = manifest.deviceProfile
            if (deviceProfile != null) {
                appendLine(label(context, R.string.pack_field_device_profile))
                append(deviceProfileLines(context, deviceProfile))
            }
        }
    }

    /**
     * deviceProfile 声明细目：覆盖值逐项明示，未声明字段向本包只读透传真机
     * 值（不影响宿主/其他包）。纯展示值，不重定向真实存储。
     */
    private fun deviceProfileLines(context: Context, profile: PackDeviceProfile): String {
        return buildString {
            if (profile.isEmpty) {
                appendLine("  ${context.getString(R.string.pack_device_profile_passthrough_only)}")
                return@buildString
            }
            profile.packageName?.let { appendLine("  packageName = $it") }
            profile.filesDir?.let { appendLine("  filesDir = $it") }
            profile.dataDir?.let { appendLine("  dataDir = $it") }
            profile.properties.forEach { (key, value) ->
                appendLine("  $key = $value")
            }
            appendLine("  ${context.getString(R.string.pack_device_profile_undeclared_passthrough)}")
        }
    }

    fun permissionDiffText(context: Context, diff: PackGrantPolicy.PermissionDiff): String {
        if (!diff.changed) return ""
        return buildString {
            appendLine(context.getString(R.string.pack_permission_changed))
            addSet(this, context, R.string.pack_field_capabilities, diff.addedCapabilities, R.string.pack_permission_added)
            addSet(this, context, R.string.pack_field_capabilities, diff.removedCapabilities, R.string.pack_permission_removed)
            if (diff.networkCanonicalChanged) {
                appendLine(
                    context.getString(
                        R.string.pack_permission_network_changed,
                        context.getString(R.string.pack_field_network),
                    )
                )
            }
            addSet(this, context, R.string.pack_field_tools, diff.addedTools, R.string.pack_permission_added)
            addSet(this, context, R.string.pack_field_tools, diff.removedTools, R.string.pack_permission_removed)
            addSet(this, context, R.string.pack_field_write_tools, diff.addedWriteTools, R.string.pack_permission_added)
            addSet(this, context, R.string.pack_field_write_tools, diff.removedWriteTools, R.string.pack_permission_removed)
            addSet(this, context, R.string.pack_field_routes, diff.addedRoutes, R.string.pack_permission_added)
            addSet(this, context, R.string.pack_field_routes, diff.removedRoutes, R.string.pack_permission_removed)
            addSet(
                this,
                context,
                R.string.pack_field_commands_list,
                diff.addedSourceCommands,
                R.string.pack_permission_added,
            )
            addSet(
                this,
                context,
                R.string.pack_field_commands_list,
                diff.removedSourceCommands,
                R.string.pack_permission_removed,
            )
        }
    }

    private fun addSet(
        builder: StringBuilder,
        context: Context,
        fieldRes: Int,
        values: Set<Any>,
        formatRes: Int,
    ) {
        if (values.isEmpty()) return
        builder.appendLine(
            context.getString(formatRes, context.getString(fieldRes), values.joinToString(", "))
        )
    }

    /** 同包升级上下文行。 */
    fun upgradeLine(context: Context, existing: PackInfo, incoming: PackManifest): String {
        return context.getString(
            R.string.pack_upgrade_line,
            existing.manifest.version,
            existing.manifest.versionCode,
            incoming.version,
            incoming.versionCode,
        )
    }

    /** 仅验证报告: 逐项状态 + 每项错误码, 并说明未覆盖的运行期项目。 */
    fun validationReportText(context: Context, report: PackValidationReport): String {
        return buildString {
            report.manifest?.let { manifest -> append(manifestSummary(context, manifest)) }
            report.contentSha256?.let {
                appendLine(label(context, R.string.pack_field_content_sha, it.value))
            }
            appendLine(label(context, R.string.pack_validate_result_title))
            report.items.forEach { item ->
                appendLine(
                    context.getString(
                        R.string.pack_validate_item_line,
                        context.getString(validationStatusRes(item.status)),
                        context.getString(validationStepRes(item.step)),
                    )
                )
                item.diagnostics.forEach { diagnostic ->
                    appendLine("  ${diagnosticText(context, diagnostic)}")
                }
            }
            if (report.warnings.isNotEmpty()) {
                appendLine(label(context, R.string.pack_field_warnings))
                report.warnings.forEach { warning ->
                    appendLine("  ${diagnosticText(context, warning)}")
                }
            }
            appendLine()
            appendLine(
                context.getString(
                    if (report.passed) {
                        R.string.pack_validate_summary_pass
                    } else {
                        R.string.pack_validate_summary_fail
                    },
                )
            )
            appendLine(context.getString(R.string.pack_validate_not_covered))
        }
    }

    private fun validationStatusRes(status: PackValidationStatus): Int = when (status) {
        PackValidationStatus.PASS -> R.string.pack_validate_status_pass
        PackValidationStatus.FAIL -> R.string.pack_validate_status_fail
        PackValidationStatus.NOT_RUN -> R.string.pack_validate_status_not_run
    }

    private fun validationStepRes(step: PackValidationStep): Int = when (step) {
        PackValidationStep.INPUT -> R.string.pack_validate_step_input
        PackValidationStep.FORMAT -> R.string.pack_validate_step_format
        PackValidationStep.ARCHIVE_STRUCTURE -> R.string.pack_validate_step_archive_structure
        PackValidationStep.ARCHIVE_MANIFEST -> R.string.pack_validate_step_archive_manifest
        PackValidationStep.MANIFEST -> R.string.pack_validate_step_manifest
        PackValidationStep.ARCHIVE_EXTRACT -> R.string.pack_validate_step_archive_extract
        PackValidationStep.USERSCRIPT -> R.string.pack_validate_step_userscript
        PackValidationStep.COMPONENTS -> R.string.pack_validate_step_components
        PackValidationStep.UI_ASSETS -> R.string.pack_validate_step_ui
        PackValidationStep.CONTENT_DIGEST -> R.string.pack_validate_step_content_digest
        PackValidationStep.STAGING_CLEANUP -> R.string.pack_validate_step_staging_cleanup
    }

    fun selfTestReportText(context: Context, report: SelfTestReport): String {
        return buildString {
            appendLine(context.getString(R.string.pack_self_test_run_id, report.runId))
            appendLine(label(context, R.string.pack_field_id, report.packRef.id.value))
            appendLine(
                context.getString(
                    R.string.pack_self_test_time,
                    timeText(report.startedAtEpochMs),
                    timeText(report.finishedAtEpochMs),
                )
            )
            appendLine(
                context.getString(
                    R.string.pack_self_test_summary,
                    report.cases.size,
                    report.cases.count { it.status == SelfTestStatus.PASS },
                )
            )
            appendLine()
            report.cases.forEach { case ->
                val status = selfTestStatusText(context, case.status)
                val line = if (case.message.isNullOrBlank()) {
                    context.getString(R.string.pack_self_test_case, case.name, status, case.elapsedMs)
                } else {
                    context.getString(
                        R.string.pack_self_test_case_with_message,
                        case.name,
                        status,
                        case.message,
                        case.elapsedMs,
                    )
                }
                appendLine(line)
            }
            report.redCards.forEach { card ->
                appendLine(context.getString(R.string.pack_self_test_red_card, diagnosticText(context, card)))
            }
            // 只呈现框架真实上报的耗时; CPU/流量/日志量未在公共契约中提供, 不展示。
            appendLine(context.getString(R.string.pack_self_test_metrics_elapsed, report.metrics.elapsedMs))
            report.metrics.notes.forEach { note ->
                appendLine(note)
            }
        }
    }

    fun uninstallReportText(context: Context, report: UninstallReport): String {
        return buildString {
            appendLine(label(context, R.string.pack_field_id, report.packId.value))
            if (report.clean) {
                appendLine(context.getString(R.string.pack_uninstall_clean))
            } else {
                if (report.registrationRevoked) {
                    appendLine(context.getString(R.string.pack_uninstall_registration_revoked, yes(context)))
                } else {
                    appendLine(context.getString(R.string.pack_uninstall_registration_kept))
                }
                if (report.residualPaths.isNotEmpty()) {
                    appendLine(context.getString(R.string.pack_uninstall_residual_paths))
                    report.residualPaths.forEach { path ->
                        appendLine("  $path")
                    }
                }
                if (report.loadedCodeStillResident) {
                    appendLine(context.getString(R.string.pack_uninstall_resident))
                }
                if (report.needsRestart) {
                    appendLine(context.getString(R.string.pack_uninstall_needs_restart))
                }
                report.failure?.let {
                    appendLine(context.getString(R.string.pack_uninstall_failure, diagnosticText(context, it)))
                }
            }
        }
    }

    private fun yes(context: Context): String = context.getString(R.string.yes)

    private fun label(context: Context, labelRes: Int, value: String): String =
        "${context.getString(labelRes)}: $value"

    private fun label(context: Context, labelRes: Int): String =
        "${context.getString(labelRes)}:"

    private fun capabilitiesText(context: Context, manifest: PackManifest): String {
        if (manifest.capabilities.isEmpty()) {
            return context.getString(R.string.pack_none)
        }
        return manifest.capabilities.joinToString(", ") { capability ->
            capabilityName(context, capability)
        }
    }

    private fun capabilityName(context: Context, capability: PackCapability): String =
        capability.name.lowercase()

    private fun componentLines(context: Context, manifest: PackManifest): String {
        return buildString {
            appendLine(label(context, R.string.pack_field_components))
            manifest.components.forEach { component ->
                appendLine("  ${componentText(context, component)}")
            }
        }
    }

    private fun componentText(context: Context, component: ComponentSpec): String {
        return when (component) {
            is ComponentSpec.Js ->
                "${context.getString(R.string.pack_component_js)} ${component.id}: ${component.entry.value}"

            is ComponentSpec.Dex ->
                "${context.getString(R.string.pack_component_dex)} ${component.id}: ${component.path.value}"

            is ComponentSpec.Native -> {
                val mode = component.requestedMode?.wire ?: ""
                buildString {
                    append(context.getString(R.string.pack_component_native), " ")
                    append(component.id).append(": ")
                    append(component.path.value).append(" (")
                    append(component.abi.wire)
                    if (mode.isNotEmpty()) {
                        append(", ").append(mode)
                    }
                    append(')')
                }
            }
        }
    }

    private fun networkLines(context: Context, manifest: PackManifest): String {
        return when (val network = manifest.network) {
            is NetworkPolicy.None ->
                label(context, R.string.pack_field_network, context.getString(R.string.pack_network_none))

            is NetworkPolicy.Allowlist -> {
                val patterns = network.patterns.joinToString(", ") { it.value }
                label(
                    context,
                    R.string.pack_field_network,
                    context.getString(R.string.pack_network_allowlist, patterns),
                )
            }

            is NetworkPolicy.Open -> {
                val base = label(
                    context,
                    R.string.pack_field_network,
                    context.getString(R.string.pack_network_open),
                )
                if (network.reason.isBlank()) {
                    base
                } else {
                    base + "\n" + label(
                        context,
                        R.string.pack_field_network_reason,
                        network.reason,
                    )
                }
            }
        } + "\n"
    }
}
