package io.legado.app.help.pack

import java.util.Locale

/**
 * MCP tool names owned by the host. Pack manifests may never register any of
 * these names (case-insensitively); [PackHost] installs this set as the
 * reserved names of the registration registry before any pack is admitted.
 *
 * Keep [BUILTIN] in sync with the tools registered by `McpToolServer` and
 * `McpReadTools`. [PACK_MANAGEMENT] belongs to this framework and is registered
 * by `McpPackTools`; all groups are host-owned. [READ_DIAGNOSTIC],
 * [CONTROL] and [EXECUTION] reserve the 24 wave-nine tool names so dynamic
 * packs can never collide with them; the descriptors themselves are registered
 * by their owning waves.
 */
object HostMcpToolNames {

    val BUILTIN: Set<String> = linkedSetOf(
        "save_source",
        "debug_source",
        "list_sources",
        "get_source",
        "delete_sources",
        "get_http_logs",
        "get_http_log",
        "set_http_log_recording",
        "get_cookies",
        "set_cookie",
        "clear_cookies",
        "eval_js",
        "check_source",
        "get_bookshelf",
        "get_reading_progress",
        "search_books",
        "get_book_content",
    )

    val PACK_MANAGEMENT: Set<String> = linkedSetOf(
        "pack_list",
        "pack_info",
        "pack_selftest",
        "pack_selftest_report",
        "pack_tool_permissions",
        "pack_set_write_tool",
        "pack_set_enabled",
        "pack_uninstall",
        "pack_metrics",
    )

    /** Wave-nine read-only introspection/observation tools (13 R). */
    val READ_DIAGNOSTIC: Set<String> = linkedSetOf(
        "get_app_state",
        "get_database_stats",
        "get_storage_stats",
        "get_app_settings",
        "get_update_state",
        "get_app_logs",
        "get_crash_logs",
        "get_pack_events",
        "get_read_aloud_state",
        "get_mcp_permissions",
        "subscribe_app_events",
        "unsubscribe_app_events",
        "get_app_events",
    )

    /** Wave-nine control tools (10 C). */
    val CONTROL: Set<String> = linkedSetOf(
        "pack_import_prepare",
        "pack_import_commit",
        "pack_import_discard",
        "check_app_update",
        "navigate_app",
        "set_app_setting",
        "control_app_service",
        "control_read_aloud",
        "set_reading_progress",
        "set_mcp_tool_enabled",
    )

    /** Wave-nine execution tool (1 E). */
    val EXECUTION: Set<String> = linkedSetOf(
        "pack_call",
    )

    /** All 24 wave-nine tool names (13 R + 10 C + 1 E). */
    val WAVE_NINE: Set<String> = LinkedHashSet<String>(
        READ_DIAGNOSTIC.size + CONTROL.size + EXECUTION.size
    ).apply {
        addAll(READ_DIAGNOSTIC)
        addAll(CONTROL)
        addAll(EXECUTION)
    }

    val RESERVED: Set<String> = LinkedHashSet<String>(
        BUILTIN.size + PACK_MANAGEMENT.size + WAVE_NINE.size
    ).apply {
        addAll(BUILTIN)
        addAll(PACK_MANAGEMENT)
        addAll(WAVE_NINE)
    }

    private val RESERVED_LOWER: Set<String> =
        RESERVED.mapTo(HashSet<String>(RESERVED.size)) { it.lowercase(Locale.ROOT) }

    /** MCP names are case-sensitive, so reservation is enforced case-insensitively. */
    fun isReserved(name: String): Boolean =
        name.lowercase(Locale.ROOT) in RESERVED_LOWER
}
