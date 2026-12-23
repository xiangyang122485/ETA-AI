package io.github.mangi.eta.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
internal interface ConversationPlanDao {
    @Query("SELECT * FROM conversation_plan WHERE conversation_id = :conversationId")
    suspend fun byConversation(conversationId: String): ConversationPlanEntity?

    @Query("SELECT * FROM conversation_plan WHERE conversation_id = :conversationId")
    fun observe(conversationId: String): Flow<ConversationPlanEntity?>

    @Query("SELECT * FROM conversation_plan")
    suspend fun all(): List<ConversationPlanEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ConversationPlanEntity)

    @Query("DELETE FROM conversation_plan WHERE conversation_id = :conversationId")
    suspend fun delete(conversationId: String)
}
