package io.github.mangi.eta.data.db

import android.app.Application
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * v36 旧库升级到 39：历史任务完成排期转换后保持宿主归属，不会被归给插件。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ScheduledTaskMigrationTest {
    @Test
    fun `migration 36 to 39 leaves historic tasks unowned`() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(DB_NAME)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(DB_NAME)
                .callback(object : SupportSQLiteOpenHelper.Callback(36) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE conversations (id TEXT NOT NULL PRIMARY KEY)")
                        db.execSQL(V36_SCHEDULED_TASKS_DDL)
                        db.execSQL(
                            "CREATE INDEX index_scheduled_tasks_enabled_next_run_at " +
                                "ON scheduled_tasks (enabled, next_run_at)",
                        )
                        db.execSQL(V36_RUNS_DDL)
                        db.execSQL(
                            "CREATE INDEX index_scheduled_task_runs_task_id_started_at " +
                                "ON scheduled_task_runs (task_id, started_at)",
                        )
                        db.execSQL(
                            "CREATE INDEX index_scheduled_task_runs_status ON scheduled_task_runs (status)",
                        )
                        db.execSQL(INSERT_DAILY_TASK)
                        db.execSQL(INSERT_INTERVAL_TASK)
                        db.execSQL(INSERT_ONCE_TASK)
                        db.execSQL(INSERT_EVENT_TASK)
                        db.execSQL(
                            "INSERT INTO scheduled_task_runs " +
                                "(id, task_id, trigger_source, scheduled_for_at, started_at, finished_at, " +
                                "status, summary, notified, archive_conversation_key, model_label) " +
                                "VALUES ('run-1','daily','schedule',1000,1000,2000,'delivered','旧结果',1,NULL,'demo')",
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build(),
        )
        try {
            val db = helper.writableDatabase
            assertEquals(36, db.version)
            EtaDatabase.MIGRATION_36_37.migrate(db)
            EtaDatabase.MIGRATION_37_38.migrate(db)
            EtaDatabase.MIGRATION_38_39.migrate(db)

            val columns = columns(db)
            assertFalse(columns.contains("title"))
            assertFalse(columns.contains("kind"))
            assertFalse(columns.contains("fixed_time"))
            assertFalse(columns.contains("next_at"))
            assertTrue(columns.contains("trigger_kind"))
            assertTrue(columns.contains("schedule_json"))
            assertTrue(columns.contains("plugin_owner_id"))
            assertTrue(columns.contains("plugin_activation_generation"))
            assertFalse(tableExists(db, "scheduled_tasks_legacy"))

            val daily = taskRow(db, "daily")
            assertNull(daily["plugin_owner_id"])
            assertNull(daily["plugin_activation_generation"])
            assertEquals("22点提醒", daily.getValue("name"))
            assertEquals("daily", daily.getValue("trigger_kind"))
            assertEquals(22, JSONObject(daily.getValue("schedule_json")).getInt("hour"))
            assertEquals("1000", daily.getValue("next_run_at"))

            val interval = taskRow(db, "interval")
            assertEquals("interval", interval.getValue("trigger_kind"))
            assertEquals(30, JSONObject(interval.getValue("schedule_json")).getInt("intervalMinutes"))

            val once = taskRow(db, "once")
            assertEquals("once", once.getValue("trigger_kind"))
            assertTrue(JSONObject(once.getValue("schedule_json")).has("triggerAtEpochMs"))

            val event = taskRow(db, "event")
            assertEquals("event", event.getValue("trigger_kind"))
            val eventJson = JSONObject(event.getValue("schedule_json"))
            assertEquals("notification_posted", eventJson.getString("eventKey"))
            assertEquals("com.demo.app", eventJson.getString("eventPackage"))
            assertEquals("hello", eventJson.getString("eventKeyword"))
            assertNull(event.getValue("next_run_at"))

            val runs = mutableListOf<String>()
            db.query("SELECT id, status FROM scheduled_task_runs").use { cursor ->
                while (cursor.moveToNext()) runs += cursor.getString(0) + ":" + cursor.getString(1)
            }
            assertEquals(listOf("run-1:delivered"), runs)
        } finally {
            helper.close()
            context.deleteDatabase(DB_NAME)
        }
    }

    private fun columns(db: SupportSQLiteDatabase): List<String> {
        val names = mutableListOf<String>()
        db.query("PRAGMA table_info(scheduled_tasks)").use { cursor ->
            val nameIndex = cursor.getColumnIndexOrThrow("name")
            while (cursor.moveToNext()) names += cursor.getString(nameIndex)
        }
        return names
    }

    private fun tableExists(db: SupportSQLiteDatabase, name: String): Boolean =
        db.query("SELECT name FROM sqlite_master WHERE type='table' AND name=?", arrayOf<Any?>(name))
            .use { it.moveToFirst() }

    private fun taskRow(db: SupportSQLiteDatabase, id: String): Map<String, String?> {
        val values = mutableMapOf<String, String?>()
        db.query(
            "SELECT name, trigger_kind, schedule_json, next_run_at, plugin_owner_id, " +
                "plugin_activation_generation FROM scheduled_tasks WHERE id = ?",
            arrayOf<Any?>(id),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return emptyMap()
            for (index in 0 until cursor.columnCount) {
                values[cursor.getColumnName(index)] = if (cursor.isNull(index)) null else cursor.getString(index)
            }
        }
        return values
    }

    companion object {
        private const val DB_NAME = "scheduled-task-migration-test.db"

        private const val V36_SCHEDULED_TASKS_DDL =
            "CREATE TABLE scheduled_tasks (" +
                "id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, prompt TEXT NOT NULL, " +
                "enabled INTEGER NOT NULL, trigger_kind TEXT NOT NULL, schedule_json TEXT NOT NULL, " +
                "misfire_policy TEXT NOT NULL, misfire_window_minutes INTEGER NOT NULL, " +
                "quiet_hours_json TEXT NOT NULL, delivery_mode TEXT NOT NULL, " +
                "show_running_notification INTEGER NOT NULL DEFAULT 0, session_mode TEXT NOT NULL, " +
                "dedicated_conversation_key TEXT, model_id TEXT, reasoning_effort TEXT, " +
                "capabilities_json TEXT NOT NULL, timeout_seconds INTEGER NOT NULL, memo TEXT NOT NULL, " +
                "memo_updated_at INTEGER NOT NULL, next_run_at INTEGER, last_run_at INTEGER, " +
                "last_status TEXT, last_summary TEXT NOT NULL, consecutive_failures INTEGER NOT NULL, " +
                "auto_disabled_reason TEXT, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, " +
                "title TEXT NOT NULL DEFAULT '', kind TEXT NOT NULL DEFAULT '', fixed_time TEXT, " +
                "countdown_minutes INTEGER, repeat_daily INTEGER NOT NULL DEFAULT 0, repeat_minutes INTEGER, " +
                "trigger_event TEXT, event_package TEXT, event_keyword TEXT, next_at INTEGER, last_error TEXT)"

        private const val V36_RUNS_DDL =
            "CREATE TABLE scheduled_task_runs (" +
                "id TEXT NOT NULL PRIMARY KEY, task_id TEXT NOT NULL, trigger_source TEXT NOT NULL, " +
                "scheduled_for_at INTEGER, started_at INTEGER NOT NULL, finished_at INTEGER, " +
                "status TEXT NOT NULL, summary TEXT NOT NULL, notified INTEGER NOT NULL, " +
                "archive_conversation_key TEXT, model_label TEXT NOT NULL, " +
                "FOREIGN KEY(task_id) REFERENCES scheduled_tasks(id) ON DELETE CASCADE)"

        private const val INSERT_DAILY_TASK =
            "INSERT INTO scheduled_tasks (id, name, prompt, enabled, trigger_kind, schedule_json, " +
                "misfire_policy, misfire_window_minutes, quiet_hours_json, delivery_mode, session_mode, " +
                "capabilities_json, timeout_seconds, memo, memo_updated_at, last_status, last_summary, " +
                "consecutive_failures, created_at, updated_at, title, kind, fixed_time, repeat_daily, next_at) " +
                "VALUES ('daily','','p',1,'','','',0,'','','','',0,'',0,'done','',0,1,2," +
                "'22点提醒','fixed_time','22:00',1,1000)"

        private const val INSERT_INTERVAL_TASK =
            "INSERT INTO scheduled_tasks (id, name, prompt, enabled, trigger_kind, schedule_json, " +
                "misfire_policy, misfire_window_minutes, quiet_hours_json, delivery_mode, session_mode, " +
                "capabilities_json, timeout_seconds, memo, memo_updated_at, last_summary, " +
                "consecutive_failures, created_at, updated_at, title, kind, countdown_minutes, repeat_minutes) " +
                "VALUES ('interval','','p',1,'','','',0,'','','','',0,'',0,'',0,1,2," +
                "'间隔任务','countdown',30,30)"

        private const val INSERT_ONCE_TASK =
            "INSERT INTO scheduled_tasks (id, name, prompt, enabled, trigger_kind, schedule_json, " +
                "misfire_policy, misfire_window_minutes, quiet_hours_json, delivery_mode, session_mode, " +
                "capabilities_json, timeout_seconds, memo, memo_updated_at, last_summary, " +
                "consecutive_failures, created_at, updated_at, title, kind, countdown_minutes) " +
                "VALUES ('once','','p',1,'','','',0,'','','','',0,'',0,'',0,1,2," +
                "'倒计时','countdown',10)"

        private const val INSERT_EVENT_TASK =
            "INSERT INTO scheduled_tasks (id, name, prompt, enabled, trigger_kind, schedule_json, " +
                "misfire_policy, misfire_window_minutes, quiet_hours_json, delivery_mode, session_mode, " +
                "capabilities_json, timeout_seconds, memo, memo_updated_at, last_summary, " +
                "consecutive_failures, created_at, updated_at, title, kind, trigger_event, " +
                "event_package, event_keyword, next_at) " +
                "VALUES ('event','','p',1,'','','',0,'','','','',0,'',0,'',0,1,2," +
                "'通知任务','event','notification_posted','com.demo.app','hello',NULL)"
    }
}
