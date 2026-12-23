package io.github.mangi.eta.data.db

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.sqlite.db.SupportSQLiteOpenHelper
import android.content.Context
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationWorkflowMigrationTest {
    @Test
    fun migration40To41PreservesRowsAndDefaultsBindingToUnselected() {
        val context = RuntimeEnvironment.getApplication() as Context
        val name = "workflow-migration-${UUID.randomUUID()}.db"
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(name)
            .callback(object : SupportSQLiteOpenHelper.Callback(40) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE conversations (id TEXT NOT NULL PRIMARY KEY, " +
                            "workflow_states_json TEXT NOT NULL DEFAULT '{}')",
                    )
                    db.execSQL("INSERT INTO conversations(id, workflow_states_json) VALUES ('existing', '{\"state\":1}')")
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        val helper = FrameworkSQLiteOpenHelperFactory().create(configuration)
        try {
            helper.writableDatabase
            EtaDatabase.MIGRATION_40_41.migrate(helper.writableDatabase)
            helper.writableDatabase.query(
                "SELECT workflow_id, workflow_states_json FROM conversations WHERE id = 'existing'",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertTrue(cursor.isNull(0))
                assertEquals("{\"state\":1}", cursor.getString(1))
            }
            helper.writableDatabase.execSQL("INSERT INTO conversations(id) VALUES ('new')")
            helper.writableDatabase.query("SELECT workflow_id, workflow_states_json FROM conversations WHERE id = 'new'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertTrue(cursor.isNull(0))
                assertEquals("{}", cursor.getString(1))
            }
        } finally {
            helper.close()
            context.deleteDatabase(name)
        }
    }
}
