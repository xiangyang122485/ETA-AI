package io.github.mangi.eta.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
internal interface McpServerDao : ChunkedTextDao {
    @Query("SELECT * FROM mcp_servers ORDER BY sort_order ASC")
    fun serversFlowRows(): Flow<List<McpServerEntity>>

    @Query("SELECT * FROM mcp_servers ORDER BY sort_order ASC")
    suspend fun serverRows(): List<McpServerEntity>

    @Transaction
    suspend fun servers(): List<McpServerEntity> = serverRows().map { restoreServer(it) }

    @Query("SELECT * FROM mcp_servers WHERE id = :id")
    suspend fun serverRowById(id: String): McpServerEntity?

    @Transaction
    suspend fun serverById(id: String): McpServerEntity? = serverRowById(id)?.let { restoreServer(it) }

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRow(server: McpServerEntity)

    @Transaction
    suspend fun insert(server: McpServerEntity) {
        insertRow(storeServer(server))
    }

    @Update
    suspend fun updateRow(server: McpServerEntity): Int

    @Transaction
    suspend fun update(server: McpServerEntity): Int = updateRow(storeServer(server))

    @Query("DELETE FROM mcp_servers WHERE id = :id")
    suspend fun delete(id: String): Int

    /** 迁移包导入：整库替换；凭据由调用方按 id 另行清理。 */
    @Query("DELETE FROM mcp_servers")
    suspend fun deleteAll()

    /** 只动失败原因这两列：运行期同步失败不该顺手重写整行，否则会覆盖用户同时改的设置。 */
    @Query("UPDATE mcp_servers SET last_sync_error = :message, last_sync_error_at = :at WHERE id = :id")
    suspend fun recordSyncFailure(id: String, message: String, at: Long): Int

    /**
     * 只动发现结果：目录确认是联网前的配置快照算出来的，整行回写会把用户在等待期间改的
     * 地址/命令/开关一起覆盖回旧值。
     */
    @Query(
        "UPDATE mcp_servers SET tools_json = :toolsJson, enabled_tool_names_json = :enabledToolNamesJson, " +
            "last_refreshed_at = :refreshedAt, last_protocol_version = :protocolVersion, " +
            "tools_expire_at = :expireAt, server_instructions = :instructions, " +
            "last_sync_error = NULL, last_sync_error_at = NULL WHERE id = :id",
    )
    suspend fun updateDiscovery(
        id: String,
        toolsJson: String,
        enabledToolNamesJson: String,
        refreshedAt: Long?,
        protocolVersion: String?,
        expireAt: Long?,
        instructions: String?,
    ): Int

    @Query("UPDATE mcp_servers SET last_sync_error = NULL, last_sync_error_at = NULL WHERE id = :id")
    suspend fun clearSyncFailure(id: String): Int

    suspend fun storeServer(row: McpServerEntity): McpServerEntity = row.copy(
        toolsJson = storeText("mcp_servers", row.id, "tools", row.toolsJson),
        enabledToolNamesJson = storeText("mcp_servers", row.id, "enabled_tools", row.enabledToolNamesJson),
    )

    suspend fun restoreServer(row: McpServerEntity): McpServerEntity = row.copy(
        toolsJson = restoreText("mcp_servers", row.id, "tools", row.toolsJson),
        enabledToolNamesJson = restoreText("mcp_servers", row.id, "enabled_tools", row.enabledToolNamesJson),
    )
}
