package io.github.mangi.eta.agent.tool.personal

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import io.github.mangi.eta.core.ColorOsMemoryBridgeProtocol
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ColorOsMemoryDatabaseQueryTest {
    private lateinit var database: SQLiteDatabase

    @Before
    fun createDatabase() {
        database = SQLiteDatabase.create(null)
    }

    @After
    fun closeDatabase() {
        database.close()
    }

    @Test
    fun memoriesExcludeDeletedRowsAndIncludeActiveRelatedDetails() {
        createMemories()
        insertMemory("old", "较早的记忆", createdTime = 1)
        insertMemory("new", "最近的记忆", createdTime = 2)
        insertMemory("deleted", "删除的记忆", createdTime = 3, deleted = 1)
        insertMemory("recycled", "回收站记忆", createdTime = 4, recycleTime = 4)
        database.execSQL(
            "CREATE TABLE bills (associate_memory_id TEXT, amount REAL, currency TEXT, status INTEGER)",
        )
        database.execSQL("INSERT INTO bills VALUES ('new', 12.5, 'CNY', 0)")
        database.execSQL("INSERT INTO bills VALUES ('new', 99, 'CNY', 1)")
        database.execSQL("INSERT INTO bills VALUES ('deleted', 88, 'CNY', 0)")

        val result = JSONObject(
            ColorOsMemoryDatabaseQuery.execute(database, ColorOsMemoryBridgeProtocol.OPERATION_SEARCH, JSONObject()),
        )

        assertTrue(result.getBoolean("ok"))
        assertEquals("search_coloros_memories", result.getString("tool"))
        assertEquals(2, result.getInt("count"))
        assertFalse(result.getBoolean("truncated"))
        val items = result.getJSONArray("items")
        assertEquals("new", items.getJSONObject(0).getString("memory_id"))
        assertEquals("old", items.getJSONObject(1).getString("memory_id"))
        val bills = items.getJSONObject(0).getJSONObject("details").getJSONArray("bills")
        assertEquals(1, bills.length())
        assertEquals(12.5, bills.getJSONObject(0).getDouble("amount"), 0.0)
        assertEquals("CNY", bills.getJSONObject(0).getString("currency"))
    }

    @Test
    fun ordersSearchAssociatedShipmentAndProjectReservedOrderColumn() {
        createMemories()
        insertMemory("shipment", "保存的单据")
        insertMemory("unrelated", "普通记忆")
        database.execSQL("CREATE TABLE shipments (associate_memory_id TEXT, \"order\" TEXT, status TEXT)")
        val order = "ETA_'%_123"
        database.execSQL("INSERT INTO shipments VALUES (?, ?, ?)", arrayOf<Any>("shipment", order, "待取件"))

        val result = query(ColorOsMemoryBridgeProtocol.OPERATION_ORDERS, order)

        assertTrue(result.getBoolean("ok"))
        assertEquals("search_personal_orders", result.getString("tool"))
        assertEquals(1, result.getInt("count"))
        val item = result.getJSONArray("items").getJSONObject(0)
        assertEquals("shipment", item.getString("memory_id"))
        val shipment = item.getJSONObject("details").getJSONArray("shipments").getJSONObject(0)
        assertEquals(order, shipment.getString("order"))
        assertEquals("待取件", shipment.getString("status"))
    }

    @Test
    fun memorySearchTreatsLikeWildcardsQuotesAndBackslashesAsLiteralText() {
        createMemories()
        val keyword = "100%_O'Brien\\笔记"
        insertMemory("literal", "前缀 $keyword 后缀")
        insertMemory("wildcard", "100AAO'Brien\\笔记")
        insertMemory("other", "其他笔记")

        val result = query(ColorOsMemoryBridgeProtocol.OPERATION_SEARCH, keyword)

        assertTrue(result.getBoolean("ok"))
        assertEquals(1, result.getInt("count"))
        assertEquals("literal", result.getJSONArray("items").getJSONObject(0).getString("memory_id"))
        assertEquals(0, query(ColorOsMemoryBridgeProtocol.OPERATION_SEARCH, "' OR 1=1 --").getInt("count"))
    }

    @Test
    fun placesSearchUsesBoundLiteralTextAndPreservesCoordinates() {
        database.execSQL(
            "CREATE TABLE memory_address (memory_id TEXT, name TEXT, address TEXT, " +
                "longitude REAL, latitude REAL, create_time INTEGER)",
        )
        val keyword = "100%_O'Brien\\站"
        database.execSQL(
            "INSERT INTO memory_address VALUES (?, ?, ?, ?, ?, ?)",
            arrayOf<Any>("place", keyword, "测试街道", 120.5, 30.25, 2),
        )
        database.execSQL(
            "INSERT INTO memory_address VALUES (?, ?, ?, ?, ?, ?)",
            arrayOf<Any>("other", "100AAO'Brien\\站", "另一街道", 0.0, 0.0, 1),
        )

        val result = query(ColorOsMemoryBridgeProtocol.OPERATION_PLACES, keyword)

        assertTrue(result.getBoolean("ok"))
        assertEquals("search_saved_places", result.getString("tool"))
        assertEquals(1, result.getInt("count"))
        val item = result.getJSONArray("items").getJSONObject(0)
        assertEquals("place", item.getString("memory_id"))
        assertEquals(keyword, item.getString("name"))
        assertEquals(120.5, item.getDouble("longitude"), 0.0)
        assertEquals(30.25, item.getDouble("latitude"), 0.0)
        assertEquals(0, query(ColorOsMemoryBridgeProtocol.OPERATION_PLACES, "' OR 1=1 --").getInt("count"))
    }

    @Test
    fun missingTablesAndRequiredColumnsReturnUnsupportedSchema() {
        assertError(ColorOsMemoryBridgeProtocol.OPERATION_SEARCH, "COLOROS_MEMORY_SCHEMA_UNSUPPORTED")
        assertError(ColorOsMemoryBridgeProtocol.OPERATION_ORDERS, "COLOROS_MEMORY_SCHEMA_UNSUPPORTED")
        assertError(ColorOsMemoryBridgeProtocol.OPERATION_PLACES, "COLOROS_PLACE_SCHEMA_UNSUPPORTED")

        database.execSQL("CREATE TABLE memories (unrelated TEXT)")
        database.execSQL("CREATE TABLE memory_address (name TEXT)")
        assertError(ColorOsMemoryBridgeProtocol.OPERATION_SEARCH, "COLOROS_MEMORY_SCHEMA_UNSUPPORTED")
        assertError(ColorOsMemoryBridgeProtocol.OPERATION_PLACES, "COLOROS_PLACE_SCHEMA_UNSUPPORTED")

        database.execSQL("DROP TABLE memories")
        database.execSQL("CREATE TABLE memories (memory_id TEXT)")
        assertError(ColorOsMemoryBridgeProtocol.OPERATION_ORDERS, "COLOROS_ORDER_SCHEMA_UNSUPPORTED")
    }

    @Test
    fun schemaQueryFailurePropagatesInsteadOfReportingUnsupportedSchema() {
        val failure = SQLiteException("database unavailable")
        val unavailable = ColorOsMemoryReadDatabase { _, _ -> throw failure }

        val thrown = assertThrows(SQLiteException::class.java) {
            ColorOsMemoryDatabaseQuery.execute(unavailable, ColorOsMemoryBridgeProtocol.OPERATION_SEARCH, JSONObject())
        }

        assertSame(failure, thrown)
    }

    @Test
    fun dataQueryFailurePropagatesAfterSuccessfulSchemaInspection() {
        createMemories()
        val failure = SQLiteException("query unavailable")
        val failingQuery = ColorOsMemoryReadDatabase { sql, args ->
            if (sql.startsWith("SELECT")) throw failure
            database.rawQuery(sql, args)
        }

        val thrown = assertThrows(SQLiteException::class.java) {
            ColorOsMemoryDatabaseQuery.execute(failingQuery, ColorOsMemoryBridgeProtocol.OPERATION_SEARCH, JSONObject())
        }

        assertSame(failure, thrown)
    }

    @Test
    fun memoriesPagesCoverEveryRowExactlyOnce() {
        createMemories()
        (1..5).forEach { insertMemory("m$it", "记忆 $it", createdTime = it) }

        val first = queryArgs(ColorOsMemoryBridgeProtocol.OPERATION_SEARCH, JSONObject().put("limit", 2))

        assertTrue(first.getBoolean("ok"))
        assertEquals(2, first.getInt("count"))
        assertEquals(0, first.getInt("offset"))
        assertTrue(first.getBoolean("has_more"))
        assertEquals(2, first.getInt("next_offset"))
        assertEquals(0, first.getJSONArray("truncated_fields").length())
        assertEquals("m5", first.getJSONArray("items").getJSONObject(0).getString("memory_id"))

        val second =
            queryArgs(
                ColorOsMemoryBridgeProtocol.OPERATION_SEARCH,
                JSONObject().put("limit", 2).put("offset", first.getInt("next_offset")),
            )
        assertEquals(2, second.getInt("count"))
        assertTrue(second.getBoolean("has_more"))
        assertEquals(4, second.getInt("next_offset"))

        val third =
            queryArgs(
                ColorOsMemoryBridgeProtocol.OPERATION_SEARCH,
                JSONObject().put("limit", 2).put("offset", 4),
            )
        assertEquals(1, third.getInt("count"))
        assertFalse(third.getBoolean("has_more"))
        assertFalse("末页不许留下一个空值游标键", third.has("next_offset"))

        val walked = listOf(first, second, third).flatMap { page ->
            val items = page.getJSONArray("items")
            (0 until items.length()).map { items.getJSONObject(it).getString("memory_id") }
        }
        assertEquals(listOf("m5", "m4", "m3", "m2", "m1"), walked)
    }

    @Test
    fun memoriesSortOldestReversesTheDefaultOrder() {
        createMemories()
        insertMemory("old", "较早的记忆", createdTime = 1)
        insertMemory("new", "较新的记忆", createdTime = 2)

        val newest = queryArgs(ColorOsMemoryBridgeProtocol.OPERATION_SEARCH, JSONObject())
        val oldest =
            queryArgs(ColorOsMemoryBridgeProtocol.OPERATION_SEARCH, JSONObject().put("sort", "oldest"))

        assertEquals("new", newest.getJSONArray("items").getJSONObject(0).getString("memory_id"))
        assertEquals("old", oldest.getJSONArray("items").getJSONObject(0).getString("memory_id"))
        assertFalse(oldest.has("notice"))
    }

    @Test
    fun invalidPagingArgumentsFailWithInvalidArgument() {
        createMemories()
        insertMemory("m", "记忆")

        listOf(
            JSONObject().put("limit", 0),
            JSONObject().put("limit", 31),
            JSONObject().put("limit", "2"),
            JSONObject().put("offset", -1),
            JSONObject().put("offset", 10_001),
            JSONObject().put("sort", "random"),
        ).forEach { args ->
            val result = queryArgs(ColorOsMemoryBridgeProtocol.OPERATION_SEARCH, args)
            assertFalse("$args 应被拒", result.getBoolean("ok"))
            assertEquals("$args", "INVALID_ARGUMENT", result.getString("code"))
        }
    }

    @Test
    fun placesPagesHonorOffsetAndReportCursor() {
        database.execSQL("CREATE TABLE memory_address (memory_id TEXT, name TEXT, create_time INTEGER)")
        (1..3).forEach {
            database.execSQL(
                "INSERT INTO memory_address VALUES (?, ?, ?)",
                arrayOf<Any>("p$it", "地点 $it", it),
            )
        }

        val first = queryArgs(ColorOsMemoryBridgeProtocol.OPERATION_PLACES, JSONObject().put("limit", 2))

        assertEquals(2, first.getInt("count"))
        assertTrue(first.getBoolean("has_more"))
        assertEquals(2, first.getInt("next_offset"))
        assertEquals("p3", first.getJSONArray("items").getJSONObject(0).getString("memory_id"))

        val second =
            queryArgs(
                ColorOsMemoryBridgeProtocol.OPERATION_PLACES,
                JSONObject().put("limit", 2).put("offset", 2),
            )
        assertEquals(1, second.getInt("count"))
        assertFalse(second.getBoolean("has_more"))
        assertFalse("末页不许留下一个空值游标键", second.has("next_offset"))
        assertEquals("p1", second.getJSONArray("items").getJSONObject(0).getString("memory_id"))
    }

    @Test
    fun unsupportedSortAndTimeWindowAreNamedInTheNotice() {
        database.execSQL(
            "CREATE TABLE memories (memory_id TEXT, data_text TEXT, deleted INTEGER, recycle_time INTEGER)",
        )
        database.execSQL("INSERT INTO memories VALUES ('m', '记忆', 0, 0)")

        val result =
            queryArgs(
                ColorOsMemoryBridgeProtocol.OPERATION_SEARCH,
                JSONObject()
                    .put("sort", "oldest")
                    .put("start_time", "2026-01-01T00:00:00+08:00"),
            )

        assertTrue(result.getBoolean("ok"))
        assertEquals(1, result.getInt("count"))
        val notice = result.getString("notice")
        assertTrue(notice, notice.contains("sort"))
        assertTrue(notice, notice.contains("start_time"))
    }

    private fun createMemories() {
        database.execSQL(
            "CREATE TABLE memories (memory_id TEXT, data_text TEXT, created_time INTEGER, " +
                "deleted INTEGER, recycle_time INTEGER)",
        )
    }

    private fun insertMemory(
        id: String,
        text: String,
        createdTime: Int = 1,
        deleted: Int = 0,
        recycleTime: Int = 0,
    ) {
        database.execSQL(
            "INSERT INTO memories VALUES (?, ?, ?, ?, ?)",
            arrayOf<Any>(id, text, createdTime, deleted, recycleTime),
        )
    }

    private fun query(operation: String, keyword: String = ""): JSONObject = JSONObject(
        ColorOsMemoryDatabaseQuery.execute(
            ColorOsMemoryReadDatabase(database::rawQuery),
            operation,
            JSONObject().put("query", keyword),
        ),
    )

    private fun queryArgs(operation: String, args: JSONObject): JSONObject = JSONObject(
        ColorOsMemoryDatabaseQuery.execute(
            ColorOsMemoryReadDatabase(database::rawQuery),
            operation,
            args,
        ),
    )

    private fun assertError(operation: String, expectedCode: String) {
        val result = query(operation)
        assertFalse(result.getBoolean("ok"))
        assertEquals(expectedCode, result.getString("code"))
    }
}
