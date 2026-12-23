package io.github.mangi.eta.agent.subagent

import android.content.Context
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class RoleLibraryEntry(
    val id: String,
    val name: String,
    val group: String,
    val emoji: String?,
    val description: String,
)

/** 角色库内置清单（来自 assets/agents/manifest.json），不随文件补种状态变化。 */
internal object RoleLibraryCatalog {
    private var cached: List<RoleLibraryEntry>? = null

    fun entries(context: Context): List<RoleLibraryEntry> {
        cached?.let { return it }
        val loaded = runCatching { parse(readManifest(context)) }.getOrElse {
            AndroidAgentLogger.warn("角色库清单读取失败：${it.message}")
            emptyList()
        }
        cached = loaded
        return loaded
    }

    fun find(context: Context, id: String): RoleLibraryEntry? =
        entries(context).firstOrNull { it.id == id }

    /** 单测和内存受限场景可用，避免持有重复清单。 */
    fun resetForTest() {
        cached = null
    }

    private fun readManifest(context: Context): String =
        context.assets.open(MANIFEST_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }

    private fun parse(raw: String): List<RoleLibraryEntry> {
        val roles = JSONObject(raw).optJSONArray("roles") ?: return emptyList()
        return buildList(roles.length()) {
            for (index in 0 until roles.length()) {
                val role = roles.optJSONObject(index) ?: continue
                val id = role.optString("id").trim()
                if (!SubagentProfileCatalog.isValidName(id)) continue
                add(
                    RoleLibraryEntry(
                        id = id,
                        name = role.optString("name").trim().ifEmpty { id },
                        group = role.optString("group").trim(),
                        emoji = role.optString("emoji").trim().takeUnless { it.isEmpty() },
                        description = role.optString("description").trim(),
                    ),
                )
            }
        }
    }

    private const val MANIFEST_ASSET = "agents/manifest.json"
}

private const val ROLE_LIBRARY_STATE_FILE = ".role-library.json"

@Serializable
internal data class RoleLibraryState(
    val version: Int = 1,
    val deleted: List<String> = emptyList(),
)

/**
 * 记录用户删除过的角色库条目。
 *
 * 角色库文件与普通自定义 Subagent 同目录同格式，删掉后若没有这份记录，下次启动补种会把它带回来。
 */
internal object RoleLibraryStore {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun load(agentsDir: File): Set<String> {
        val file = File(agentsDir, ROLE_LIBRARY_STATE_FILE)
        if (!file.isFile || file.length() > MAX_STATE_BYTES) return emptySet()
        return runCatching {
            json.decodeFromString(RoleLibraryState.serializer(), file.readText(Charsets.UTF_8))
                .deleted
                .toSet()
        }.getOrDefault(emptySet())
    }

    fun recordDeleted(agentsDir: File, id: String) {
        if (!agentsDir.exists() && !agentsDir.mkdirs()) return
        val deleted = load(agentsDir)
        if (id in deleted) return
        runCatching {
            val file = File(agentsDir, ROLE_LIBRARY_STATE_FILE)
            val text = json.encodeToString(
                RoleLibraryState.serializer(),
                RoleLibraryState(deleted = (deleted + id).sorted()),
            )
            file.writeText(text, Charsets.UTF_8)
        }.onFailure {
            AndroidAgentLogger.warn("角色库删除记录写入失败：${it.message}")
        }
    }

    private const val MAX_STATE_BYTES = 512 * 1024L
}

/**
 * 首次启动把 APK 内置的 328 个角色补种到工作区 `agents/`。
 *
 * 种下去的文件就是普通自定义档案，用户可编辑、可删除；只补缺失，不覆盖已有文件。
 */
internal object RoleLibrarySeeder {
    private val mutex = Mutex()

    @Volatile
    private var seeded = false

    /** 单测用：绕过一次性开关，直接对指定目录执行一次补种。 */
    @androidx.annotation.VisibleForTesting
    internal suspend fun seedForTest(context: Context, agentsDir: File): Boolean =
        seed(context, agentsDir)

    suspend fun seedIfNeeded(
        context: Context,
        agentsDir: File = SubagentProfileCatalog.defaultAgentsDir(),
    ) {
        if (seeded) return
        mutex.withLock {
            if (seeded) return
            seeded = seed(context, agentsDir)
        }
    }

    private suspend fun seed(context: Context, agentsDir: File): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val roles = readRoleIds(context)
                if (roles.isEmpty()) return@runCatching false
                val deleted = RoleLibraryStore.load(agentsDir)
                val missing = roles.filter { id ->
                    id !in deleted && !File(agentsDir, "$id.md").exists()
                }
                if (missing.isEmpty()) return@runCatching true
                if (!agentsDir.exists() && !agentsDir.mkdirs()) {
                    AndroidAgentLogger.warn("角色库补种失败：无法创建 ${agentsDir.absolutePath}")
                    return@runCatching false
                }
                var copied = 0
                missing.forEach { id ->
                    val target = File(agentsDir, "$id.md")
                    runCatching {
                        context.assets.open("agents/$id.md").use { input ->
                            target.outputStream().use(input::copyTo)
                        }
                        copied += 1
                    }.onFailure {
                        AndroidAgentLogger.warn("角色库条目写入失败：$id（${it.message}）")
                        target.delete()
                    }
                }
                if (copied > 0) AndroidAgentLogger.info("角色库补种完成：$copied 个角色")
                true
            }.getOrElse {
                AndroidAgentLogger.warn("角色库补种异常：${it.message}")
                false
            }
        }

    private fun readRoleIds(context: Context): List<String> {
        val raw = JSONObject(
            context.assets.open("agents/manifest.json").bufferedReader(Charsets.UTF_8).use { it.readText() },
        ).optJSONArray("roles") ?: JSONArray()
        return buildList(raw.length()) {
            for (index in 0 until raw.length()) {
                val id = raw.optJSONObject(index)?.optString("id")?.trim().orEmpty()
                if (SubagentProfileCatalog.isValidName(id)) add(id)
            }
        }
    }
}
