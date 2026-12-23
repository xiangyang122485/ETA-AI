package io.github.mangi.eta.data.repository.migration

import io.github.mangi.eta.agent.auth.ProviderCredential
import io.github.mangi.eta.data.model.SpeechCredentials
import io.github.mangi.eta.data.model.WebToolsCredentials
import kotlinx.serialization.Serializable

/**
 * 完整迁移包 = 现有备份 JSON + 扩展数据 JSON + 文件树 + 口令加密的凭据区。
 *
 * 版本号只增不改；导入遇到更高版本直接拒绝，避免旧版按旧语义误读新字段。
 */
internal object EtaMigrationFormat {
    const val FORMAT = "eta-migration"
    const val VERSION = 1

    const val MANIFEST_ENTRY = "manifest.json"
    const val BACKUP_ENTRY = "backup.json"
    const val EXTRAS_ENTRY = "extras.json"
    const val SECRETS_ENTRY = "secrets.enc"

    const val FILES_PREFIX = "files/"

    /** 解包后的总配额；知识库单文件上限 64 MiB，这里按整个包给余量。 */
    const val MAX_PACKAGE_BYTES = 1_500L * 1024L * 1024L
    const val MAX_ENTRY_BYTES = 128L * 1024L * 1024L
    const val MAX_JSON_ENTRY_BYTES = 64L * 1024L * 1024L
    const val MAX_SECRETS_BYTES = 16L * 1024L * 1024L
}

@Serializable
internal data class EtaMigrationCounts(
    val providers: Int = 0,
    val models: Int = 0,
    val conversations: Int = 0,
    val messages: Int = 0,
    val characters: Int = 0,
    val scheduledTasks: Int = 0,
    val mcpServers: Int = 0,
    val skills: Int = 0,
    val knowledgeDocuments: Int = 0,
    val memoryEntries: Int = 0,
    val plans: Int = 0,
    val settings: Int = 0,
    val secrets: Int = 0,
    val fileBytes: Long = 0,
)

@Serializable
internal data class EtaMigrationManifest(
    val format: String = EtaMigrationFormat.FORMAT,
    val version: Int = EtaMigrationFormat.VERSION,
    val exportedAt: Long,
    val appVersion: String,
    /** 导出机的 filesDir；导入时凭它把 JSONL 里的绝对路径改写到新机器。 */
    val sourceFilesDir: String,
    val hasSecrets: Boolean,
    val counts: EtaMigrationCounts = EtaMigrationCounts(),
)

@Serializable
internal data class EtaMigrationExtras(
    val settings: EtaMigrationSettings = EtaMigrationSettings(),
    val scheduledTasks: List<ScheduledTaskTransfer> = emptyList(),
    val mcpServers: List<McpServerTransfer> = emptyList(),
    val skillRegistry: List<SkillRegistryTransfer> = emptyList(),
    val plans: List<PlanTransfer> = emptyList(),
    /** 背景图在包内的相对路径（files/appearance/...），没有自定义背景时为空。 */
    val chatBackgroundEntry: String? = null,
)

@Serializable
internal data class EtaMigrationSettings(
    val strings: Map<String, String> = emptyMap(),
    val booleans: Map<String, Boolean> = emptyMap(),
    val ints: Map<String, Int> = emptyMap(),
    val longs: Map<String, Long> = emptyMap(),
    val floats: Map<String, Float> = emptyMap(),
) {
    val size: Int get() = strings.size + booleans.size + ints.size + longs.size + floats.size
}

@Serializable
internal data class ScheduledTaskTransfer(
    val id: String,
    val name: String = "",
    val prompt: String,
    val triggerKind: String = "daily",
    val scheduleJson: String = "",
    val misfirePolicy: String = "run_once_within_window",
    val misfireWindowMinutes: Int = 180,
    val quietHoursJson: String = "",
    val deliveryMode: String = "always",
    val showRunningNotification: Boolean = false,
    val sessionMode: String = "isolated",
    val dedicatedConversationKey: String? = null,
    val modelId: String? = null,
    val reasoningEffort: String? = null,
    val capabilitiesJson: String = "",
    val timeoutSeconds: Int = 300,
    val memo: String = "",
    val enabled: Boolean = true,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
)

@Serializable
internal data class McpServerTransfer(
    val id: String,
    val name: String,
    val url: String,
    val transport: String,
    val command: String,
    val processHost: String,
    val enabled: Boolean,
    val protocolMode: String,
    val authorizationType: String,
    val customHeaderNamesJson: String,
    val urlKeyParam: String,
    val toolsJson: String,
    val enabledToolNamesJson: String,
    val createdAt: Long,
    val sortOrder: Int,
    val lastRefreshedAt: Long? = null,
    val lastProtocolVersion: String? = null,
    val toolsExpireAt: Long? = null,
    val serverInstructions: String? = null,
    val lastSyncError: String? = null,
    val lastSyncErrorAt: Long? = null,
)

@Serializable
internal data class SkillRegistryTransfer(
    val skillId: String,
    val enabled: Boolean,
    val source: String,
    val installState: String,
)

@Serializable
internal data class PlanTransfer(
    val conversationId: String,
    val planJson: String,
    val updatedAt: Long,
)

@Serializable
internal data class EtaMigrationSecrets(
    val providerCredentials: List<ProviderCredentialTransfer> = emptyList(),
    val mcp: List<McpSecretTransfer> = emptyList(),
    val speech: SpeechCredentials? = null,
    val webTools: WebToolsCredentials? = null,
    val cloudDrive: List<CloudDriveTransfer> = emptyList(),
) {
    val count: Int
        get() = providerCredentials.size + mcp.size +
            (if (speech != null) 1 else 0) + (if (webTools != null) 1 else 0) + cloudDrive.size
}

@Serializable
internal data class ProviderCredentialTransfer(
    val providerId: String,
    val credential: ProviderCredential,
)

@Serializable
internal data class McpSecretTransfer(
    val serverId: String,
    val bearerToken: String = "",
    val environment: Map<String, String> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
    /** [io.github.mangi.eta.agent.mcp.McpOAuthCredential.encoded] 的原始 JSON。 */
    val oauthPayload: String? = null,
    val urlKey: String = "",
)

@Serializable
internal data class CloudDriveTransfer(
    val provider: String,
    val accessToken: String,
    val refreshToken: String,
    val clientId: String,
    val clientSecret: String,
    val expiresAtMillis: Long,
)

internal data class EtaMigrationSummary(
    val manifest: EtaMigrationManifest,
) {
    val counts: EtaMigrationCounts get() = manifest.counts
    val hasSecrets: Boolean get() = manifest.hasSecrets
}
