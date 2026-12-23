package io.github.mangi.eta.data.db

import android.database.Cursor
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/** 每行有界，文档总长不限；避免完整历史占用单个 CursorWindow 行。 */
@Entity(tableName = "agent_text_chunks", primaryKeys = ["owner_table", "owner_id", "field", "chunk_index"])
internal data class AgentTextChunkEntity(
    @ColumnInfo(name = "owner_table") val ownerTable: String,
    @ColumnInfo(name = "owner_id") val ownerId: String,
    val field: String,
    @ColumnInfo(name = "chunk_index") val chunkIndex: Int,
    val content: String,
)

/** 由业务 DAO 在同一 Room 事务内写入主记录与分块，不暴露存储引用给领域层。 */
internal interface ChunkedTextDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTextChunk(chunk: AgentTextChunkEntity)

    @Query("DELETE FROM agent_text_chunks WHERE owner_table = :table AND owner_id = :owner AND field = :field")
    suspend fun deleteTextChunks(table: String, owner: String, field: String)

    @Query("DELETE FROM agent_text_chunks WHERE owner_table = :table AND owner_id = :owner")
    suspend fun deleteAllTextChunks(table: String, owner: String)

    @Query("SELECT * FROM agent_text_chunks WHERE owner_table = :table AND owner_id = :owner AND field = :field ORDER BY chunk_index LIMIT :limit OFFSET :offset")
    suspend fun textChunks(table: String, owner: String, field: String, limit: Int, offset: Int): List<AgentTextChunkEntity>

    @Query("SELECT chunk_index, content FROM agent_text_chunks WHERE owner_table = :table AND owner_id = :owner AND field = :field ORDER BY chunk_index")
    fun textChunkCursor(table: String, owner: String, field: String): Cursor

    suspend fun storeText(table: String, owner: String, field: String, text: String): String {
        deleteTextChunks(table, owner, field)
        if (text.length <= CHUNK_CHARS && !text.startsWith(REFERENCE_PREFIX)) return text
        var count = 0
        var offset = 0
        while (offset < text.length) {
            // 不把 UTF-16 代理对拆到两个 SQLite TEXT 中。
            var end = minOf(offset + CHUNK_CHARS, text.length)
            if (end < text.length && text[end - 1].isHighSurrogate()) end--
            insertTextChunk(AgentTextChunkEntity(table, owner, field, count++, text.substring(offset, end)))
            offset = end
        }
        return "$REFERENCE_PREFIX$count:${text.length}"
    }

    suspend fun restoreText(table: String, owner: String, field: String, stored: String): String {
        val reference = parseReference(stored) ?: return stored
        val result = StringBuilder(reference.length)
        var offset = 0
        while (offset < reference.count) {
            val page = textChunks(table, owner, field, minOf(32, reference.count - offset), offset)
            check(page.isNotEmpty()) { "History payload chunk missing" }
            page.forEach { chunk ->
                check(chunk.chunkIndex == offset++) { "History payload chunk out of order" }
                result.append(chunk.content)
            }
        }
        check(result.length == reference.length) { "History payload length mismatch" }
        return result.toString()
    }

    /**
     * 逐块喂给调用方，避免导出大文本时先把整段内容拼成 String（17 MB 级别会翻倍占内存）。
     * 非分块值按原样回调一次。
     */
    suspend fun streamText(
        table: String,
        owner: String,
        field: String,
        stored: String,
        action: suspend (String) -> Unit,
    ) {
        val reference = parseReference(stored)
        if (reference == null) {
            action(stored)
            return
        }
        var offset = 0
        while (offset < reference.count) {
            val page = textChunks(table, owner, field, minOf(32, reference.count - offset), offset)
            check(page.isNotEmpty()) { "History payload chunk missing" }
            for (chunk in page) {
                check(chunk.chunkIndex == offset++) { "History payload chunk out of order" }
                action(chunk.content)
            }
        }
        check(offset == reference.count) { "History payload length mismatch" }
    }

    fun parseReference(stored: String): ChunkTextReference? {
        if (!stored.startsWith(REFERENCE_PREFIX)) return null
        val parts = stored.removePrefix(REFERENCE_PREFIX).split(':')
        check(parts.size == 2) { "Invalid history payload reference" }
        val count = parts[0].toInt()
        val length = parts[1].toInt()
        check(count > 0 && length > 0) { "Invalid history payload size" }
        return ChunkTextReference(count, length)
    }

    data class ChunkTextReference(val count: Int, val length: Int)

    companion object {
        private const val CHUNK_CHARS = 16_384
        const val REFERENCE_PREFIX = "@eta:chunks:v1:"
    }
}
