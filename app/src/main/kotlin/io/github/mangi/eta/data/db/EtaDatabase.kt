package io.github.mangi.eta.data.db

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import org.json.JSONObject

@Database(
    entities = [
        AgentTextChunkEntity::class,
        ConversationEntity::class,
        ConversationContextCheckpointEntity::class,
        ConversationMessageEntity::class,
        ConversationStateEntity::class,
        ProviderEntity::class,
        ProviderModelEntity::class,
        RuntimeResultEntity::class,
        RuntimeArchiveRunEntity::class,
        RuntimeArchiveEventEntity::class,
        RuntimeInFlightRunEntity::class,
        RuntimeInFlightEventEntity::class,
        SkillRegistryEntity::class,
        McpServerEntity::class,
        CharacterEntity::class,
        UserPersonaEntity::class,
        ScheduledTaskEntity::class,
        ScheduledTaskRunEntity::class,
        ConversationPlanEntity::class,
        ProjectEntity::class,
        SubagentSessionEntity::class,
        TokenUsageEntity::class,
        MindIngestWatermarkEntity::class,
        MindSuppressionTombstoneEntity::class,
        MindProactiveDispatchEntity::class,
    ],
    version = 45,
    exportSchema = false,
)
internal abstract class EtaDatabase : RoomDatabase() {
    abstract fun conversationDao(): ConversationDao
    abstract fun providerDao(): ProviderDao
    abstract fun runtimeRunDao(): RuntimeRunDao
    abstract fun skillDao(): SkillDao
    abstract fun mcpServerDao(): McpServerDao
    abstract fun characterDao(): CharacterDao
    abstract fun scheduledTaskDao(): ScheduledTaskDao
    abstract fun conversationPlanDao(): ConversationPlanDao
    abstract fun projectDao(): ProjectDao
    abstract fun subagentSessionDao(): SubagentSessionDao
    abstract fun tokenUsageDao(): TokenUsageDao
    abstract fun mindDao(): MindDao

    companion object {
        @Volatile
        private var instance: EtaDatabase? = null

        fun get(context: Context): EtaDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    EtaDatabase::class.java,
                    "eta.db",
                )
                    .addMigrations(
                        MIGRATION_6_7,
                        MIGRATION_7_8,
                        MIGRATION_8_9,
                        MIGRATION_9_10,
                        MIGRATION_10_11,
                        MIGRATION_11_12,
                        MIGRATION_12_13,
                        MIGRATION_13_14,
                        MIGRATION_14_15,
                        MIGRATION_15_16,
                        MIGRATION_16_17,
                        MIGRATION_17_18,
                        MIGRATION_18_19,
                        MIGRATION_19_20,
                        MIGRATION_20_21,
                        MIGRATION_21_22,
                        MIGRATION_22_23,
                        MIGRATION_23_24,
                        MIGRATION_24_25,
                        MIGRATION_25_26,
                        MIGRATION_26_27,
                        MIGRATION_27_28,
                        MIGRATION_28_29,
                        MIGRATION_29_30,
                        MIGRATION_30_31,
                        MIGRATION_31_32,
                        MIGRATION_32_33,
                        MIGRATION_33_34,
                        MIGRATION_34_35,
                        MIGRATION_35_36,
                        MIGRATION_36_37,
                        MIGRATION_37_38,
                        MIGRATION_38_39,
                        MIGRATION_39_40,
                        MIGRATION_40_41,
                        MIGRATION_41_42,
                        MIGRATION_42_43,
                        MIGRATION_43_44,
                        MIGRATION_44_45,
                    )
                    .addCallback(object : Callback() {
                        override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                            createTextChunkCleanup(db)
                            createSubagentCleanup(db)
                            createMindCleanup(db)
                        }
                        override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                            createTextChunkCleanup(db)
                            createSubagentCleanup(db)
                            createMindCleanup(db)
                        }
                    })
                    // v1–v5 没有迁移路径（2019 年的库），只对这几个起点允许清库重建；
                    // 6 以后任何缺迁移都应当炸出来，而不是在用户无感知的情况下删光数据。
                    .fallbackToDestructiveMigrationFrom(true, 1, 2, 3, 4, 5)
                    .build()
                    .also { instance = it }
            }

        @VisibleForTesting
        internal fun closeForTests() {
            synchronized(this) {
                instance?.close()
                instance = null
            }
        }

        internal val MIGRATION_19_20 = Migration(19, 20) { database ->
            database.execSQL("ALTER TABLE conversation_context_checkpoints ADD COLUMN journal_json TEXT NOT NULL DEFAULT ''")
            database.execSQL("ALTER TABLE runtime_inflight_runs ADD COLUMN transcript_json TEXT NOT NULL DEFAULT '[]'")
            database.execSQL("CREATE TABLE IF NOT EXISTS agent_text_chunks (" +
                "owner_table TEXT NOT NULL, owner_id TEXT NOT NULL, field TEXT NOT NULL, " +
                "chunk_index INTEGER NOT NULL, content TEXT NOT NULL, " +
                "PRIMARY KEY(owner_table, owner_id, field, chunk_index))")
            database.execSQL("UPDATE conversation_context_checkpoints SET journal_json = history_json")
            HistoryPayloadMigration.migrate(database)
            createTextChunkCleanup(database)
        }

        internal val MIGRATION_20_21 = Migration(20, 21) { database ->
            database.execSQL("ALTER TABLE conversations ADD COLUMN roleplay_json TEXT NOT NULL DEFAULT ''")
            database.execSQL("ALTER TABLE conversations ADD COLUMN revisions_json TEXT NOT NULL DEFAULT ''")
            listOf("runtime_results", "runtime_archive_runs", "runtime_inflight_runs").forEach { table ->
                database.execSQL("ALTER TABLE $table ADD COLUMN rewrite_target_message_id TEXT")
            }
            database.execSQL("CREATE TABLE IF NOT EXISTS roleplay_characters (" +
                "id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, card_json TEXT NOT NULL, " +
                "avatar_path TEXT, archived INTEGER NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)")
            database.execSQL("CREATE TABLE IF NOT EXISTS roleplay_user_persona (" +
                "id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, description TEXT NOT NULL)")
            createTextChunkCleanup(database)
        }

        internal val MIGRATION_21_22 = Migration(21, 22) { database ->
            database.execSQL("ALTER TABLE conversations ADD COLUMN model_id TEXT")
        }

        internal val MIGRATION_22_23 = Migration(22, 23) { database ->
            database.execSQL("ALTER TABLE model_providers ADD COLUMN auth_mode TEXT NOT NULL DEFAULT 'api_key'")
        }

        internal val MIGRATION_23_24 = Migration(23, 24) { database ->
            database.execSQL("ALTER TABLE conversations ADD COLUMN is_pinned INTEGER NOT NULL DEFAULT 0")
        }

        internal val MIGRATION_24_25 = Migration(24, 25) { database ->
            database.execSQL("ALTER TABLE conversation_messages ADD COLUMN step_count INTEGER")
            database.execSQL("ALTER TABLE conversation_messages ADD COLUMN llm_ms INTEGER")
            database.execSQL("ALTER TABLE conversation_messages ADD COLUMN tool_ms INTEGER")
            database.execSQL("ALTER TABLE conversation_messages ADD COLUMN ttft_ms INTEGER")
            database.execSQL("ALTER TABLE conversation_messages ADD COLUMN ttft_steps INTEGER")
            database.execSQL("ALTER TABLE conversation_messages ADD COLUMN decode_ms INTEGER")
            database.execSQL("ALTER TABLE conversation_messages ADD COLUMN decode_tokens INTEGER")
        }

        internal val MIGRATION_25_26 = Migration(25, 26) { database ->
            database.execSQL("ALTER TABLE conversation_messages ADD COLUMN cache_write_tokens INTEGER")
            database.execSQL("ALTER TABLE conversation_messages ADD COLUMN compaction_archive_id TEXT")
        }

        /** MCP：把目录截断原因记到库里，设置页据此解释"为什么工具没同步全"。 */
        internal val MIGRATION_26_27 = Migration(26, 27) { database ->
            database.execSQL("ALTER TABLE mcp_servers ADD COLUMN tools_truncation_reason TEXT")
        }

        internal val MIGRATION_27_28 = Migration(27, 28) { database ->
            database.execSQL("ALTER TABLE model_providers ADD COLUMN vertex_project TEXT NOT NULL DEFAULT ''")
            database.execSQL("ALTER TABLE model_providers ADD COLUMN vertex_location TEXT NOT NULL DEFAULT 'global'")
        }

        internal val MIGRATION_28_29 = Migration(28, 29) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS scheduled_tasks (" +
                    "id TEXT NOT NULL PRIMARY KEY, " +
                    "name TEXT NOT NULL, " +
                    "prompt TEXT NOT NULL, " +
                    "enabled INTEGER NOT NULL, " +
                    "trigger_kind TEXT NOT NULL, " +
                    "schedule_json TEXT NOT NULL, " +
                    "misfire_policy TEXT NOT NULL, " +
                    "misfire_window_minutes INTEGER NOT NULL, " +
                    "quiet_hours_json TEXT NOT NULL, " +
                    "delivery_mode TEXT NOT NULL, " +
                    "session_mode TEXT NOT NULL, " +
                    "dedicated_conversation_key TEXT, " +
                    "model_id TEXT, " +
                    "reasoning_effort TEXT, " +
                    "capabilities_json TEXT NOT NULL, " +
                    "timeout_seconds INTEGER NOT NULL, " +
                    "memo TEXT NOT NULL, " +
                    "memo_updated_at INTEGER NOT NULL, " +
                    "next_run_at INTEGER, " +
                    "last_run_at INTEGER, " +
                    "last_status TEXT, " +
                    "last_summary TEXT NOT NULL, " +
                    "consecutive_failures INTEGER NOT NULL, " +
                    "auto_disabled_reason TEXT, " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_scheduled_tasks_enabled_next_run_at " +
                    "ON scheduled_tasks (enabled, next_run_at)"
            )
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS scheduled_task_runs (" +
                    "id TEXT NOT NULL PRIMARY KEY, " +
                    "task_id TEXT NOT NULL, " +
                    "trigger_source TEXT NOT NULL, " +
                    "scheduled_for_at INTEGER, " +
                    "started_at INTEGER NOT NULL, " +
                    "finished_at INTEGER, " +
                    "status TEXT NOT NULL, " +
                    "summary TEXT NOT NULL, " +
                    "notified INTEGER NOT NULL, " +
                    "archive_conversation_key TEXT, " +
                    "model_label TEXT NOT NULL, " +
                    "FOREIGN KEY(task_id) REFERENCES scheduled_tasks(id) ON DELETE CASCADE)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_scheduled_task_runs_task_id_started_at " +
                    "ON scheduled_task_runs (task_id, started_at)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_scheduled_task_runs_status " +
                    "ON scheduled_task_runs (status)"
            )
        }

        internal val MIGRATION_29_30 = Migration(29, 30) { database ->
            database.execSQL(
                "ALTER TABLE scheduled_tasks ADD COLUMN show_running_notification INTEGER NOT NULL DEFAULT 0"
            )
        }

        /** MCP：stdio 传输与命令行；从上游 4.0.0 的 30 起顺延补齐本分支的连接器配置。 */
        internal val MIGRATION_30_31 = Migration(30, 31) { database ->
            database.execSQL("ALTER TABLE mcp_servers ADD COLUMN transport TEXT NOT NULL DEFAULT 'http'")
            database.execSQL("ALTER TABLE mcp_servers ADD COLUMN command_line TEXT NOT NULL DEFAULT ''")
        }

        /** MCP：stdio 子进程的运行环境，默认安卓原生。 */
        internal val MIGRATION_31_32 = Migration(31, 32) { database ->
            database.execSQL("ALTER TABLE mcp_servers ADD COLUMN process_host TEXT NOT NULL DEFAULT 'native'")
        }

        /** MCP：连接器需要自定义请求头（腾讯文档原始 Authorization、飞书 X-Lark-MCP-*），库里只存头名。 */
        internal val MIGRATION_32_33 = Migration(32, 33) { database ->
            database.execSQL(
                "ALTER TABLE mcp_servers ADD COLUMN custom_header_names_json TEXT NOT NULL DEFAULT '[]'"
            )
            database.execSQL("ALTER TABLE mcp_servers ADD COLUMN url_key_param TEXT NOT NULL DEFAULT ''")
        }

        /** MCP：记下同步失败的原因与 initialize 用法说明，让设置页能解释"工具为什么没更新"。 */
        internal val MIGRATION_33_34 = Migration(33, 34) { database ->
            database.execSQL("ALTER TABLE mcp_servers ADD COLUMN last_sync_error TEXT")
            database.execSQL("ALTER TABLE mcp_servers ADD COLUMN last_sync_error_at INTEGER")
            database.execSQL("ALTER TABLE mcp_servers ADD COLUMN server_instructions TEXT")
        }

        /** 定时任务：本分支的固定时刻/倒计时/事件触发列，与上游排期表共用同一条记录。 */
        internal val MIGRATION_34_35 = Migration(34, 35) { database ->
            database.execSQL("ALTER TABLE scheduled_tasks ADD COLUMN title TEXT NOT NULL DEFAULT ''")
            database.execSQL("ALTER TABLE scheduled_tasks ADD COLUMN kind TEXT NOT NULL DEFAULT ''")
            database.execSQL("ALTER TABLE scheduled_tasks ADD COLUMN fixed_time TEXT")
            database.execSQL("ALTER TABLE scheduled_tasks ADD COLUMN countdown_minutes INTEGER")
            database.execSQL("ALTER TABLE scheduled_tasks ADD COLUMN repeat_daily INTEGER NOT NULL DEFAULT 0")
            database.execSQL("ALTER TABLE scheduled_tasks ADD COLUMN repeat_minutes INTEGER")
            database.execSQL("ALTER TABLE scheduled_tasks ADD COLUMN trigger_event TEXT")
            database.execSQL("ALTER TABLE scheduled_tasks ADD COLUMN event_package TEXT")
            database.execSQL("ALTER TABLE scheduled_tasks ADD COLUMN event_keyword TEXT")
            database.execSQL("ALTER TABLE scheduled_tasks ADD COLUMN next_at INTEGER")
            database.execSQL("ALTER TABLE scheduled_tasks ADD COLUMN last_error TEXT")
        }

        /** 长任务计划账：每个会话一份，随会话级联删除。 */
        internal val MIGRATION_35_36 = Migration(35, 36) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS conversation_plan (" +
                    "conversation_id TEXT NOT NULL PRIMARY KEY, " +
                    "plan_json TEXT NOT NULL, " +
                    "updated_at INTEGER NOT NULL, " +
                    "FOREIGN KEY(conversation_id) REFERENCES conversations(id) ON DELETE CASCADE)"
            )
        }

        /**
         * 4.0.0 合并改了表结构却沿用 36，导致旧库与已按新结构建库的 36 都无法通过 Room 校验。
         *
         * 这里把定时任务表彻底换成上游结构：旧分支的固定时刻/倒计时/事件列全部退役，
         * 原有任务按语义折算成上游 `trigger_kind` + `schedule_json`（事件触发继续保留），
         * 运行历史随表一起重建，不丢数据。
         */
        internal val MIGRATION_36_37 = Migration(36, 37) { database ->
            fun hasColumn(table: String, column: String): Boolean =
                database.query("PRAGMA table_info(`$table`)").use { cursor ->
                    val nameIndex = cursor.getColumnIndex("name")
                    var found = false
                    while (cursor.moveToNext()) {
                        if (cursor.getString(nameIndex) == column) {
                            found = true
                            break
                        }
                    }
                    found
                }

            fun tableExists(table: String): Boolean =
                database.query(
                    "SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?",
                    arrayOf<Any?>(table),
                ).use { it.moveToFirst() }

            fun addColumn(table: String, column: String, definition: String) {
                if (tableExists(table) && !hasColumn(table, column)) {
                    database.execSQL("ALTER TABLE `$table` ADD COLUMN `$column` $definition")
                }
            }

            addColumn("mcp_servers", "tools_truncation_reason", "TEXT")
            addColumn("model_providers", "vertex_project", "TEXT NOT NULL DEFAULT ''")
            addColumn("model_providers", "vertex_location", "TEXT NOT NULL DEFAULT 'global'")

            val hasLegacyScheduleColumns =
                hasColumn("scheduled_tasks", "title") ||
                    hasColumn("scheduled_tasks", "kind") ||
                    hasColumn("scheduled_tasks", "next_at")
            if (hasLegacyScheduleColumns) {
                rebuildScheduledTasksFromLegacy(database)
            } else {
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_scheduled_tasks_enabled_next_run_at " +
                        "ON scheduled_tasks(enabled, next_run_at)"
                )
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS scheduled_task_runs (" +
                        "id TEXT NOT NULL, " +
                        "task_id TEXT NOT NULL, " +
                        "trigger_source TEXT NOT NULL, " +
                        "scheduled_for_at INTEGER, " +
                        "started_at INTEGER NOT NULL, " +
                        "finished_at INTEGER, " +
                        "status TEXT NOT NULL, " +
                        "summary TEXT NOT NULL, " +
                        "notified INTEGER NOT NULL, " +
                        "archive_conversation_key TEXT, " +
                        "model_label TEXT NOT NULL, " +
                        "PRIMARY KEY(id), " +
                        "FOREIGN KEY(task_id) REFERENCES scheduled_tasks(id) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE)"
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_scheduled_task_runs_task_id_started_at " +
                        "ON scheduled_task_runs(task_id, started_at)"
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_scheduled_task_runs_status " +
                        "ON scheduled_task_runs(status)"
                )
            }
        }

        private const val SCHEDULED_TASKS_V37_COLUMNS =
            "id, name, prompt, enabled, trigger_kind, schedule_json, misfire_policy, " +
                "misfire_window_minutes, quiet_hours_json, delivery_mode, show_running_notification, " +
                "session_mode, dedicated_conversation_key, model_id, reasoning_effort, " +
                "capabilities_json, timeout_seconds, memo, memo_updated_at, next_run_at, " +
                "last_run_at, last_status, last_summary, consecutive_failures, " +
                "auto_disabled_reason, created_at, updated_at"

        internal val MIGRATION_37_38 = Migration(37, 38) { database ->
            database.execSQL("ALTER TABLE conversations ADD COLUMN role_id TEXT")
            database.execSQL("ALTER TABLE scheduled_tasks ADD COLUMN role_id TEXT")
        }

        internal val MIGRATION_38_39 = Migration(38, 39) { database ->
            database.execSQL("ALTER TABLE scheduled_tasks ADD COLUMN plugin_owner_id TEXT")
            database.execSQL("ALTER TABLE scheduled_tasks ADD COLUMN plugin_activation_generation INTEGER")
        }

        internal val MIGRATION_39_40 = Migration(39, 40) { database ->
            database.execSQL("ALTER TABLE conversations ADD COLUMN workflow_states_json TEXT NOT NULL DEFAULT '{}'")
        }

        /** Conversation workflow selection is a stable binding, independent of plugin activation. */
        internal val MIGRATION_40_41 = Migration(40, 41) { database ->
            database.execSQL("ALTER TABLE conversations ADD COLUMN workflow_id TEXT")
        }

        /** 上游 4.0.1：项目工作区与子智能体会话持久化，保留本分支的 role/workflow 列。 */
        internal val MIGRATION_41_42 = Migration(41, 42) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS projects (" +
                    "id TEXT NOT NULL PRIMARY KEY, " +
                    "name TEXT NOT NULL, " +
                    "instructions TEXT NOT NULL, " +
                    "working_dir_kind TEXT NOT NULL DEFAULT 'none', " +
                    "working_dir_path TEXT, " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL)"
            )
            database.execSQL("ALTER TABLE conversations ADD COLUMN project_id TEXT")
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_conversations_project_id ON conversations (project_id)"
            )
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS subagent_sessions (" +
                    "id TEXT NOT NULL, " +
                    "session_scope_key TEXT NOT NULL, " +
                    "subagent_id TEXT NOT NULL, " +
                    "profile_name TEXT NOT NULL DEFAULT 'explore', " +
                    "agent_id TEXT, " +
                    "conversation_id TEXT, " +
                    "parent_tool_call_id TEXT NOT NULL, " +
                    "description TEXT NOT NULL, " +
                    "prompt TEXT NOT NULL, " +
                    "readonly_mode INTEGER NOT NULL, " +
                    "forked_context INTEGER NOT NULL, " +
                    "model_id TEXT NOT NULL, " +
                    "model_display_name TEXT NOT NULL, " +
                    "status TEXT NOT NULL, " +
                    "stop_reason TEXT NOT NULL, " +
                    "transcript_json TEXT NOT NULL, " +
                    "steps_json TEXT NOT NULL, " +
                    "output_text TEXT NOT NULL, " +
                    "error_text TEXT, " +
                    "usage_json TEXT NOT NULL, " +
                    "total_tool_steps INTEGER NOT NULL, " +
                    "has_sensitive_reads INTEGER NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL, " +
                    "PRIMARY KEY(id))"
            )
            database.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS index_subagent_sessions_session_scope_key_subagent_id " +
                    "ON subagent_sessions(session_scope_key, subagent_id)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_subagent_sessions_conversation_id " +
                    "ON subagent_sessions(conversation_id)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_subagent_sessions_updated_at " +
                    "ON subagent_sessions(updated_at)"
            )
            createSubagentCleanup(database)
        }

        /** 上游 4.0.1/4.0.2：模型级输出上限、思考字段与协议/地址覆写；同时补持久化本分支的免费标记。 */
        internal val MIGRATION_42_43 = Migration(42, 43) { database ->
            fun hasColumn(column: String): Boolean =
                database.query("PRAGMA table_info(`provider_models`)").use { cursor ->
                    val nameIndex = cursor.getColumnIndex("name")
                    var found = false
                    while (cursor.moveToNext()) {
                        if (cursor.getString(nameIndex) == column) {
                            found = true
                            break
                        }
                    }
                    found
                }

            fun addColumn(column: String, definition: String) {
                if (!hasColumn(column)) {
                    database.execSQL("ALTER TABLE provider_models ADD COLUMN `$column` $definition")
                }
            }

            addColumn("free_tier", "INTEGER")
            addColumn("max_output_tokens", "INTEGER")
            addColumn("max_output_tokens_override", "INTEGER")
            addColumn("reasoning_field", "TEXT")
            addColumn("api_protocol_override", "TEXT")
            addColumn("base_url_override", "TEXT")
        }

        /** Token 用量账本：给全局用量看板提供按日、按模型聚合的持久化数据。 */
        internal val MIGRATION_43_44 = Migration(43, 44) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS `token_usage_ledger` (" +
                    "`entry_key` TEXT NOT NULL, " +
                    "`conversation_id` TEXT NOT NULL, " +
                    "`conversation_title` TEXT NOT NULL, " +
                    "`message_id` TEXT NOT NULL, " +
                    "`provider_id` TEXT NOT NULL, " +
                    "`provider_name` TEXT NOT NULL, " +
                    "`model_id` TEXT NOT NULL, " +
                    "`model_name` TEXT NOT NULL, " +
                    "`request_kind` TEXT NOT NULL, " +
                    "`input_tokens` INTEGER NOT NULL, " +
                    "`output_tokens` INTEGER NOT NULL, " +
                    "`reasoning_tokens` INTEGER NOT NULL, " +
                    "`cached_tokens` INTEGER NOT NULL, " +
                    "`cache_write_tokens` INTEGER NOT NULL, " +
                    "`context_tokens` INTEGER NOT NULL, " +
                    "`step_count` INTEGER NOT NULL, " +
                    "`llm_ms` INTEGER NOT NULL, " +
                    "`tool_ms` INTEGER NOT NULL, " +
                    "`ttft_ms` INTEGER NOT NULL, " +
                    "`ttft_steps` INTEGER NOT NULL, " +
                    "`decode_ms` INTEGER NOT NULL, " +
                    "`decode_tokens` INTEGER NOT NULL, " +
                    "`timestamp_ms` INTEGER NOT NULL, " +
                    "`day_key` TEXT NOT NULL, " +
                    "PRIMARY KEY(`entry_key`))"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_token_usage_ledger_day_key` " +
                    "ON `token_usage_ledger` (`day_key`)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_token_usage_ledger_conversation_id` " +
                    "ON `token_usage_ledger` (`conversation_id`)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_token_usage_ledger_timestamp_ms` " +
                    "ON `token_usage_ledger` (`timestamp_ms`)"
            )
        }

        private fun createSubagentCleanup(database: androidx.sqlite.db.SupportSQLiteDatabase) {
            val exists = database.query(
                "SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?",
                arrayOf("subagent_sessions"),
            ).use { it.moveToFirst() }
            if (!exists) return
            database.execSQL(
                "CREATE TRIGGER IF NOT EXISTS conversations_subagent_cleanup AFTER DELETE ON conversations " +
                    "BEGIN DELETE FROM subagent_sessions WHERE conversation_id = OLD.id OR session_scope_key = OLD.id; END"
            )
        }

        private const val SCHEDULED_TASK_RUNS_V37_COLUMNS =
            "id, task_id, trigger_source, scheduled_for_at, started_at, finished_at, " +
                "status, summary, notified, archive_conversation_key, model_label"

        private const val DEFAULT_CAPABILITIES_JSON =
            "{\"browserTools\":true,\"deviceReadTools\":true,\"deviceActionTools\":false," +
                "\"terminalTools\":true,\"mcpTools\":true,\"guiTools\":false}"

        private const val DEFAULT_QUIET_HOURS_JSON =
            "{\"enabled\":false,\"startHour\":23,\"startMinute\":0,\"endHour\":7,\"endMinute\":30}"

        /**
         * 旧库（v36）的定时任务表同时带着上游列与分支自建的固定时刻/倒计时/事件列。
         * 这里重建为纯上游结构：先把旧表改名避开同名索引，再按语义折算每一行。
         */
        private fun rebuildScheduledTasksFromLegacy(database: androidx.sqlite.db.SupportSQLiteDatabase) {
            val nowMs = System.currentTimeMillis()
            val converted = mutableListOf<Array<Any?>>()
            database.query("SELECT * FROM scheduled_tasks").use { cursor ->
                fun column(name: String): Int = cursor.getColumnIndex(name)
                fun text(name: String): String? =
                    column(name).takeIf { it >= 0 && !cursor.isNull(it) }?.let { cursor.getString(it) }
                fun long(name: String): Long? =
                    column(name).takeIf { it >= 0 && !cursor.isNull(it) }?.let { cursor.getLong(it) }
                fun int(name: String): Int? =
                    column(name).takeIf { it >= 0 && !cursor.isNull(it) }?.let { cursor.getInt(it) }

                while (cursor.moveToNext()) {
                    val id = text("id") ?: continue
                    val prompt = text("prompt").orEmpty()
                    val title = text("name")?.takeIf { it.isNotBlank() }
                        ?: text("title").orEmpty()
                    val name = title.ifBlank { prompt.take(40) }.ifBlank { "定时任务" }
                    val triggerKindRaw = text("trigger_kind").orEmpty()
                    val scheduleJsonRaw = text("schedule_json").orEmpty()
                    val legacyKind = text("kind").orEmpty()
                    val legacyNextAt = long("next_at")
                    val storedNextRunAt = long("next_run_at")

                    val (triggerKind, scheduleJson, nextRunAt) = when {
                        triggerKindRaw.isNotBlank() && scheduleJsonRaw.isNotBlank() ->
                            Triple(triggerKindRaw, scheduleJsonRaw, storedNextRunAt)
                        legacyKind == "event" -> Triple(
                            "event",
                            JSONObject()
                                .put("kind", "event")
                                .put("eventKey", text("trigger_event").orEmpty())
                                .put("eventPackage", text("event_package").orEmpty())
                                .put("eventKeyword", text("event_keyword").orEmpty())
                                .toString(),
                            null,
                        )
                        legacyKind == "fixed_time" -> {
                            val (hour, minute) = parseLegacyClock(text("fixed_time")) ?: (9 to 0)
                            if ((int("repeat_daily") ?: 0) != 0) {
                                Triple(
                                    "daily",
                                    JSONObject()
                                        .put("kind", "daily")
                                        .put("hour", hour)
                                        .put("minute", minute)
                                        .toString(),
                                    legacyNextAt ?: nextClockOccurrence(hour, minute, nowMs),
                                )
                            } else {
                                val at = legacyNextAt ?: nextClockOccurrence(hour, minute, nowMs)
                                Triple(
                                    "once",
                                    JSONObject().put("kind", "once").put("triggerAtEpochMs", at).toString(),
                                    at,
                                )
                            }
                        }
                        legacyKind == "countdown" -> {
                            val repeatMinutes = int("repeat_minutes")
                            if (repeatMinutes != null) {
                                val minutes = repeatMinutes.coerceAtLeast(5)
                                val next = legacyNextAt ?: (nowMs + minutes * 60_000L)
                                Triple(
                                    "interval",
                                    JSONObject()
                                        .put("kind", "interval")
                                        .put("intervalMinutes", minutes)
                                        .toString(),
                                    next,
                                )
                            } else {
                                val minutes = (int("countdown_minutes") ?: 60).coerceIn(1, 1440)
                                val at = legacyNextAt ?: (nowMs + minutes * 60_000L)
                                Triple(
                                    "once",
                                    JSONObject().put("kind", "once").put("triggerAtEpochMs", at).toString(),
                                    at,
                                )
                            }
                        }
                        else -> Triple(
                            triggerKindRaw.ifBlank { "daily" },
                            scheduleJsonRaw.ifBlank {
                                JSONObject().put("kind", "daily").put("hour", 9).put("minute", 0).toString()
                            },
                            storedNextRunAt,
                        )
                    }

                    val lastStatus = when (val raw = text("last_status")) {
                        "done" -> "delivered"
                        "running", "delivered", "no_change", "skipped", "failed", "timeout", "cancelled" -> raw
                        else -> null
                    }
                    val misfireWindow = (int("misfire_window_minutes") ?: 0)
                        .takeIf { it > 0 } ?: 180
                    val timeout = (int("timeout_seconds") ?: 0)
                        .takeIf { it in 30..1800 } ?: 300

                    converted += arrayOf<Any?>(
                        id,
                        name,
                        prompt,
                        if ((int("enabled") ?: 1) != 0) 1 else 0,
                        triggerKind,
                        scheduleJson,
                        text("misfire_policy").orEmpty().ifBlank { "run_once_within_window" },
                        misfireWindow,
                        text("quiet_hours_json").orEmpty().ifBlank { DEFAULT_QUIET_HOURS_JSON },
                        text("delivery_mode").orEmpty().ifBlank { "always" },
                        int("show_running_notification") ?: 0,
                        text("session_mode").orEmpty().ifBlank { "isolated" },
                        text("dedicated_conversation_key"),
                        text("model_id"),
                        text("reasoning_effort"),
                        text("capabilities_json").orEmpty().ifBlank { DEFAULT_CAPABILITIES_JSON },
                        timeout,
                        text("memo").orEmpty(),
                        long("memo_updated_at") ?: 0L,
                        nextRunAt,
                        long("last_run_at"),
                        lastStatus,
                        text("last_summary").orEmpty().ifBlank { text("last_error").orEmpty() },
                        int("consecutive_failures") ?: 0,
                        text("auto_disabled_reason"),
                        long("created_at") ?: nowMs,
                        long("updated_at") ?: nowMs,
                    )
                }
            }

            fun tableExists(name: String): Boolean =
                database.query(
                    "SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?",
                    arrayOf<Any?>(name),
                ).use { it.moveToFirst() }

            database.execSQL("ALTER TABLE scheduled_tasks RENAME TO scheduled_tasks_legacy")
            database.execSQL("DROP INDEX IF EXISTS index_scheduled_tasks_enabled_next_run_at")
            database.execSQL(
                "CREATE TABLE scheduled_tasks (" +
                    "id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, prompt TEXT NOT NULL, " +
                    "enabled INTEGER NOT NULL, trigger_kind TEXT NOT NULL, schedule_json TEXT NOT NULL, " +
                    "misfire_policy TEXT NOT NULL, misfire_window_minutes INTEGER NOT NULL, " +
                    "quiet_hours_json TEXT NOT NULL, delivery_mode TEXT NOT NULL, " +
                    "show_running_notification INTEGER NOT NULL DEFAULT 0, session_mode TEXT NOT NULL, " +
                    "dedicated_conversation_key TEXT, model_id TEXT, reasoning_effort TEXT, " +
                    "capabilities_json TEXT NOT NULL, timeout_seconds INTEGER NOT NULL, " +
                    "memo TEXT NOT NULL, memo_updated_at INTEGER NOT NULL, next_run_at INTEGER, " +
                    "last_run_at INTEGER, last_status TEXT, last_summary TEXT NOT NULL, " +
                    "consecutive_failures INTEGER NOT NULL, auto_disabled_reason TEXT, " +
                    "created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)"
            )

            val hadRuns = tableExists("scheduled_task_runs")
            database.execSQL("DROP TABLE IF EXISTS scheduled_task_runs_new")
            database.execSQL(
                "CREATE TABLE scheduled_task_runs_new (" +
                    "id TEXT NOT NULL PRIMARY KEY, task_id TEXT NOT NULL, trigger_source TEXT NOT NULL, " +
                    "scheduled_for_at INTEGER, started_at INTEGER NOT NULL, finished_at INTEGER, " +
                    "status TEXT NOT NULL, summary TEXT NOT NULL, notified INTEGER NOT NULL, " +
                    "archive_conversation_key TEXT, model_label TEXT NOT NULL, " +
                    "FOREIGN KEY(task_id) REFERENCES scheduled_tasks(id) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)"
            )
            if (hadRuns) {
                database.execSQL(
                    "INSERT INTO scheduled_task_runs_new ($SCHEDULED_TASK_RUNS_V37_COLUMNS) " +
                        "SELECT $SCHEDULED_TASK_RUNS_V37_COLUMNS FROM scheduled_task_runs"
                )
                database.execSQL("DROP TABLE scheduled_task_runs")
            }
            database.execSQL("ALTER TABLE scheduled_task_runs_new RENAME TO scheduled_task_runs")
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_scheduled_task_runs_task_id_started_at " +
                    "ON scheduled_task_runs(task_id, started_at)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_scheduled_task_runs_status " +
                    "ON scheduled_task_runs(status)"
            )

            val placeholders = SCHEDULED_TASKS_V37_COLUMNS.split(',').joinToString(", ") { "?" }
            converted.forEach { args ->
                database.execSQL(
                    "INSERT INTO scheduled_tasks ($SCHEDULED_TASKS_V37_COLUMNS) VALUES ($placeholders)",
                    args,
                )
            }

            database.execSQL("DROP TABLE scheduled_tasks_legacy")
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_scheduled_tasks_enabled_next_run_at " +
                    "ON scheduled_tasks(enabled, next_run_at)"
            )
        }

        private fun parseLegacyClock(raw: String?): Pair<Int, Int>? {
            val parts = raw?.trim()?.split(':') ?: return null
            if (parts.size != 2) return null
            val hour = parts[0].toIntOrNull() ?: return null
            val minute = parts[1].toIntOrNull() ?: return null
            if (hour !in 0..23 || minute !in 0..59) return null
            return hour to minute
        }

        private fun nextClockOccurrence(hour: Int, minute: Int, afterMs: Long): Long {
            val zone = java.time.ZoneId.systemDefault()
            val after = java.time.Instant.ofEpochMilli(afterMs).atZone(zone)
            var target = after.toLocalDate().atTime(hour, minute).atZone(zone)
            if (!target.toInstant().isAfter(after.toInstant())) target = target.plusDays(1)
            return target.toInstant().toEpochMilli()
        }

        private fun createTextChunkCleanup(database: androidx.sqlite.db.SupportSQLiteDatabase) {
            mapOf("runtime_results" to "run_id", "runtime_archive_runs" to "archive_run_id",
                "runtime_inflight_runs" to "run_id", "conversation_context_checkpoints" to "conversation_id",
                "conversation_messages" to "id", "conversations" to "id",
                "mcp_servers" to "id")
                .plus(if (database.version >= 21 || database.query(
                    "SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'roleplay_characters'"
                ).use { it.moveToFirst() }) mapOf("roleplay_characters" to "id", "roleplay_user_persona" to "id") else emptyMap())
                .forEach { (table, key) ->
                    database.execSQL("CREATE TRIGGER IF NOT EXISTS ${table}_text_cleanup AFTER DELETE ON $table " +
                        "BEGIN DELETE FROM agent_text_chunks WHERE owner_table = '$table' AND owner_id = OLD.$key; END")
                }
        }

        internal val MIGRATION_18_19 = Migration(18, 19) { database ->
            listOf("runtime_results", "runtime_archive_runs", "runtime_inflight_runs").forEach { table ->
                database.execSQL("ALTER TABLE $table ADD COLUMN context_snapshot_json TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE $table ADD COLUMN operation TEXT NOT NULL DEFAULT 'chat'")
            }
        }

        internal val MIGRATION_6_7 = Migration(6, 7) { database ->
            database.execSQL(
                "ALTER TABLE runtime_results ADD COLUMN transcript_json TEXT NOT NULL DEFAULT '[]'"
            )
            database.execSQL(
                "ALTER TABLE runtime_archive_runs ADD COLUMN transcript_json TEXT NOT NULL DEFAULT '[]'"
            )
        }

        internal val MIGRATION_16_17 = Migration(16, 17) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS mcp_servers (" +
                    "id TEXT NOT NULL, " +
                    "name TEXT NOT NULL, " +
                    "url TEXT NOT NULL, " +
                    "enabled INTEGER NOT NULL, " +
                    "protocol_mode TEXT NOT NULL, " +
                    "authorization_type TEXT NOT NULL, " +
                    "tools_json TEXT NOT NULL, " +
                    "enabled_tool_names_json TEXT NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "sort_order INTEGER NOT NULL, " +
                    "last_refreshed_at INTEGER, " +
                    "last_protocol_version TEXT, " +
                    "PRIMARY KEY(id))"
            )
        }

        internal val MIGRATION_17_18 = Migration(17, 18) { database ->
            database.execSQL("ALTER TABLE mcp_servers ADD COLUMN tools_expire_at INTEGER")
        }

        internal val MIGRATION_7_8 = Migration(7, 8) { database ->
            database.execSQL(
                "ALTER TABLE conversations ADD COLUMN " +
                    "applied_runtime_run_ids_json TEXT NOT NULL DEFAULT '[]'"
            )
        }

        internal val MIGRATION_8_9 = Migration(8, 9) { database ->
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN source TEXT NOT NULL DEFAULT 'manual'"
            )
            database.execSQL(
                "UPDATE provider_models SET source = 'catalog' WHERE is_built_in = 1"
            )
            // 旧版“添加自定义模型”会在打开编辑框时提前落下一条空记录。
            database.execSQL("DELETE FROM provider_models WHERE TRIM(model_id) = ''")
            // 只清理由旧版“新建对话”产生、且用户从未真正使用或命名过的占位记录。
            database.execSQL(
                "DELETE FROM conversations " +
                    "WHERE title = '新对话' " +
                    "AND TRIM(history_json) = '[]' " +
                    "AND TRIM(applied_runtime_run_ids_json) = '[]' " +
                    "AND NOT EXISTS (" +
                    "SELECT 1 FROM conversation_messages " +
                    "WHERE conversation_messages.conversation_id = conversations.id)"
            )
            database.execSQL(
                "DELETE FROM conversation_state WHERE selected_conversation_id NOT IN " +
                    "(SELECT id FROM conversations)"
            )
        }

        internal val MIGRATION_9_10 = Migration(9, 10) { database ->
            database.execSQL(
                "ALTER TABLE conversations ADD COLUMN " +
                    "reasoning_effort TEXT NOT NULL DEFAULT 'default'"
            )
            database.execSQL(
                "UPDATE conversations SET reasoning_effort = " +
                    "CASE WHEN thinking_enabled = 1 THEN 'default' ELSE 'off' END"
            )
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN " +
                    "reasoning_capabilities_json TEXT NOT NULL DEFAULT 'null'"
            )
        }

        internal val MIGRATION_10_11 = Migration(10, 11) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS conversation_context_checkpoints (" +
                    "conversation_id TEXT NOT NULL, " +
                    "history_json TEXT NOT NULL, " +
                    "PRIMARY KEY(conversation_id), " +
                    "FOREIGN KEY(conversation_id) REFERENCES conversations(id) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)"
            )
            database.execSQL(
                "INSERT INTO conversation_context_checkpoints (conversation_id, history_json) " +
                    "SELECT id, history_json FROM conversations"
            )
            // SQL 内搬移完整正文；后续分块迁移负责行大小，不能因旧字段过大丢弃历史。
            database.execSQL("UPDATE conversations SET history_json = '[]'")
        }

        internal val MIGRATION_11_12 = Migration(11, 12) { database ->
            database.execSQL(
                "ALTER TABLE conversation_messages ADD COLUMN " +
                    "is_edited INTEGER NOT NULL DEFAULT 0"
            )
        }

        internal val MIGRATION_12_13 = Migration(12, 13) { database ->
            database.execSQL(
                "ALTER TABLE model_providers ADD COLUMN " +
                    "hosted_web_search_enabled INTEGER NOT NULL DEFAULT 0"
            )
        }

        internal val MIGRATION_13_14 = Migration(13, 14) { database ->
            database.execSQL(
                "ALTER TABLE runtime_archive_runs ADD COLUMN " +
                    "user_image_previews_json TEXT NOT NULL DEFAULT '[]'"
            )
        }

        internal val MIGRATION_14_15 = Migration(14, 15) { database ->
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN context_window_override INTEGER"
            )
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN reasoning_override INTEGER"
            )
            database.execSQL(
                "ALTER TABLE provider_models ADD COLUMN " +
                    "reasoning_capabilities_override_json TEXT NOT NULL DEFAULT 'null'"
            )
        }

        internal val MIGRATION_15_16 = Migration(15, 16) { database ->
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS runtime_inflight_runs (" +
                    "run_id TEXT NOT NULL, " +
                    "owner_instance_id TEXT NOT NULL, " +
                    "handoff_id TEXT NOT NULL, " +
                    "handoff_source TEXT NOT NULL, " +
                    "handoff_payload TEXT NOT NULL, " +
                    "dismiss_entry_surface INTEGER NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL, " +
                    "PRIMARY KEY(run_id))"
            )
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS runtime_inflight_events (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "run_id TEXT NOT NULL, " +
                    "sort_index INTEGER NOT NULL, " +
                    "event_json TEXT NOT NULL, " +
                    "FOREIGN KEY(run_id) REFERENCES runtime_inflight_runs(run_id) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_runtime_inflight_events_run_id " +
                    "ON runtime_inflight_events(run_id)"
            )
            database.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS " +
                    "index_runtime_inflight_events_run_id_sort_index " +
                    "ON runtime_inflight_events(run_id, sort_index)"
            )
        }

        internal val MIGRATION_44_45 = Migration(44, 45) { database ->
            // Fork 的 44 版本库早于上游的 sources_json 列：升级到新版时必须补齐，否则 Room 校验失败。
            val messageColumns = database.query("PRAGMA table_info(conversation_messages)").use { cursor ->
                val names = mutableSetOf<String>()
                val nameIndex = cursor.getColumnIndex("name")
                while (cursor.moveToNext()) {
                    if (nameIndex >= 0) names += cursor.getString(nameIndex)
                }
                names
            }
            if ("sources_json" !in messageColumns) {
                database.execSQL(
                    "ALTER TABLE conversation_messages ADD COLUMN sources_json TEXT NOT NULL DEFAULT '[]'"
                )
            }
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS mind_ingest_watermarks (" +
                    "source_key TEXT NOT NULL, " +
                    "source_kind TEXT NOT NULL, " +
                    "conversation_id TEXT, " +
                    "last_timestamp_ms INTEGER NOT NULL, " +
                    "last_sort_index INTEGER NOT NULL, " +
                    "last_record_id TEXT NOT NULL, " +
                    "digest_sha256 TEXT NOT NULL, " +
                    "updated_at INTEGER NOT NULL, " +
                    "PRIMARY KEY(source_key))"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_mind_ingest_watermarks_conversation_id " +
                    "ON mind_ingest_watermarks(conversation_id)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_mind_ingest_watermarks_source_kind_updated_at " +
                    "ON mind_ingest_watermarks(source_kind, updated_at)"
            )
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS mind_suppression_tombstones (" +
                    "fingerprint_sha256 TEXT NOT NULL, " +
                    "scope TEXT NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "expires_at INTEGER NOT NULL, " +
                    "PRIMARY KEY(fingerprint_sha256))"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_mind_suppression_tombstones_expires_at " +
                    "ON mind_suppression_tombstones(expires_at)"
            )
            database.execSQL(
                "CREATE TABLE IF NOT EXISTS mind_proactive_dispatches (" +
                    "id TEXT NOT NULL, " +
                    "topic_key TEXT NOT NULL, " +
                    "title TEXT NOT NULL, " +
                    "preview TEXT NOT NULL, " +
                    "origin_summary TEXT NOT NULL, " +
                    "delivery_tier TEXT NOT NULL, " +
                    "status TEXT NOT NULL, " +
                    "archive_conversation_key TEXT, " +
                    "conversation_id TEXT, " +
                    "brief_slug TEXT, " +
                    "pending_action_json TEXT, " +
                    "notified INTEGER NOT NULL, " +
                    "created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL, " +
                    "resolved_at INTEGER, " +
                    "PRIMARY KEY(id))"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_mind_proactive_dispatches_status_created_at " +
                    "ON mind_proactive_dispatches(status, created_at)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_mind_proactive_dispatches_topic_key_created_at " +
                    "ON mind_proactive_dispatches(topic_key, created_at)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_mind_proactive_dispatches_archive_conversation_key " +
                    "ON mind_proactive_dispatches(archive_conversation_key)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_mind_proactive_dispatches_conversation_id " +
                    "ON mind_proactive_dispatches(conversation_id)"
            )
            database.execSQL(
                "CREATE INDEX IF NOT EXISTS index_mind_proactive_dispatches_brief_slug " +
                    "ON mind_proactive_dispatches(brief_slug)"
            )
            createMindCleanup(database)
        }

        private fun hasTable(database: androidx.sqlite.db.SupportSQLiteDatabase, name: String): Boolean =
            database.query(
                "SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?",
                arrayOf(name),
            ).use { it.moveToFirst() }

        private fun createMindCleanup(database: androidx.sqlite.db.SupportSQLiteDatabase) {
            if (!hasTable(database, "mind_ingest_watermarks")) return
            database.execSQL(
                "CREATE TRIGGER IF NOT EXISTS conversations_mind_watermark_cleanup AFTER DELETE ON conversations " +
                    "BEGIN DELETE FROM mind_ingest_watermarks " +
                    "WHERE conversation_id = OLD.id OR source_key = ('conv:' || OLD.id); END"
            )
        }

    }
}
