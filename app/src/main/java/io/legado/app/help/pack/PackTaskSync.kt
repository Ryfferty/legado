package io.legado.app.help.pack

import com.google.gson.annotations.SerializedName
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.AutoTaskRule
import io.legado.app.utils.CronSchedule
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import io.legado.pack.api.PackId
import io.legado.pack.api.PackInfo
import io.legado.pack.api.PackErrorCode
import io.legado.pack.api.TaskSpec

/**
 * 扩展包声明任务（manifest `tasks`）与既有自动任务（`AutoTaskRule`）之间的桥。
 *
 * 设计约束（批四·项 18）：
 * * 只接既有 `AutoTaskScheduler`/`AutoTaskRunner`：不新增 jobId、不开机自启、
 *   不做常驻服务；调度语义完全由既有 cron 规则与 `AutoTaskSchedulePolicy` 决定；
 * * 导入/启用只登记元数据：投影只写任务行，不执行任何包代码；首次到期才由
 *   `PackTaskRunner` 经既有包调用机制（Host + DirectCommand）懒加载组件；
 * * 卸载即删行；包停用不删行（保留 lastRunAt/日志），由执行门在 `runTask`
 *   前拦截，重新启用后同一行继续生效；
 * * 无包/无 `tasks` 时投影为空，`AutoTaskScheduler.refresh` 与原版一致。
 *
 * 行 id 是宿主保留命名空间 `pack_task:<packId>:<taskName>`，用于区分用户手
 * 工规则；manifest 是任务的唯一权威（命令、周期以当前 manifest 为准），
 * 用户对单条任务的停用（`enable=false`）与手工调整的 cron 会在同步时保留。
 */
object PackTaskId {

    const val PREFIX = "pack_task:"

    fun isPackTaskId(id: String): Boolean = id.startsWith(PREFIX)

    fun create(packId: PackId, taskName: String): String =
        "$PREFIX${packId.value}:$taskName"

    /** 严格解析保留命名空间；非法 pack id / 任务名或缺失段一律返回 null。 */
    fun parse(id: String): PackTaskIdentity? {
        if (!isPackTaskId(id)) return null
        val rest = id.removePrefix(PREFIX)
        val separator = rest.indexOf(':')
        if (separator <= 0 || separator >= rest.length - 1) return null
        val packId = PackId.parse(rest.substring(0, separator)) ?: return null
        val taskName = rest.substring(separator + 1)
        if (!TaskSpec.isValidName(taskName)) return null
        return PackTaskIdentity(packId, taskName)
    }
}

data class PackTaskIdentity(
    val packId: PackId,
    val taskName: String,
)

/**
 * 投影行 `script` 中的可读标记。它是宿主元数据而不是可执行 JS：`AutoTaskRunner`
 * 对保留命名空间的 id 走包命令直调分支，不解析/不执行该脚本。
 *
 * [cron] 记录「上次同步时 manifest 声明的周期」，用于区分用户手工改过的
 * `AutoTaskRule.cron`：行 cron 与标记不一致时视为用户定制，同步不覆盖。
 */
internal data class PackTaskMarker(
    @SerializedName("type") val type: String = TYPE,
    @SerializedName("pack") val pack: String,
    @SerializedName("task") val task: String,
    @SerializedName("cron") val cron: String,
) {
    companion object {
        const val TYPE = "pack_task"
    }
}

internal object PackTaskProjection {

    data class Plan(
        val upserts: List<AutoTaskRule>,
        val deletes: List<String>,
    ) {
        val isEmpty: Boolean get() = upserts.isEmpty() && deletes.isEmpty()
    }

    /**
     * 纯函数投影：给定全部已安装包（含停用）与现有 pack_task 行，产出需要
     * 新增/更新与删除的行。包从 `manager.list()` 消失（卸载）→ 删除；包停用
     * 仍在列表里 → 保留行。行为确定性：包按 id 排序、行按 id 输出。
     */
    fun plan(
        packs: List<PackInfo>,
        existing: List<AutoTaskRule>,
        now: Long = System.currentTimeMillis(),
    ): Plan {
        val existingById = existing.associateBy { it.id }
        val desiredIds = linkedSetOf<String>()
        val upserts = mutableListOf<AutoTaskRule>()
        packs.sortedBy { it.ref.id.value }.forEach { info ->
            info.manifest.tasks.forEach { spec ->
                val id = PackTaskId.create(info.ref.id, spec.name)
                desiredIds += id
                val previous = existingById[id]
                val updated = projected(info, spec, id, previous, now)
                if (updated != previous) {
                    upserts += updated
                }
            }
        }
        val deletes = existing.asSequence()
            .map { it.id }
            .filter { PackTaskId.isPackTaskId(it) && it !in desiredIds }
            .toList()
        return Plan(upserts, deletes)
    }

    private fun projected(
        info: PackInfo,
        spec: TaskSpec,
        id: String,
        previous: AutoTaskRule?,
        now: Long,
    ): AutoTaskRule {
        val markerCron = previous?.let { markerOf(it.script)?.cron }
        val userCron = previous?.cron?.takeIf { it.isNotBlank() && it != markerCron }
        val marker = GSON.toJson(
            PackTaskMarker(
                pack = info.ref.id.value,
                task = spec.name,
                cron = spec.cron,
            ),
        )
        val displayName = "${info.manifest.name} · ${spec.name}".take(MAX_NAME_CHARS)
        val cron = userCron ?: spec.cron
        // 与既有 AutoTaskRule 同一套 cron 解析与 nextTimeAfter 语义：语法
        // 形状在 manifest 校验期已过，这里的语义非法（越界/步长 0/不存在的
        // 日期）必须成为可见红牌并停用该行，而不是被调度策略静默忽略。
        // 用户手工改过的 cron 同样参与校验（导入的旧数据可能绕过 UI 校验）。
        val schedulable = CronSchedule.parse(cron)?.nextTimeAfter(now) != null
        if (!schedulable) {
            val error = invalidCronMessage(spec.name, cron)
            return if (previous == null) {
                AutoTaskRule(
                    id = id,
                    name = displayName,
                    enable = false,
                    cron = cron,
                    comment = "pack:${info.ref.id.value}",
                    script = marker,
                    lastError = error,
                    lastLog = error,
                )
            } else {
                previous.copy(
                    name = displayName,
                    enable = false,
                    cron = cron,
                    script = marker,
                    lastError = error,
                    lastLog = error,
                )
            }
        }
        if (previous == null) {
            return AutoTaskRule(
                id = id,
                name = displayName,
                enable = true,
                cron = cron,
                comment = "pack:${info.ref.id.value}",
                script = marker,
            )
        }
        return previous.copy(
            name = displayName,
            cron = cron,
            script = marker,
        )
    }

    private fun invalidCronMessage(taskName: String, cron: String): String =
        "[${PackErrorCode.MANIFEST_INVALID.wire}] 扩展包任务 $taskName 的 cron " +
            "'$cron' 无法被宿主调度解析，任务已停用"

    private fun markerOf(script: String?): PackTaskMarker? {
        if (script.isNullOrBlank()) return null
        val marker = GSON.fromJsonObject<PackTaskMarker>(script).getOrNull() ?: return null
        return marker.takeIf { it.type == PackTaskMarker.TYPE }
    }

    private const val MAX_NAME_CHARS = 200
}

/**
 * 投影执行器：由 `AutoTaskScheduler.refresh` 在每次重算调度前调用，并在包生命
 * 周期变更（导入/启停/卸载/升级）后由 `PackHost` 通知触发一次 refresh。
 *
 * 失败安全：读取包管理器或写库异常只记录日志并放弃本次同步，绝不让自动任务
 * 主流程崩溃；异常时也不删除既有行，避免故障把用户调度清空。
 */
object PackTaskSync {

    fun sync(): Boolean {
        val existing = try {
            appDb.autoTaskRuleDao.all().filter { PackTaskId.isPackTaskId(it.id) }
        } catch (error: Throwable) {
            AppLog.put("读取扩展包任务投影失败", error)
            return false
        }
        val packs = try {
            if (PackHost.mayHaveInstalledPacks()) PackHost.manager.list() else emptyList()
        } catch (error: Throwable) {
            AppLog.put("读取扩展包任务声明失败", error)
            return false
        }
        if (PackTaskProjection.plan(packs, existing).isEmpty) return false
        return try {
            var changed = false
            val invalid = mutableListOf<String>()
            appDb.runInTransaction {
                // 事务内重读，避免与用户开关/导入并发时用旧快照覆盖新状态。
                val current = appDb.autoTaskRuleDao.all()
                    .filter { PackTaskId.isPackTaskId(it.id) }
                val plan = PackTaskProjection.plan(packs, current)
                plan.upserts.forEach { row ->
                    row.lastError
                        ?.takeIf { it.startsWith("[${PackErrorCode.MANIFEST_INVALID.wire}]") }
                        ?.let { invalid += "扩展包任务 ${row.id}: $it" }
                }
                if (plan.deletes.isNotEmpty()) {
                    appDb.autoTaskRuleDao.deleteByIds(plan.deletes)
                    changed = true
                }
                if (plan.upserts.isNotEmpty()) {
                    appDb.autoTaskRuleDao.upsert(*plan.upserts.toTypedArray())
                    changed = true
                }
            }
            invalid.forEach { AppLog.put(it, null) }
            changed
        } catch (error: Throwable) {
            AppLog.put("同步扩展包任务投影失败", error)
            false
        }
    }
}