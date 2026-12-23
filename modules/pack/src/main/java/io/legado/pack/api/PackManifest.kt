package io.legado.pack.api

import java.util.Locale

/** Optional framework primitives a pack explicitly declares. */
enum class PackCapability {
    KV,
    HTTP,
    CRYPTO,
    LOG,
    MCP_TOOLS,
    API_ROUTES,
    SOURCE_COMMANDS,
    SELF_TEST,
    TTS,
    UI,
    CONTENT_HOOK,
    SCHEDULER;

    companion object {
        fun parse(raw: String): PackCapability? {
            if (raw != raw.trim() || raw.isEmpty()) return null
            val normalized = raw.uppercase(Locale.ROOT)
            return entries.firstOrNull { it.name == normalized }
        }
    }
}

enum class ComponentKind(val wire: String) {
    JS("js"),
    DEX("dex"),
    NATIVE("native");

    companion object {
        fun parse(raw: String): ComponentKind? =
            entries.firstOrNull { it.wire == raw.lowercase(Locale.ROOT) }
    }
}

enum class NativeAbi(val wire: String) {
    ARMEABI_V7A("armeabi-v7a"),
    ARM64_V8A("arm64-v8a"),
    X86("x86"),
    X86_64("x86_64");

    companion object {
        fun parse(raw: String): NativeAbi? =
            entries.firstOrNull { it.wire == raw.lowercase(Locale.ROOT) }
    }
}

enum class NativeLoadMode(val wire: String) {
    FILE("file"),

    /**
     * Public `Os.memfd_create` path, only available on API 30+. Requesting it
     * on an older host is an explicit NATIVE_PLATFORM failure, never a silent
     * fallback to FILE.
     */
    MEMFD("memfd");

    companion object {
        fun parse(raw: String): NativeLoadMode? =
            entries.firstOrNull { it.wire == raw.lowercase(Locale.ROOT) }
    }
}

/**
 * A declared executable component. Declaring a component here does not make
 * it runnable: a host runtime provider must report availability and load it
 * lazily on first use.
 */
sealed interface ComponentSpec {

    val id: String
    val kind: ComponentKind

    data class Js(
        override val id: String,
        val entry: RelativePath,
    ) : ComponentSpec {
        override val kind: ComponentKind get() = ComponentKind.JS

        init {
            require(ComponentSpec.isValidId(id)) { "invalid JS component id: '$id'" }
        }
    }

    data class Dex(
        override val id: String,
        val path: RelativePath,
        val className: String,
    ) : ComponentSpec {
        override val kind: ComponentKind get() = ComponentKind.DEX

        init {
            require(ComponentSpec.isValidId(id)) { "invalid DEX component id: '$id'" }
            require(ComponentSpec.isValidClassName(className)) {
                "invalid DEX class name: '$className'"
            }
        }
    }

    data class Native(
        override val id: String,
        val path: RelativePath,
        val abi: NativeAbi,
        val requestedMode: NativeLoadMode? = null,
        val abiVersion: Int = 1,
    ) : ComponentSpec {
        override val kind: ComponentKind get() = ComponentKind.NATIVE

        init {
            require(ComponentSpec.isValidId(id)) { "invalid native component id: '$id'" }
            require(abiVersion >= 1) { "abiVersion must be >= 1" }
        }
    }

    companion object {
        private val ID_FORMAT = Regex("[a-z][a-z0-9_-]{0,63}")
        private val BINARY_CLASS_NAME =
            Regex("(?:[A-Za-z_$][A-Za-z0-9_$]*\\.)*[A-Za-z_$][A-Za-z0-9_$]*")

        fun isValidId(id: String): Boolean =
            id.length <= 64 && ID_FORMAT.matches(id) && !id.endsWith("_") && !id.endsWith("-")

        fun isValidClassName(className: String): Boolean =
            className.length <= 512 && !className.contains('/') && BINARY_CLASS_NAME.matches(className)
    }
}

/** A command exported by one component. */
data class CommandSpec(
    val name: String,
    val componentId: String,
    val description: String = "",

    /**
     * Whether ordinary book-source JS may call this command through the narrow
     * `java.engineCall` bridge. Must be explicit; the bridge must reject
     * every command that does not set it.
     */
    val sourceExported: Boolean = false,
) {
    init {
        require(isValidName(name)) { "invalid command name: '$name'" }
        require(ComponentSpec.isValidId(componentId)) { "invalid component id: '$componentId'" }
        require(description.length <= 512) { "command description is too long" }
    }

    companion object {
        private val NAME_FORMAT = Regex("[a-z][a-z0-9_-]{0,63}")

        fun isValidName(name: String): Boolean =
            name.length <= 64 && NAME_FORMAT.matches(name) && !name.endsWith("_") && !name.endsWith("-")
    }
}

/**
 * Declarative text-to-speech engine exported by one pack.
 *
 * [command] is invoked by the host itself (`PackCaller.Host` +
 * `PackEntryPoint.DirectCommand`) with `{"text": ..., "speechRate": ...}` and
 * must return an audio payload (`audioBase64` or a pack-data-relative `file`).
 * A declaration never runs package code; the first synthesis loads the
 * component lazily like any other command.
 */
data class TtsEngineSpec(
    val name: String,
    val command: String,
    val description: String = "",
) {
    init {
        require(isValidName(name)) { "invalid TTS engine name: '$name'" }
        require(CommandSpec.isValidName(command)) { "invalid TTS command name: '$command'" }
        require(description.length <= 512) { "TTS engine description is too long" }
    }

    companion object {
        private val NAME_FORMAT = Regex("[a-z][a-z0-9_-]{0,63}")

        fun isValidName(name: String): Boolean =
            name.length <= 64 && NAME_FORMAT.matches(name) && !name.endsWith("_") && !name.endsWith("-")
    }
}

/**
 * A declared host content hook. Phase 1 binds every declared hook to one
 * stage: chapter-body purification. The host invokes [command] itself
 * (`PackCaller.Host` + `PackEntryPoint.DirectCommand`) with
 * `{"content": ...}` and must receive `{"content": ...}` back; a declaration
 * never runs package code, the first hooked chapter loads the component
 * lazily like any other command. No `sourceExported` is required.
 */
data class HookSpec(
    val name: String,
    val command: String,
    val description: String = "",
) {
    init {
        require(isValidName(name)) { "invalid content hook name: '$name'" }
        require(CommandSpec.isValidName(command)) { "invalid content hook command name: '$command'" }
        require(description.length <= 512) { "content hook description is too long" }
    }

    companion object {
        /**
         * Every declared hook runs once per chapter body entering the reading
         * pipeline, so the count is bounded like the other declarative lists.
         */
        const val MAX_PER_PACK: Int = 8

        private val NAME_FORMAT = Regex("[a-z][a-z0-9_-]{0,63}")

        fun isValidName(name: String): Boolean =
            name.length <= 64 && NAME_FORMAT.matches(name) && !name.endsWith("_") && !name.endsWith("-")
    }
}

/**
 * A declared recurring task. The host mirrors it into the existing automatic
 * task list and invokes [command] with `PackCaller.Host` + `DirectCommand`
 * when the schedule is due; a declaration never runs package code, the first
 * due run loads the component lazily like any other command.
 *
 * [cron] uses the host's five-field cron dialect (minute hour day month
 * weekday) — the same parser as the existing automatic tasks. The framework
 * validates the field shape here; the concrete values are validated by the
 * host when the task is materialized, and an unusable schedule is an explicit
 * red card rather than a silently ignored task.
 */
data class TaskSpec(
    val name: String,
    val command: String,
    val cron: String,
    val description: String = "",
) {
    init {
        require(isValidName(name)) { "invalid task name: '$name'" }
        require(CommandSpec.isValidName(command)) { "invalid task command name: '$command'" }
        require(isValidCron(cron)) { "invalid task cron: '$cron'" }
        require(description.length <= 512) { "task description is too long" }
    }

    companion object {
        /** Each declared task becomes one persisted schedule; bounded like hooks. */
        const val MAX_PER_PACK: Int = 8
        private const val MAX_CRON_CHARS = 64
        private const val MAX_CRON_FIELD_CHARS = 16
        private val NAME_FORMAT = Regex("[a-z][a-z0-9_-]{0,63}")
        private val WHITESPACE = Regex("\\s+")

        /**
         * The token grammar accepted by the host cron parser: `*`, numbers,
         * ranges, steps and comma lists, with no names or `?`. Field ranges
         * and day/month semantics are validated by the host.
         */
        private val CRON_FIELD =
            Regex("(?:\\*|\\d+(?:-\\d+)?)(?:/\\d+)?(?:,(?:\\*|\\d+(?:-\\d+)?)(?:/\\d+)?)*")

        fun isValidName(name: String): Boolean =
            name.length <= 64 && NAME_FORMAT.matches(name) &&
                !name.endsWith("_") && !name.endsWith("-")

        fun isValidCron(cron: String): Boolean {
            val normalized = cron.trim()
            if (normalized.isEmpty() || normalized.length > MAX_CRON_CHARS) return false
            val fields = normalized.split(WHITESPACE)
            if (fields.size != 5) return false
            return fields.all {
                it.length <= MAX_CRON_FIELD_CHARS && CRON_FIELD.matches(it)
            }
        }
    }
}

/** MCP tool declaration. [isWrite] is only an authorization hint for the host. */
data class ToolSpec(
    val name: String,
    val command: String,
    val description: String = "",
    val inputSchema: JsonValue.Obj = emptyObjectSchema(),
    val isWrite: Boolean = false,
) {
    init {
        require(isValidName(name)) { "invalid tool name: '$name'" }
        require(CommandSpec.isValidName(command)) { "invalid tool command: '$command'" }
        require(description.length <= 1024) { "tool description is too long" }
        require(PackToolSchema.isValid(inputSchema)) {
            "tool inputSchema is outside the supported JSON Schema subset"
        }
    }

    companion object {
        private val NAME_FORMAT = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")

        fun isValidName(name: String): Boolean =
            name.length <= 64 && NAME_FORMAT.matches(name) && !name.endsWith("_") && !name.endsWith("-")
    }
}

enum class PackHttpMethod {
    GET,
    POST;

    companion object {
        fun parse(raw: String): PackHttpMethod? {
            if (raw != raw.trim()) return null
            return entries.firstOrNull { it.name == raw.uppercase(Locale.ROOT) }
        }
    }
}

/** Declarative Web route at `/packs/<id>/api/<name>`. */
data class RouteSpec(
    val name: String,
    val method: PackHttpMethod,
    val command: String,
    val isWrite: Boolean = false,
) {
    init {
        require(isValidName(name)) { "invalid route name: '$name'" }
        require(CommandSpec.isValidName(command)) { "invalid route command: '$command'" }
        require(!isWrite || method == PackHttpMethod.POST) {
            "a write route must use POST"
        }
    }

    companion object {
        private val NAME_FORMAT = Regex("[a-z][a-z0-9_-]{0,63}")

        fun isValidName(name: String): Boolean =
            name.length <= 64 && NAME_FORMAT.matches(name) && !name.endsWith("_") && !name.endsWith("-")
    }
}

/** A declared self-test case. Execution still happens only on an explicit selfTest call. */
data class SelfTestSpec(
    val name: String,
    val command: String,
    val timeoutMs: Long? = null,
) {
    init {
        require(isValidName(name)) { "invalid self-test name: '$name'" }
        require(CommandSpec.isValidName(command)) { "invalid self-test command: '$command'" }
        require(timeoutMs == null || timeoutMs in 1L..60_000L) {
            "self-test timeout must be between 1 and 60000 ms"
        }
    }

    companion object {
        private val NAME_FORMAT = Regex("[a-z][a-z0-9_-]{0,63}")

        fun isValidName(name: String): Boolean =
            name.length <= 64 && NAME_FORMAT.matches(name) && !name.endsWith("_") && !name.endsWith("-")
    }
}

/** Mount slot kinds a pack may declare in the `ui` section. */
enum class PackUiKind(val wire: String) {
    BUTTON("button"),
    ICON("icon"),
    BAR("bar"),
    PAGE("page"),
}

/**
 * A declarative UI mount. Declaring an entry mounts nothing by itself: the
 * host renders it from the UI registry snapshot of the enabled packs, and a
 * click resolves to a command invocation that re-checks admission. Nothing
 * here grants the pack arbitrary UI or host permissions — a UI declaration
 * is metadata, not a grant (it is not part of [PackPermissionSet]).
 */
sealed interface PackUiSpec {

    val id: String
    val kind: PackUiKind

    /** Custom button (e.g. reader menu); [command] runs when the user taps it. */
    data class Button(
        override val id: String,
        val title: String,
        val command: String,
    ) : PackUiSpec {
        override val kind: PackUiKind get() = PackUiKind.BUTTON

        init {
            require(PackUiSpec.isValidId(id)) { "invalid UI button id: '$id'" }
            require(PackUiSpec.isValidTitle(title)) { "invalid UI button title" }
            require(CommandSpec.isValidName(command)) { "invalid UI button command: '$command'" }
        }
    }

    /** Static in-package icon asset (png, webp or jpg); never executed. */
    data class Icon(
        override val id: String,
        val path: RelativePath,
    ) : PackUiSpec {
        override val kind: PackUiKind get() = PackUiKind.ICON

        init {
            require(PackUiSpec.isValidId(id)) { "invalid UI icon id: '$id'" }
            require(PackUiSpec.isIconPath(path)) { "UI icon must be a png, webp or jpg file" }
        }
    }

    /** Discover-page section; [command] returns the section's entries. */
    data class Bar(
        override val id: String,
        val title: String,
        val command: String,
    ) : PackUiSpec {
        override val kind: PackUiKind get() = PackUiKind.BAR

        init {
            require(PackUiSpec.isValidId(id)) { "invalid UI bar id: '$id'" }
            require(PackUiSpec.isValidTitle(title)) { "invalid UI bar title" }
            require(CommandSpec.isValidName(command)) { "invalid UI bar command: '$command'" }
        }
    }

    /**
     * Host-rendered page: either a self-describing form [command] or an
     * in-package HTML [path] shown in a host WebView. Exactly one of the two
     * must be declared.
     */
    data class Page(
        override val id: String,
        val title: String,
        val command: String? = null,
        val path: RelativePath? = null,
    ) : PackUiSpec {
        override val kind: PackUiKind get() = PackUiKind.PAGE

        init {
            require(PackUiSpec.isValidId(id)) { "invalid UI page id: '$id'" }
            require(PackUiSpec.isValidTitle(title)) { "invalid UI page title" }
            require((command == null) != (path == null)) {
                "a UI page must declare exactly one of command or path"
            }
            command?.let {
                require(CommandSpec.isValidName(it)) { "invalid UI page command: '$it'" }
            }
        }
    }

    companion object {
        const val MAX_PER_KIND: Int = 16
        const val MAX_TITLE_CHARS: Int = 256
        private val ID_FORMAT = Regex("[a-z][a-z0-9_-]{0,63}")
        private val ICON_EXTENSIONS = setOf("png", "webp", "jpg")

        fun isValidId(id: String): Boolean =
            id.length <= 64 && ID_FORMAT.matches(id) && !id.endsWith("_") && !id.endsWith("-")

        fun isValidTitle(title: String): Boolean =
            title.isNotBlank() && title.length <= MAX_TITLE_CHARS

        fun isIconPath(path: RelativePath): Boolean =
            path.value.substringAfterLast('.', "").lowercase(Locale.ROOT) in ICON_EXTENSIONS
    }
}

/**
 * The `ui` section of one pack: declarative mounts the host may render while
 * the pack is registered. Entries are metadata only and become host-visible
 * through the UI registry snapshot; disabling or uninstalling the pack
 * removes them in the same atomic step as its registration.
 */
class PackUi(
    buttons: List<PackUiSpec.Button> = emptyList(),
    icons: List<PackUiSpec.Icon> = emptyList(),
    bars: List<PackUiSpec.Bar> = emptyList(),
    pages: List<PackUiSpec.Page> = emptyList(),
) {
    val buttons: List<PackUiSpec.Button> = immutableList(buttons)
    val icons: List<PackUiSpec.Icon> = immutableList(icons)
    val bars: List<PackUiSpec.Bar> = immutableList(bars)
    val pages: List<PackUiSpec.Page> = immutableList(pages)

    init {
        require(buttons.size <= PackUiSpec.MAX_PER_KIND) {
            "a pack may declare at most ${PackUiSpec.MAX_PER_KIND} UI buttons"
        }
        require(icons.size <= PackUiSpec.MAX_PER_KIND) {
            "a pack may declare at most ${PackUiSpec.MAX_PER_KIND} UI icons"
        }
        require(bars.size <= PackUiSpec.MAX_PER_KIND) {
            "a pack may declare at most ${PackUiSpec.MAX_PER_KIND} UI bars"
        }
        require(pages.size <= PackUiSpec.MAX_PER_KIND) {
            "a pack may declare at most ${PackUiSpec.MAX_PER_KIND} UI pages"
        }
        require(all().map { it.id }.toSet().size == all().size) {
            "UI ids must be unique within a pack"
        }
    }

    val isEmpty: Boolean
        get() = buttons.isEmpty() && icons.isEmpty() && bars.isEmpty() && pages.isEmpty()

    /** All mounts in declaration order: buttons, icons, bars, pages. */
    fun all(): List<PackUiSpec> = buttons + icons + bars + pages

    /** Commands referenced by command-bearing mounts (buttons, bars, form pages). */
    fun commandReferences(): List<String> =
        buttons.map { it.command } + bars.map { it.command } + pages.mapNotNull { it.command }

    override fun equals(other: Any?): Boolean =
        other is PackUi &&
            buttons == other.buttons &&
            icons == other.icons &&
            bars == other.bars &&
            pages == other.pages

    override fun hashCode(): Int {
        var result = buttons.hashCode()
        result = 31 * result + icons.hashCode()
        result = 31 * result + bars.hashCode()
        result = 31 * result + pages.hashCode()
        return result
    }

    override fun toString(): String =
        "PackUi(buttons=${buttons.size}, icons=${icons.size}, bars=${bars.size}, " +
            "pages=${pages.size})"

    companion object {
        val EMPTY = PackUi()
    }
}

/**
 * Parsed and validated pack manifest.
 *
 * Instances are normally produced by `PackManifestParser`. Direct construction
 * defensively copies collections and enforces structural/cross-reference
 * invariants, but does not re-run the parser's schema-version, packLib,
 * unknown-field or JSON-Schema gates; hosts should parse stored manifests.
 */
class PackManifest(
    val schemaVersion: Int,
    val id: PackId,
    val name: String,
    val version: String,
    val versionCode: Long,
    val packLib: VersionRange,
    components: List<ComponentSpec>,
    commands: List<CommandSpec>,
    val description: String = "",
    val author: String = "",
    capabilities: Set<PackCapability> = emptySet(),
    val network: NetworkPolicy = NetworkPolicy.None,
    mcpTools: List<ToolSpec> = emptyList(),
    apiRoutes: List<RouteSpec> = emptyList(),
    selfTests: List<SelfTestSpec> = emptyList(),
    ttsEngines: List<TtsEngineSpec> = emptyList(),
    ui: PackUi = PackUi.EMPTY,
    hooks: List<HookSpec> = emptyList(),
    tasks: List<TaskSpec> = emptyList(),
    val deviceProfile: PackDeviceProfile? = null,
) {
    val components: List<ComponentSpec> = immutableList(components)
    val commands: List<CommandSpec> = immutableList(commands)
    val capabilities: Set<PackCapability> = immutableSet(capabilities)
    val mcpTools: List<ToolSpec> = immutableList(mcpTools)
    val apiRoutes: List<RouteSpec> = immutableList(apiRoutes)
    val selfTests: List<SelfTestSpec> = immutableList(selfTests)
    val ttsEngines: List<TtsEngineSpec> = immutableList(ttsEngines)
    val hooks: List<HookSpec> = immutableList(hooks)
    val tasks: List<TaskSpec> = immutableList(tasks)

    /** Already immutable; kept as a plain property to match the section pattern. */
    val ui: PackUi = ui

    /**
     * 批九 F3-03（W3-N）：`network.tlsPolicy` 的可选存储。null＝未声明＝不设档位
     * ＝现行为零变化。主构造（20 参）与 [copy]（20 参）的 JVM 描述符保持不变，
     * 新字段只经 [copyWithTlsPolicy]（带默认值的新路径）写入；旧构造路径恒为 null。
     */
    private var tlsPolicyValue: TlsPolicy? = null

    /** Optional preset TLS policy from `network.tlsPolicy`; null when undeclared. */
    val tlsPolicy: TlsPolicy?
        get() = tlsPolicyValue

    init {
        require(schemaVersion >= 1) { "schemaVersion must be >= 1" }
        require(name.isNotBlank() && name.length <= 128) { "invalid manifest name" }
        require(version.isNotBlank() && version.length <= 64) { "invalid manifest version" }
        require(versionCode >= 1) { "versionCode must be >= 1" }
        require(description.length <= 1024) { "manifest description is too long" }
        require(author.length <= 128) { "manifest author is too long" }
        require(components.isNotEmpty()) { "manifest must declare at least one component" }
        require(components.map { it.id }.toSet().size == components.size) {
            "component ids must be unique"
        }
        require(commands.isNotEmpty()) { "manifest must declare at least one command" }
        require(commands.map { it.name }.toSet().size == commands.size) {
            "command names must be unique"
        }
        require(mcpTools.map { it.name }.toSet().size == mcpTools.size) {
            "tool names must be unique within a pack"
        }
        require(apiRoutes.map { it.name }.toSet().size == apiRoutes.size) {
            "route names must be unique within a pack"
        }
        require(selfTests.map { it.name }.toSet().size == selfTests.size) {
            "self-test names must be unique within a pack"
        }
        require(ttsEngines.map { it.name }.toSet().size == ttsEngines.size) {
            "TTS engine names must be unique within a pack"
        }
        require(commands.all { componentById(it.componentId) != null }) {
            "every command must reference a declared component"
        }
        require(mcpTools.all { commandByName(it.command) != null }) {
            "every MCP tool must reference a declared command"
        }
        require(apiRoutes.all { commandByName(it.command) != null }) {
            "every API route must reference a declared command"
        }
        require(selfTests.all { commandByName(it.command) != null }) {
            "every self-test must reference a declared command"
        }
        require(ttsEngines.all { commandByName(it.command) != null }) {
            "every TTS engine must reference a declared command"
        }
        require(ui.commandReferences().all { commandByName(it) != null }) {
            "every UI mount must reference a declared command"
        }
        require(hooks.size <= HookSpec.MAX_PER_PACK) {
            "a pack may declare at most ${HookSpec.MAX_PER_PACK} content hooks"
        }
        require(hooks.map { it.name }.toSet().size == hooks.size) {
            "content hook names must be unique within a pack"
        }
        require(hooks.all { commandByName(it.command) != null }) {
            "every content hook must reference a declared command"
        }
        require(tasks.size <= TaskSpec.MAX_PER_PACK) {
            "a pack may declare at most ${TaskSpec.MAX_PER_PACK} scheduled tasks"
        }
        require(tasks.map { it.name }.toSet().size == tasks.size) {
            "scheduled task names must be unique within a pack"
        }
        require(tasks.all { commandByName(it.command) != null }) {
            "every scheduled task must reference a declared command"
        }
        require(mcpTools.isEmpty() || PackCapability.MCP_TOOLS in capabilities) {
            "MCP tools require capability MCP_TOOLS"
        }
        require(apiRoutes.isEmpty() || PackCapability.API_ROUTES in capabilities) {
            "API routes require capability API_ROUTES"
        }
        require(selfTests.isEmpty() || PackCapability.SELF_TEST in capabilities) {
            "self-tests require capability SELF_TEST"
        }
        require(ttsEngines.isEmpty() || PackCapability.TTS in capabilities) {
            "TTS engines require capability TTS"
        }
        require(ui.isEmpty || PackCapability.UI in capabilities) {
            "UI mounts require capability UI"
        }
        require(hooks.isEmpty() || PackCapability.CONTENT_HOOK in capabilities) {
            "content hooks require capability CONTENT_HOOK"
        }
        require(tasks.isEmpty() || PackCapability.SCHEDULER in capabilities) {
            "scheduled tasks require capability SCHEDULER"
        }
        require(commands.none { it.sourceExported } || PackCapability.SOURCE_COMMANDS in capabilities) {
            "source-exported commands require capability SOURCE_COMMANDS"
        }
    }

    fun componentById(id: String): ComponentSpec? = components.firstOrNull { it.id == id }

    fun commandByName(name: String): CommandSpec? = commands.firstOrNull { it.name == name }

    /** Permission declaration derived from the manifest; grants are checked separately. */
    val permissions: PackPermissionSet
        get() = PackPermissionSet(
            packId = id,
            capabilities = capabilities,
            network = network,
            sourceCommands = commands.filter { it.sourceExported }.map { it.name }.toSet(),
            mcpTools = mcpTools.map { it.name }.toSet(),
            writeToolNames = mcpTools.filter { it.isWrite }.map { it.name }.toSet(),
            apiRoutes = apiRoutes.map { it.name }.toSet(),
            // Name and command: a hook re-pointed at another command changes
            // what runs on every chapter body and must re-trigger confirmation.
            contentHooks = hooks.map { "${it.name}:${it.command}" }.toSet(),
        )

    fun copy(
        schemaVersion: Int = this.schemaVersion,
        id: PackId = this.id,
        name: String = this.name,
        version: String = this.version,
        versionCode: Long = this.versionCode,
        packLib: VersionRange = this.packLib,
        components: List<ComponentSpec> = this.components,
        commands: List<CommandSpec> = this.commands,
        description: String = this.description,
        author: String = this.author,
        capabilities: Set<PackCapability> = this.capabilities,
        network: NetworkPolicy = this.network,
        mcpTools: List<ToolSpec> = this.mcpTools,
        apiRoutes: List<RouteSpec> = this.apiRoutes,
        selfTests: List<SelfTestSpec> = this.selfTests,
        ttsEngines: List<TtsEngineSpec> = this.ttsEngines,
        ui: PackUi = this.ui,
        hooks: List<HookSpec> = this.hooks,
        tasks: List<TaskSpec> = this.tasks,
        deviceProfile: PackDeviceProfile? = this.deviceProfile,
    ): PackManifest = PackManifest(
        schemaVersion = schemaVersion,
        id = id,
        name = name,
        version = version,
        versionCode = versionCode,
        packLib = packLib,
        components = components,
        commands = commands,
        description = description,
        author = author,
        capabilities = capabilities,
        network = network,
        mcpTools = mcpTools,
        apiRoutes = apiRoutes,
        selfTests = selfTests,
        ttsEngines = ttsEngines,
        ui = ui,
        hooks = hooks,
        tasks = tasks,
        deviceProfile = deviceProfile,
    ).also { it.tlsPolicyValue = this.tlsPolicy }

    /**
     * 批九 F3-03 加法复制路径（带默认值）。旧 20 参 [copy] 的描述符保持不变；
     * 本方法复制当前实例并可选覆盖 [tlsPolicy]，未给出时沿用当前值。
     */
    fun copyWithTlsPolicy(
        schemaVersion: Int = this.schemaVersion,
        id: PackId = this.id,
        name: String = this.name,
        version: String = this.version,
        versionCode: Long = this.versionCode,
        packLib: VersionRange = this.packLib,
        components: List<ComponentSpec> = this.components,
        commands: List<CommandSpec> = this.commands,
        description: String = this.description,
        author: String = this.author,
        capabilities: Set<PackCapability> = this.capabilities,
        network: NetworkPolicy = this.network,
        mcpTools: List<ToolSpec> = this.mcpTools,
        apiRoutes: List<RouteSpec> = this.apiRoutes,
        selfTests: List<SelfTestSpec> = this.selfTests,
        ttsEngines: List<TtsEngineSpec> = this.ttsEngines,
        ui: PackUi = this.ui,
        hooks: List<HookSpec> = this.hooks,
        tasks: List<TaskSpec> = this.tasks,
        deviceProfile: PackDeviceProfile? = this.deviceProfile,
        tlsPolicy: TlsPolicy? = this.tlsPolicy,
    ): PackManifest = PackManifest(
        schemaVersion = schemaVersion,
        id = id,
        name = name,
        version = version,
        versionCode = versionCode,
        packLib = packLib,
        components = components,
        commands = commands,
        description = description,
        author = author,
        capabilities = capabilities,
        network = network,
        mcpTools = mcpTools,
        apiRoutes = apiRoutes,
        selfTests = selfTests,
        ttsEngines = ttsEngines,
        ui = ui,
        hooks = hooks,
        tasks = tasks,
        deviceProfile = deviceProfile,
    ).also { it.tlsPolicyValue = tlsPolicy }

    override fun equals(other: Any?): Boolean =
        other is PackManifest &&
            schemaVersion == other.schemaVersion &&
            id == other.id &&
            name == other.name &&
            version == other.version &&
            versionCode == other.versionCode &&
            packLib == other.packLib &&
            components == other.components &&
            commands == other.commands &&
            description == other.description &&
            author == other.author &&
            capabilities == other.capabilities &&
            network == other.network &&
            tlsPolicy == other.tlsPolicy &&
            mcpTools == other.mcpTools &&
            apiRoutes == other.apiRoutes &&
            selfTests == other.selfTests &&
            ttsEngines == other.ttsEngines &&
            ui == other.ui &&
            hooks == other.hooks &&
            tasks == other.tasks &&
            deviceProfile == other.deviceProfile

    override fun hashCode(): Int {
        var result = schemaVersion
        result = 31 * result + id.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + version.hashCode()
        result = 31 * result + versionCode.hashCode()
        result = 31 * result + packLib.hashCode()
        result = 31 * result + components.hashCode()
        result = 31 * result + commands.hashCode()
        result = 31 * result + description.hashCode()
        result = 31 * result + author.hashCode()
        result = 31 * result + capabilities.hashCode()
        result = 31 * result + network.hashCode()
        result = 31 * result + (tlsPolicy?.hashCode() ?: 0)
        result = 31 * result + mcpTools.hashCode()
        result = 31 * result + apiRoutes.hashCode()
        result = 31 * result + selfTests.hashCode()
        result = 31 * result + ttsEngines.hashCode()
        result = 31 * result + ui.hashCode()
        result = 31 * result + hooks.hashCode()
        result = 31 * result + tasks.hashCode()
        result = 31 * result + deviceProfile.hashCode()
        return result
    }

    override fun toString(): String =
        "PackManifest(id=${id.value}, version=$version, versionCode=$versionCode)"

    companion object {
        const val SCHEMA_VERSION: Int = 1
    }
}

/** Fixed on-disk/import format names shared by manager, tests and docs. */
object PackArchiveSpec {
    /** Entry name inside a ZIP pack. */
    const val ZIP_MANIFEST_ENTRY: String = "pack.json"

    /** Single-file JS pack header delimiters. */
    const val USERSCRIPT_HEADER_START: String = "// ==Pack=="
    const val USERSCRIPT_HEADER_END: String = "// ==/Pack=="

    /**
     * A single-file pack is materialized by the importer as this one JS entry.
     * It cannot declare DEX/native components.
     */
    const val SINGLE_FILE_JS_ENTRY: String = "main.js"

    const val MAX_MANIFEST_CHARS: Int = 1_048_576
    const val MAX_USERSCRIPT_HEADER_LINES: Int = 512
    const val MAX_USERSCRIPT_HEADER_LINE_CHARS: Int = 4_096

    /**
     * Import-time byte cap for one declared UI icon file. Pixel dimensions
     * are not checked on import: the parser is side-effect free and the JVM
     * path has no image decoder, so the rendering host enforces them before
     * display.
     */
    const val MAX_ICON_FILE_BYTES: Long = 524_288L
}