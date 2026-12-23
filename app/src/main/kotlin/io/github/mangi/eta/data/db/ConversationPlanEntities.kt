package io.github.mangi.eta.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey

/**
 * 长任务的计划账：一个会话一份，模型经 `task_plan` 维护，进程重建后续跑要能读到。
 * 只存步骤标题与状态，不存执行结果。
 */
@Entity(
    tableName = "conversation_plan",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
internal data class ConversationPlanEntity(
    @PrimaryKey
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    @ColumnInfo(name = "plan_json") val planJson: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)
