package io.github.mangi.eta.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
internal interface TokenUsageDao {
    @Query("SELECT * FROM token_usage_ledger ORDER BY timestamp_ms DESC, entry_key DESC")
    fun observeAll(): Flow<List<TokenUsageEntity>>

    @Query("SELECT * FROM token_usage_ledger ORDER BY timestamp_ms ASC, entry_key ASC")
    suspend fun all(): List<TokenUsageEntity>

    @Query("SELECT * FROM token_usage_ledger WHERE entry_key = :entryKey")
    suspend fun byKey(entryKey: String): TokenUsageEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: TokenUsageEntity)

    @Query("DELETE FROM token_usage_ledger")
    suspend fun clear()
}