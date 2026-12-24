package io.github.mangi.eta.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 全局 Token 用量账本：每条带用量的助手回复或上下文压缩记录一行。
 * 会话标题、供应商和模型名保存的是当时快照，删除会话或改名后账本仍能独立统计。
 */
@Entity(
    tableName = "token_usage_ledger",
    indices = [
        Index("day_key"),
        Index("conversation_id"),
        Index("timestamp_ms"),
    ],
)
internal data class TokenUsageEntity(
    @PrimaryKey
    @ColumnInfo(name = "entry_key") val entryKey: String,
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    @ColumnInfo(name = "conversation_title") val conversationTitle: String,
    @ColumnInfo(name = "message_id") val messageId: String,
    @ColumnInfo(name = "provider_id") val providerId: String,
    @ColumnInfo(name = "provider_name") val providerName: String,
    @ColumnInfo(name = "model_id") val modelId: String,
    @ColumnInfo(name = "model_name") val modelName: String,
    @ColumnInfo(name = "request_kind") val requestKind: String,
    @ColumnInfo(name = "input_tokens") val inputTokens: Int = 0,
    @ColumnInfo(name = "output_tokens") val outputTokens: Int = 0,
    @ColumnInfo(name = "reasoning_tokens") val reasoningTokens: Int = 0,
    @ColumnInfo(name = "cached_tokens") val cachedTokens: Int = 0,
    @ColumnInfo(name = "cache_write_tokens") val cacheWriteTokens: Int = 0,
    @ColumnInfo(name = "context_tokens") val contextTokens: Int = 0,
    @ColumnInfo(name = "step_count") val stepCount: Int = 0,
    @ColumnInfo(name = "llm_ms") val llmMs: Long = 0,
    @ColumnInfo(name = "tool_ms") val toolMs: Long = 0,
    @ColumnInfo(name = "ttft_ms") val ttftMs: Long = 0,
    @ColumnInfo(name = "ttft_steps") val ttftSteps: Int = 0,
    @ColumnInfo(name = "decode_ms") val decodeMs: Long = 0,
    @ColumnInfo(name = "decode_tokens") val decodeTokens: Int = 0,
    @ColumnInfo(name = "timestamp_ms") val timestampMs: Long,
    @ColumnInfo(name = "day_key") val dayKey: String,
) {
    val totalTokens: Int
        get() = inputTokens + outputTokens
}

private val LEDGER_DAY_FORMATTER: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE

/** 按本地时区归日，保证跨时区使用时用户看到的“今天”与系统时钟一致。 */
internal fun tokenUsageDayKey(timestampMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String =
    Instant.ofEpochMilli(timestampMs).atZone(zoneId).toLocalDate().format(LEDGER_DAY_FORMATTER)