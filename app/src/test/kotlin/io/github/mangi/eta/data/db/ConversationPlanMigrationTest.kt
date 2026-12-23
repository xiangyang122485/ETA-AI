package io.github.mangi.eta.data.db

import android.app.Application
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** v35 旧库上跑 35→36，断言计划账表落地并随会话级联删除。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ConversationPlanMigrationTest {
    @Test
    fun `migration 35 to 36 creates conversation plan table with cascade`() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(DB_NAME)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(DB_NAME)
                .callback(object : SupportSQLiteOpenHelper.Callback(35) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE conversations (id TEXT NOT NULL PRIMARY KEY)")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build(),
        )
        try {
            val db = helper.writableDatabase
            assertEquals(35, db.version)
            EtaDatabase.MIGRATION_35_36.migrate(db)
            assertEquals(
                listOf("conversation_id", "plan_json", "updated_at"),
                columns(db, "conversation_plan"),
            )
            db.execSQL("PRAGMA foreign_keys=ON")
            db.execSQL("INSERT INTO conversations (id) VALUES ('c1')")
            db.execSQL("INSERT INTO conversation_plan (conversation_id, plan_json, updated_at) VALUES ('c1', '{}', 1)")
            db.execSQL("DELETE FROM conversations WHERE id = 'c1'")
            db.query("SELECT COUNT(*) FROM conversation_plan").use { cursor ->
                cursor.moveToFirst()
                assertEquals(0, cursor.getInt(0))
            }
            assertTrue(db.isOpen)
        } finally {
            helper.close()
            context.deleteDatabase(DB_NAME)
        }
    }

    private fun columns(db: SupportSQLiteDatabase, table: String): List<String> {
        val names = mutableListOf<String>()
        db.query("PRAGMA table_info($table)").use { cursor ->
            val nameIndex = cursor.getColumnIndexOrThrow("name")
            while (cursor.moveToNext()) names += cursor.getString(nameIndex)
        }
        return names
    }

    companion object {
        private const val DB_NAME = "conversation-plan-migration-test.db"
    }
}
