package io.github.mangi.eta.kernel

import java.io.File

/** 宿主向插件暴露的主机信息，只包含公开的版本与包名。 */
data class EtaHostInfo(
    val applicationId: String,
    val versionName: String,
    val versionCode: Long,
)

interface EtaHostInfoService {
    fun info(): EtaHostInfo
}

data class EtaSkillSummary(
    val id: String,
    val name: String,
    val description: String,
)

data class EtaSkillContent(
    val id: String,
    val name: String,
    val bodyMarkdown: String,
    val references: List<String>,
)

/** 技能目录的宿主服务契约；后续 ETAP RPC 通过它提供 list/read，不暴露磁盘路径。 */
interface EtaSkillCatalog {
    fun list(): List<EtaSkillSummary>
    fun read(id: String): EtaSkillContent?
}

/**
 * 插件命名空间存储契约。
 *
 * 每个 owner 只能读写自己的相对路径，宿主负责路径逃逸检查、大小上限和原子写入。
 */
interface EtaStorageService {
    fun read(ownerId: String, relativePath: String): ByteArray?
    fun write(ownerId: String, relativePath: String, bytes: ByteArray): Boolean
    fun list(ownerId: String, prefix: String = ""): List<String>
    fun delete(ownerId: String, relativePath: String): Boolean
}

/**
 * 纯文件实现的作用域存储；不依赖 Android API，可独立测试。
 *
 * 安全约束：
 * - owner 只允许 `[a-z0-9][a-z0-9._-]{1,63}`；
 * - 相对路径规范化后必须仍在 owner 根目录内；
 * - 单文件写入超过上限直接拒绝；
 * - 通过临时文件 + rename 完成原子写入，失败不污染目标文件。
 */
class EtaScopedStorageService(
    private val root: File,
    private val maxFileBytes: Int = DEFAULT_MAX_FILE_BYTES,
) : EtaStorageService {
    override fun read(ownerId: String, relativePath: String): ByteArray? {
        val file = resolve(ownerId, relativePath) ?: return null
        if (!file.isFile) return null
        if (file.length() > maxFileBytes) return null
        return runCatching { file.readBytes() }.getOrNull()
    }

    override fun write(ownerId: String, relativePath: String, bytes: ByteArray): Boolean {
        if (bytes.size > maxFileBytes) return false
        val file = resolve(ownerId, relativePath) ?: return false
        val parent = file.parentFile ?: return false
        return runCatching {
            if (!parent.exists() && !parent.mkdirs()) return false
            val temp = File(parent, ".${file.name}.${System.nanoTime()}.tmp")
            try {
                temp.writeBytes(bytes)
                if (!temp.renameTo(file)) {
                    if (file.exists()) file.delete()
                    if (!temp.renameTo(file)) return false
                }
                true
            } finally {
                if (temp.exists()) temp.delete()
            }
        }.getOrDefault(false)
    }

    override fun list(ownerId: String, prefix: String): List<String> {
        if (!OWNER_PATTERN.matches(ownerId)) return emptyList()
        val ownerRoot = File(root, ownerId)
        if (!ownerRoot.isDirectory) return emptyList()
        val canonicalRoot = runCatching { ownerRoot.canonicalFile }.getOrNull() ?: return emptyList()
        val normalizedPrefix = prefix.replace('\\', '/').trimStart('/')
        return canonicalRoot.walkTopDown()
            .filter { it.isFile && !it.name.endsWith(".tmp") }
            .mapNotNull { file ->
                val relative = runCatching { file.canonicalFile.relativeTo(canonicalRoot).invariantSeparatorsPath }
                    .getOrNull() ?: return@mapNotNull null
                relative.takeIf { it.startsWith(normalizedPrefix) }
            }
            .sorted()
            .toList()
    }

    override fun delete(ownerId: String, relativePath: String): Boolean {
        val file = resolve(ownerId, relativePath) ?: return false
        return file.isFile && file.delete()
    }

    private fun resolve(ownerId: String, relativePath: String): File? {
        if (!OWNER_PATTERN.matches(ownerId)) return null
        val normalized = relativePath.replace('\\', '/').trim()
        if (normalized.isBlank() || normalized.startsWith("/") || normalized.contains("../")) return null
        val ownerRoot = File(root, ownerId)
        val candidate = File(ownerRoot, normalized)
        return runCatching {
            val canonicalRoot = ownerRoot.canonicalFile
            val canonicalCandidate = candidate.canonicalFile
            val rootPath = canonicalRoot.toPath()
            val candidatePath = canonicalCandidate.toPath()
            if (!candidatePath.startsWith(rootPath) || candidatePath == rootPath) null else canonicalCandidate
        }.getOrNull()
    }

    companion object {
        const val DEFAULT_MAX_FILE_BYTES: Int = 2 * 1024 * 1024
        private val OWNER_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
    }
}

/** 插件自身非敏感设置的只读目录；密钥字段永远不通过这个服务暴露。 */
interface EtaPluginSettingsCatalog {
    fun read(ownerId: String): Map<String, String>?
}

/** 一个已启用外部插件向其他插件提供的 JSON 服务。 */
data class EtaPluginServiceDescriptor(
    val id: String,
    val providerId: String,
    val methods: Set<String>,
)

/**
 * 插件间服务总线：外部插件声明 serviceProviders，其他插件通过受控 hostCall 调用。
 * 调用方与提供方都必须已启用并获授 services 能力。
 */
interface EtaPluginServiceBus {
    fun list(requesterOwnerId: String): List<EtaPluginServiceDescriptor>

    fun call(requesterOwnerId: String, serviceId: String, method: String, argumentsJson: String): String
}

/** 宿主大模型受控调用结果。 */
data class EtaHostModelResponse(
    val content: String,
    val model: String,
    val providerName: String,
    val finishReason: String,
)

/** 宿主大模型调用的可预期失败；由 RPC 转换为稳定错误码。 */
class EtaHostModelException(val code: String, override val message: String) : Exception(message)

/**
 * 插件通过受控 hostCall 调用宿主当前配置的大模型。
 *
 * 插件不能读取 API Key，也不能指定任意服务地址；只能提交提示词/消息，由宿主使用当前模型配置发起请求。
 */
interface EtaHostModelService {
    fun complete(ownerId: String, requestJson: String): EtaHostModelResponse
}

/** 主内核服务键；与 [EtaHostServices] 的字符串词汇表一一对应。 */
object EtaHostServiceKeys {
    val HOST_INFO: EtaServiceKey<EtaHostInfoService> = etaServiceKey(EtaHostServices.HOST_INFO)
    val SKILLS: EtaServiceKey<EtaSkillCatalog> = etaServiceKey(EtaHostServices.SKILLS)
    val STORAGE: EtaServiceKey<EtaStorageService> = etaServiceKey(EtaHostServices.STORAGE)
    val EVENTS: EtaServiceKey<EtaEventBus> = etaServiceKey(EtaHostServices.EVENTS)
    val SETTINGS: EtaServiceKey<EtaPluginSettingsCatalog> = etaServiceKey(EtaHostServices.SETTINGS)
    val SIDECARS: EtaServiceKey<EtaSidecarCatalog> = etaServiceKey(EtaHostServices.SIDECAR)
    val PLUGIN_SERVICES: EtaServiceKey<EtaPluginServiceBus> = etaServiceKey(EtaHostServices.PLUGIN_SERVICES)
    val LLM: EtaServiceKey<EtaHostModelService> = etaServiceKey(EtaHostServices.LLM)
}