package io.github.mangi.eta.data.repository.migration

import android.content.Context
import androidx.room.withTransaction
import io.github.mangi.eta.agent.auth.ProviderCredential
import io.github.mangi.eta.agent.cloud.CloudDriveCredential
import io.github.mangi.eta.agent.cloud.CloudDriveProvider
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.core.safeStackTrace
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.db.ConversationPlanEntity
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.McpServerEntity
import io.github.mangi.eta.data.db.ScheduledTaskEntity
import io.github.mangi.eta.data.db.SkillRegistryEntity
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.repository.CloudDriveStore
import io.github.mangi.eta.data.repository.backup.EtaBackupRepository
import io.github.mangi.eta.data.repository.backup.EtaBackupSummary
import io.github.mangi.eta.data.repository.KnowledgeRepository
import io.github.mangi.eta.data.repository.McpSecretStore
import io.github.mangi.eta.data.repository.MemoryArchiveRepository
import io.github.mangi.eta.data.repository.ProviderCredentialRepository
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import io.github.mangi.eta.data.repository.SpeechSettingsRepository
import io.github.mangi.eta.data.repository.WebToolsSettingsRepository
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * 完整迁移包：现有 JSON 备份 + 设备上其余可搬数据 + 口令加密的凭据区。
 *
 * 设计口径：
 * - 核心会话/服务商/角色仍复用 [EtaBackupRepository] 的导出与导入，保证与旧备份同一套校验；
 * - 定时任务、MCP、技能、知识库、档案记忆、计划账、偏好设置另走一份 extras；
 * - Keystore 密文不能跨设备解密，凭据区单独用口令 PBKDF2+AES-GCM 重新封装；
 * - Linux 环境、终端工作区、ADB 私钥、通知历史、运行档案与诊断日志不搬（可在新机重建）。
 */
internal object EtaMigrationRepository {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }

    suspend fun export(
        context: Context,
        output: OutputStream,
        passphrase: String?,
    ): EtaMigrationSummary = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val stage = createStage(app)
        var phase = "export_core"
        try {
            val coreFile = File(stage, "backup.json")
            val core = coreFile.outputStream().buffered().use { EtaBackupRepository.export(app, it) }

            phase = "export_extras"
            val extras = collectExtras(app)
            val extrasBytes = json.encodeToString(EtaMigrationExtras.serializer(), extras)
                .toByteArray(Charsets.UTF_8)

            val secrets = passphrase?.takeIf { it.isNotEmpty() }?.let { collectSecrets(app) }
            val secretsBytes = secrets?.let { payload ->
                EtaMigrationCrypto.encrypt(
                    json.encodeToString(EtaMigrationSecrets.serializer(), payload).toByteArray(Charsets.UTF_8),
                    passphrase!!.toCharArray(),
                )
            }

            phase = "write_package"
            var fileBytes = 0L
            EtaMigrationArchive.Writer(output).use { writer ->
                writer.putFile(EtaMigrationFormat.BACKUP_ENTRY, coreFile)
                writer.putBytes(EtaMigrationFormat.EXTRAS_ENTRY, extrasBytes)
                if (secretsBytes != null) writer.putBytes(EtaMigrationFormat.SECRETS_ENTRY, secretsBytes)
                val filesRoot = app.filesDir
                fileBytes += writer.putTree("files/skills", File(filesRoot, "skills"))
                fileBytes += writer.putTree("files/knowledge", File(filesRoot, "knowledge"))
                fileBytes += writer.putTree("files/memory/archive", File(filesRoot, "memory/archive"))
                fileBytes += writer.putTree("files/memory/resources", File(filesRoot, "memory/resources"))
                fileBytes += writer.putTree("files/evolution", File(filesRoot, "evolution"))
                extras.chatBackgroundEntry?.let { entry ->
                    val file = File(filesRoot, entry.removePrefix(EtaMigrationFormat.FILES_PREFIX))
                    if (file.isFile) {
                        writer.putFile(entry, file)
                        fileBytes += file.length()
                    }
                }
                val counts = EtaMigrationCounts(
                    providers = core.providerCount,
                    models = core.modelCount,
                    conversations = core.conversationCount,
                    messages = core.messageCount,
                    characters = core.characterCount,
                    scheduledTasks = extras.scheduledTasks.size,
                    mcpServers = extras.mcpServers.size,
                    skills = extras.skillRegistry.size,
                    knowledgeDocuments = runCatching { KnowledgeRepository.documents().size }.getOrDefault(0),
                    memoryEntries = runCatching { MemoryArchiveRepository.entries().size }.getOrDefault(0),
                    plans = extras.plans.size,
                    settings = extras.settings.size,
                    secrets = secrets?.count ?: 0,
                    fileBytes = fileBytes,
                )
                val manifest = EtaMigrationManifest(
                    exportedAt = System.currentTimeMillis(),
                    appVersion = versionName(app),
                    sourceFilesDir = app.filesDir.absolutePath,
                    hasSecrets = secretsBytes != null,
                    counts = counts,
                )
                writer.putBytes(
                    EtaMigrationFormat.MANIFEST_ENTRY,
                    json.encodeToString(EtaMigrationManifest.serializer(), manifest).toByteArray(Charsets.UTF_8),
                )
                EtaMigrationSummary(manifest)
            }
        } catch (failure: Throwable) {
            logFailure("export", phase, failure)
            throw failure
        } finally {
            stage.deleteRecursively()
        }
    }

    suspend fun inspect(context: Context, input: InputStream): EtaMigrationManifest = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val stage = createStage(app)
        try {
            val packageFile = stagePackage(app, stage, input)
            EtaMigrationArchive.Reader(packageFile).use { reader ->
                readManifest(reader)
            }
        } finally {
            stage.deleteRecursively()
        }
    }

    suspend fun import(
        context: Context,
        input: InputStream,
        passphrase: String?,
        onCommitted: () -> Unit = {},
    ): EtaMigrationSummary = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val stage = createStage(app)
        var phase = "stage_package"
        try {
            val packageFile = stagePackage(app, stage, input)
            val stagedFiles = File(stage, "files")
            EtaMigrationArchive.Reader(packageFile).use { reader ->
                phase = "read_manifest"
                val manifest = readManifest(reader)
                if (manifest.format != EtaMigrationFormat.FORMAT) {
                    throw EtaMigrationException("migration_package_unknown", "不是 Eta 完整迁移包")
                }
                if (manifest.version > EtaMigrationFormat.VERSION) {
                    throw EtaMigrationException(
                        "migration_package_newer",
                        "迁移包来自更新版本的 Eta，请先升级再导入",
                    )
                }

                phase = "stage_backup"
                val backupFile = File(stage, "backup.json")
                reader.extractEntry(
                    EtaMigrationFormat.BACKUP_ENTRY,
                    backupFile,
                    EtaMigrationFormat.MAX_PACKAGE_BYTES,
                )
                phase = "validate_backup"
                backupFile.inputStream().use { EtaBackupRepository.inspect(app, it) }

                phase = "read_extras"
                val extrasBytes = reader.readBytes(
                    EtaMigrationFormat.EXTRAS_ENTRY,
                    EtaMigrationFormat.MAX_JSON_ENTRY_BYTES,
                ) ?: throw EtaMigrationException("migration_package_corrupt", "迁移包缺少扩展数据")
                val extras = json.decodeFromString(EtaMigrationExtras.serializer(), extrasBytes.toString(Charsets.UTF_8))

                phase = "decrypt_secrets"
                val secrets = if (manifest.hasSecrets) {
                    if (passphrase.isNullOrEmpty()) {
                        throw EtaMigrationException(
                            "migration_passphrase_required",
                            "迁移包包含登录凭据，请输入导出时设置的口令",
                        )
                    }
                    val encrypted = reader.readBytes(
                        EtaMigrationFormat.SECRETS_ENTRY,
                        EtaMigrationFormat.MAX_SECRETS_BYTES,
                    ) ?: throw EtaMigrationException("migration_package_corrupt", "迁移包缺少凭据区")
                    val plaintext = EtaMigrationCrypto.decrypt(encrypted, passphrase.toCharArray())
                    json.decodeFromString(
                        EtaMigrationSecrets.serializer(),
                        plaintext.toString(Charsets.UTF_8),
                    )
                } else {
                    EtaMigrationSecrets()
                }

                phase = "extract_files"
                val stageTargets = listOf("skills", "knowledge", "memory/archive", "memory/resources", "evolution")
                stageTargets.forEach { relative ->
                    val target = File(stagedFiles, relative)
                    target.mkdirs()
                    reader.extractTree("${EtaMigrationFormat.FILES_PREFIX}$relative", target)
                }
                extras.chatBackgroundEntry?.let { entry ->
                    val target = File(stage, "background.bin")
                    reader.extractEntry(entry, target, EtaMigrationFormat.MAX_ENTRY_BYTES)
                }
                currentCoroutineContext().ensureActive()
                rewriteFilePaths(stagedFiles, manifest.sourceFilesDir, app.filesDir.absolutePath)

                phase = "import_core"
                val credentials = secrets.providerCredentials.associate {
                    it.providerId to it.credential
                }
                backupFile.inputStream().use { coreInput ->
                    EtaBackupRepository.import(
                        context = app,
                        input = coreInput,
                        onCommitted = onCommitted,
                        restoredCredentials = credentials,
                    )
                }

                phase = "import_extras"
                val filesRoot = app.filesDir
                replaceDirectory(File(filesRoot, "skills"), File(stagedFiles, "skills"))
                replaceDirectory(File(filesRoot, "knowledge"), File(stagedFiles, "knowledge"))
                replaceDirectory(File(filesRoot, "memory/archive"), File(stagedFiles, "memory/archive"))
                replaceDirectory(File(filesRoot, "memory/resources"), File(stagedFiles, "memory/resources"))
                replaceDirectory(File(filesRoot, "evolution"), File(stagedFiles, "evolution"))
                val backgroundPath = installChatBackground(app, stage, extras.chatBackgroundEntry)
                SettingsDataStore.restoreMigrationSettings(extras.settings, backgroundPath)
                applySkillRegistry(app, extras.skillRegistry)
                applyScheduledTasks(app, extras.scheduledTasks)
                applyMcpServers(app, extras.mcpServers, secrets.mcp)
                applyPlans(app, extras.plans)
                applyCredentials(app, secrets)
                EtaMigrationSummary(manifest)
            }
        } catch (failure: Throwable) {
            logFailure("import", phase, failure)
            throw failure
        } finally {
            stage.deleteRecursively()
        }
    }

    private suspend fun collectExtras(context: Context): EtaMigrationExtras {
        val database = EtaDatabase.get(context)
        val background = SettingsDataStore.settings().appearance.chatBackgroundPath?.let { raw ->
            val dir = File(context.filesDir, "appearance").canonicalFile
            val file = runCatching { File(raw).canonicalFile }.getOrNull()
            file?.takeIf {
                it.isFile && it.parentFile == dir && it.name.startsWith("chat-background-")
            }?.let { "${EtaMigrationFormat.FILES_PREFIX}appearance/${it.name}" }
        }
        return EtaMigrationExtras(
            settings = SettingsDataStore.migrationSnapshot(),
            scheduledTasks = database.scheduledTaskDao().allTasks().map { it.toTransfer() },
            mcpServers = database.mcpServerDao().servers().map { it.toTransfer() },
            skillRegistry = database.skillDao().registryEntries().map {
                SkillRegistryTransfer(it.skillId, it.enabled, it.source, it.installState)
            },
            plans = database.conversationPlanDao().all().map {
                PlanTransfer(it.conversationId, it.planJson, it.updatedAt)
            },
            chatBackgroundEntry = background,
        )
    }

    private suspend fun collectSecrets(context: Context): EtaMigrationSecrets {
        val database = EtaDatabase.get(context)
        val providers = database.providerDao().providers().map { it.provider }
            .filter { ProviderAuthModes.isOAuth(it.authMode) }
            .mapNotNull { provider ->
                runCatching { ProviderCredentialRepository.exportCredential(provider.id) }
                    .getOrNull()
                    ?.let { ProviderCredentialTransfer(provider.id, it) }
            }
        val secretStore = McpSecretStore(context)
        val mcp = database.mcpServerDao().servers().mapNotNull { server ->
            runCatching {
                McpSecretTransfer(
                    serverId = server.id,
                    bearerToken = secretStore.bearerToken(server.id).orEmpty(),
                    environment = secretStore.environment(server.id),
                    headers = secretStore.headers(server.id),
                    oauthPayload = secretStore.oauth(server.id),
                    urlKey = secretStore.urlKey(server.id).orEmpty(),
                )
            }.getOrNull()
        }.filter {
            it.bearerToken.isNotBlank() || it.environment.isNotEmpty() || it.headers.isNotEmpty() ||
                !it.oauthPayload.isNullOrBlank() || it.urlKey.isNotBlank()
        }
        val cloudDriveStore = CloudDriveStore(context)
        val cloudDrive = CloudDriveProvider.entries.mapNotNull { provider ->
            runCatching { cloudDriveStore.load(provider) }.getOrNull()?.let { credential ->
                CloudDriveTransfer(
                    provider = provider.id,
                    accessToken = credential.accessToken,
                    refreshToken = credential.refreshToken,
                    clientId = credential.clientId,
                    clientSecret = credential.clientSecret,
                    expiresAtMillis = credential.expiresAtMillis,
                )
            }
        }
        return EtaMigrationSecrets(
            providerCredentials = providers,
            mcp = mcp,
            speech = runCatching { SpeechSettingsRepository.credentials(context) }.getOrNull(),
            webTools = runCatching { WebToolsSettingsRepository.credentials(context) }.getOrNull(),
            cloudDrive = cloudDrive,
        )
    }

    private fun readManifest(reader: EtaMigrationArchive.Reader): EtaMigrationManifest {
        val bytes = reader.readBytes(EtaMigrationFormat.MANIFEST_ENTRY, 1024L * 1024L)
            ?: throw EtaMigrationException("migration_package_corrupt", "迁移包缺少清单")
        return json.decodeFromString(EtaMigrationManifest.serializer(), bytes.toString(Charsets.UTF_8))
    }

    private suspend fun stagePackage(context: Context, stage: File, input: InputStream): File {
        val file = File(stage, "package.zip")
        val cancellation = currentCoroutineContext()
        file.outputStream().buffered().use { output ->
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                cancellation.ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > EtaMigrationFormat.MAX_PACKAGE_BYTES) {
                    throw EtaMigrationException("migration_package_too_large", "迁移包超过大小上限")
                }
                output.write(buffer, 0, read)
            }
        }
        return file
    }

    private suspend fun applyScheduledTasks(context: Context, tasks: List<ScheduledTaskTransfer>) {
        val dao = EtaDatabase.get(context).scheduledTaskDao()
        dao.allTasks().forEach { dao.deleteTask(it.id) }
        if (tasks.isEmpty()) return
        val nowMs = System.currentTimeMillis()
        tasks.distinctBy { it.id }.forEach { transfer ->
            dao.upsertTask(
                transfer.toEntity().copy(
                    name = transfer.name.ifBlank { transfer.prompt.take(40) }.ifBlank { "定时任务" },
                    // 上次运行状态与原设备闹钟不搬过来，导入后由本机重算排期。
                    nextRunAt = null,
                    lastRunAt = null,
                    lastStatus = null,
                    lastSummary = "",
                    consecutiveFailures = 0,
                    autoDisabledReason = null,
                    createdAt = transfer.createdAt.takeIf { it > 0L } ?: nowMs,
                    updatedAt = nowMs,
                ),
            )
        }
        ScheduledTaskRepository.reconcileAfterRestartOrClockChange(
            recomputeAllSchedules = true,
            rescheduleAlarm = true,
            context = context,
        )
    }

    private suspend fun applySkillRegistry(context: Context, entries: List<SkillRegistryTransfer>) {
        if (entries.isEmpty()) return
        val dao = EtaDatabase.get(context).skillDao()
        entries.forEach {
            dao.upsertRegistryEntry(SkillRegistryEntity(it.skillId, it.enabled, it.source, it.installState))
        }
    }

    private suspend fun applyMcpServers(
        context: Context,
        servers: List<McpServerTransfer>,
        secrets: List<McpSecretTransfer>,
    ) {
        val database = EtaDatabase.get(context)
        val dao = database.mcpServerDao()
        val store = McpSecretStore(context)
        // 包里重复 id 只保留第一条，避免主键冲突让整批导入停在半套。
        val imported = servers.distinctBy { it.id }
        val importedIds = imported.mapTo(linkedSetOf()) { it.id }
        val secretById = secrets.associateBy { it.serverId }
        val previousIds = dao.servers().map { it.id }
        // 先写新凭据，再整批换库表行：任一步失败都保留旧服务器与旧凭据。
        imported.forEach { server ->
            val secret = secretById[server.id] ?: return@forEach
            if (secret.bearerToken.isNotBlank()) store.setBearerToken(server.id, secret.bearerToken)
            if (secret.environment.isNotEmpty()) store.setEnvironment(server.id, secret.environment)
            if (secret.headers.isNotEmpty()) store.setHeaders(server.id, secret.headers)
            if (!secret.oauthPayload.isNullOrBlank()) store.setOAuth(server.id, secret.oauthPayload)
            if (secret.urlKey.isNotBlank()) store.setUrlKey(server.id, secret.urlKey)
        }
        database.withTransaction {
            imported.forEach { server ->
                val secret = secretById[server.id]
                dao.delete(server.id)
                // 包里没带凭据时，需要凭据的服务器导入后先停用，等用户补上再连，避免每轮都连接失败。
                dao.insert(server.toEntity().copy(enabled = server.enabled && server.hasRequiredSecret(secret)))
            }
            (previousIds - importedIds).forEach { dao.delete(it) }
        }
        // 提交后再清掉旧凭据；新包没有的字段不能沿用上一台设备的密文。
        previousIds.filter { it !in importedIds }.forEach { removed ->
            runCatching { store.clear(removed) }
            runCatching { store.clearEnvironment(removed) }
        }
        importedIds.forEach { id ->
            val secret = secretById[id]
            if (secret == null) {
                runCatching { store.clear(id) }
                runCatching { store.clearEnvironment(id) }
            } else {
                if (secret.bearerToken.isBlank()) runCatching { store.clearToken(id) }
                if (secret.environment.isEmpty()) runCatching { store.clearEnvironment(id) }
                if (secret.headers.isEmpty()) runCatching { store.clearHeaders(id) }
                if (secret.oauthPayload.isNullOrBlank()) runCatching { store.clearOAuth(id) }
                if (secret.urlKey.isBlank()) runCatching { store.clearUrlKey(id) }
            }
        }
    }

    private suspend fun applyPlans(context: Context, plans: List<PlanTransfer>) {
        if (plans.isEmpty()) return
        val dao = EtaDatabase.get(context).conversationPlanDao()
        plans.forEach { plan ->
            runCatching {
                dao.upsert(ConversationPlanEntity(plan.conversationId, plan.planJson, plan.updatedAt))
            }
        }
    }

    private suspend fun applyCredentials(context: Context, secrets: EtaMigrationSecrets) {
        secrets.speech?.let { runCatching { SpeechSettingsRepository.saveCredentials(context, it) } }
        secrets.webTools?.let { runCatching { WebToolsSettingsRepository.saveCredentials(context, it) } }
        val store = CloudDriveStore(context)
        secrets.cloudDrive.forEach { transfer ->
            val provider = CloudDriveProvider.fromId(transfer.provider) ?: return@forEach
            runCatching {
                store.save(
                    CloudDriveCredential(
                        provider = provider,
                        accessToken = transfer.accessToken,
                        refreshToken = transfer.refreshToken,
                        clientId = transfer.clientId,
                        clientSecret = transfer.clientSecret,
                        expiresAtMillis = transfer.expiresAtMillis,
                    )
                )
            }
        }
    }

    private fun installChatBackground(context: Context, stage: File, entry: String?): String? {
        val dir = File(context.filesDir, "appearance").apply { mkdirs() }
        if (entry == null) {
            dir.listFiles()?.forEach { it.delete() }
            return null
        }
        val staged = File(stage, "background.bin")
        if (!staged.isFile) return null
        // 先拷到临时名再替换，拷贝失败时旧背景仍然可用。
        val temp = File(dir, "chat-background-import.tmp")
        staged.copyTo(temp, overwrite = true)
        dir.listFiles()?.forEach { if (it != temp) it.delete() }
        val target = File(dir, "chat-background-${System.currentTimeMillis()}.jpg")
        if (!temp.renameTo(target)) {
            temp.delete()
            throw EtaMigrationException("migration_restore_failed", "无法写入聊天背景")
        }
        return target.absolutePath
    }

    private fun replaceDirectory(target: File, staged: File) {
        val backup = File(target.parentFile, "${target.name}.eta-old-${System.currentTimeMillis()}")
        val hadTarget = target.exists()
        // 先把旧目录挪开而不是直接删，写新目录失败时可以原样回滚。
        if (hadTarget && !target.renameTo(backup)) {
            throw EtaMigrationException("migration_restore_failed", "无法替换目录：${target.name}")
        }
        try {
            if (staged.isDirectory && !staged.renameTo(target)) {
                staged.copyRecursively(target, overwrite = true)
            }
        } catch (failure: Throwable) {
            if (hadTarget) {
                runCatching { target.deleteRecursively() }
                runCatching { backup.renameTo(target) }
            }
            throw failure
        }
        if (hadTarget) runCatching { backup.deleteRecursively() }
    }

    /** JSONL 里存的是绝对路径；换机或换包名后统一改写到本机 filesDir。 */
    private fun rewriteFilePaths(root: File, oldFilesDir: String, newFilesDir: String) {
        if (oldFilesDir.isBlank() || oldFilesDir == newFilesDir || !root.isDirectory) return
        root.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".jsonl") }
            .forEach { file ->
                val text = runCatching { file.readText() }.getOrNull() ?: return@forEach
                if (!text.contains(oldFilesDir)) return@forEach
                file.writeText(text.replace(oldFilesDir, newFilesDir))
            }
    }

    private fun createStage(context: Context): File =
        File(context.cacheDir, "eta_migration_${UUID.randomUUID()}").apply {
            if (!mkdirs()) throw EtaMigrationException("migration_stage_failed", "无法创建迁移暂存目录")
        }

    private fun versionName(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull().orEmpty()

    private fun logFailure(operation: String, phase: String, failure: Throwable) {
        if (failure is CancellationException) return
        AndroidAgentLogger.error(
            "Agent migration failed: operation=$operation phase=$phase " +
                "type=${failure.safeLogType()}\n${failure.safeStackTrace()}",
        )
    }

    private fun ScheduledTaskEntity.toTransfer() = ScheduledTaskTransfer(
        id = id,
        name = name,
        prompt = prompt,
        triggerKind = triggerKind,
        scheduleJson = scheduleJson,
        misfirePolicy = misfirePolicy,
        misfireWindowMinutes = misfireWindowMinutes,
        quietHoursJson = quietHoursJson,
        deliveryMode = deliveryMode,
        showRunningNotification = showRunningNotification,
        sessionMode = sessionMode,
        dedicatedConversationKey = dedicatedConversationKey,
        modelId = modelId,
        reasoningEffort = reasoningEffort,
        capabilitiesJson = capabilitiesJson,
        timeoutSeconds = timeoutSeconds,
        memo = memo,
        enabled = enabled,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun ScheduledTaskTransfer.toEntity() = ScheduledTaskEntity(
        id = id,
        name = name,
        prompt = prompt,
        enabled = enabled,
        triggerKind = triggerKind,
        scheduleJson = scheduleJson,
        misfirePolicy = misfirePolicy,
        misfireWindowMinutes = misfireWindowMinutes,
        quietHoursJson = quietHoursJson,
        deliveryMode = deliveryMode,
        showRunningNotification = showRunningNotification,
        sessionMode = sessionMode,
        dedicatedConversationKey = dedicatedConversationKey,
        modelId = modelId,
        reasoningEffort = reasoningEffort,
        capabilitiesJson = capabilitiesJson,
        timeoutSeconds = timeoutSeconds,
        memo = memo,
        memoUpdatedAt = 0,
        nextRunAt = null,
        lastRunAt = null,
        lastStatus = null,
        lastSummary = "",
        consecutiveFailures = 0,
        autoDisabledReason = null,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun McpServerEntity.toTransfer() = McpServerTransfer(
        id = id, name = name, url = url, transport = transport, command = command,
        processHost = processHost, enabled = enabled, protocolMode = protocolMode,
        authorizationType = authorizationType, customHeaderNamesJson = customHeaderNamesJson,
        urlKeyParam = urlKeyParam, toolsJson = toolsJson, enabledToolNamesJson = enabledToolNamesJson,
        createdAt = createdAt, sortOrder = sortOrder, lastRefreshedAt = lastRefreshedAt,
        lastProtocolVersion = lastProtocolVersion, toolsExpireAt = toolsExpireAt,
        serverInstructions = serverInstructions, lastSyncError = lastSyncError,
        lastSyncErrorAt = lastSyncErrorAt,
    )

    private fun McpServerTransfer.toEntity() = McpServerEntity(
        id = id, name = name, url = url, transport = transport, command = command,
        processHost = processHost, enabled = enabled, protocolMode = protocolMode,
        authorizationType = authorizationType, customHeaderNamesJson = customHeaderNamesJson,
        urlKeyParam = urlKeyParam, toolsJson = toolsJson, enabledToolNamesJson = enabledToolNamesJson,
        createdAt = createdAt, sortOrder = sortOrder, lastRefreshedAt = lastRefreshedAt,
        lastProtocolVersion = lastProtocolVersion, toolsExpireAt = toolsExpireAt,
        serverInstructions = serverInstructions, lastSyncError = lastSyncError,
        lastSyncErrorAt = lastSyncErrorAt,
    )

    private fun McpServerTransfer.hasRequiredSecret(secret: McpSecretTransfer?): Boolean = when (authorizationType) {
        McpAuthorizationType.BEARER -> !secret?.bearerToken.isNullOrBlank()
        McpAuthorizationType.CUSTOM_HEADERS -> !secret?.headers.isNullOrEmpty()
        McpAuthorizationType.OAUTH2 -> !secret?.oauthPayload.isNullOrBlank()
        McpAuthorizationType.URL_KEY -> !secret?.urlKey.isNullOrBlank()
        else -> true
    }
}