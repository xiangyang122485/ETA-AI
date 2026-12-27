package io.github.mangi.eta.ui.components.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.plugin.DshGoNativeBridge
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.screens.plugins.DshGoPanelView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class DshGoChatAction(
    val pluginId: String,
    val pluginTitle: String,
    val id: String,
    val label: String,
    val effect: Any?,
)

private fun dshGoLocalized(value: Any?, locale: String = "zh-CN"): String = when (value) {
    null, JSONObject.NULL -> ""
    is String -> value
    is JSONObject -> {
        val language = locale.substringBefore('-')
        sequenceOf(locale, language, "en", "zh").map { key ->
            if (value.has(key) && !value.isNull(key)) value.optString(key) else ""
        }.firstOrNull { it.isNotBlank() } ?: run {
            val keys = value.keys()
            var first = ""
            while (keys.hasNext()) {
                val text = value.optString(keys.next())
                if (text.isNotBlank()) { first = text; break }
            }
            first
        }
    }
    else -> value.toString()
}

private fun dshGoEffectsOf(raw: Any?): List<JSONObject> {
    val list = ArrayList<JSONObject>()
    when (raw) {
        is JSONObject -> list.add(raw)
        is JSONArray -> for (index in 0 until raw.length()) raw.optJSONObject(index)?.let { list.add(it) }
        is String -> if (raw.isNotBlank()) runCatching { JSONObject(raw) }.getOrNull()?.let { list.add(it) }
    }
    return list.take(4)
}

/**
 * DSH Go 原生 `composer.actions` / `composer.tools` 的输入框上方胶囊行。
 * 纯协议驱动：不识别插件名；有静态 effect 直接执行，否则走 dshgo.invoke。
 */
@Composable
internal fun DshGoComposerActionsRow(
    ownerId: String,
    draft: String,
    conversationId: String?,
    onInsertText: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var actions by remember(ownerId) { mutableStateOf<List<DshGoChatAction>>(emptyList()) }
    var panelTarget by remember { mutableStateOf<Triple<String, String, String>?>(null) }

    LaunchedEffect(ownerId) {
        val result = withContext(Dispatchers.IO) {
            runCatching { DshGoNativeBridge.contributions(ownerId) }
        }
        result.onSuccess { root ->
            val collected = ArrayList<DshGoChatAction>()
            val plugins = root.optJSONArray("plugins") ?: JSONArray()
            for (index in 0 until plugins.length()) {
                if (collected.size >= 8) break
                val plugin = plugins.optJSONObject(index) ?: continue
                val pluginId = plugin.optString("pluginId")
                if (pluginId.isBlank()) continue
                val contributes = plugin.optJSONObject("contributes") ?: continue
                val title = dshGoLocalized(plugin.opt("title")).ifBlank { plugin.optString("pkg") }
                for (surface in listOf("composer.actions", "composer.tools")) {
                    val items = contributes.optJSONArray(surface) ?: continue
                    for (itemIndex in 0 until items.length()) {
                        if (collected.size >= 8) break
                        val item = items.optJSONObject(itemIndex) ?: continue
                        val id = item.optString("id")
                        val label = dshGoLocalized(item.opt("label")).ifBlank { title }
                        if (id.isBlank() || label.isBlank()) continue
                        if (collected.none { it.pluginId == pluginId && it.id == id }) {
                            collected.add(DshGoChatAction(pluginId, title, id, label, item.opt("effect") ?: item.opt("panel")?.let { panel ->
                                JSONObject().put("type", "open").put("page", "panel:$panel")
                            }))
                        }
                    }
                }
            }
            actions = collected
        }
    }

    fun applyEffect(effect: JSONObject, pluginId: String) {
        when (effect.optString("type")) {
            "toast" -> Toast.makeText(context, effect.optString("text"), Toast.LENGTH_SHORT).show()
            "insert" -> {
                val text = effect.optString("text")
                if (text.isNotEmpty()) onInsertText(text)
            }
            "copy" -> {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("Eta 插件", effect.optString("text")))
                Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
            }
            "link" -> {
                val url = effect.optString("url")
                if (url.startsWith("https://")) {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                        .onFailure { Toast.makeText(context, "无法打开链接", Toast.LENGTH_SHORT).show() }
                }
            }
            "open" -> {
                val page = effect.optString("page")
                if (page.startsWith("panel:")) {
                    val target = page.removePrefix("panel:")
                    if (target.isNotBlank()) panelTarget = Triple(pluginId, target, "插件面板")
                }
            }
            "command" -> Toast.makeText(context, "插件命令：${effect.optString("name").take(40)}", Toast.LENGTH_SHORT).show()
            "refresh", "patch" -> Unit
        }
    }

    fun runStaticOrInvoke(action: DshGoChatAction) {
        val staticEffects = dshGoEffectsOf(action.effect)
        if (staticEffects.isNotEmpty()) {
            staticEffects.forEach { effect ->
                val normalized = if (effect.has("type")) effect else {
                    val keys = effect.keys()
                    if (!keys.hasNext()) return@forEach
                    val key = keys.next()
                    JSONObject().put("type", key).put("text", effect.opt(key)?.toString().orEmpty()).apply {
                        if (key == "open") put("page", effect.optString(key))
                        if (key == "link") put("url", effect.optString(key))
                        if (key == "command") opt(key)?.let { value ->
                            if (value is JSONObject) { put("name", value.optString("name")); put("args", value.optString("args")) }
                            else put("name", value.toString())
                        }
                    }
                }
                applyEffect(normalized, action.pluginId)
            }
            return
        }
        coroutineScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    DshGoNativeBridge.invokeAwaitPending(
                        ownerId = ownerId,
                        pluginId = action.pluginId,
                        contributionId = action.id,
                        surface = "composer.actions",
                        scope = JSONObject().apply {
                            conversationId?.takeIf { it.isNotBlank() }?.let { put("sessionId", it) }
                        },
                        draft = draft.take(16 * 1024),
                        clipboard = clipboardText(context),
                    )
                }
            }
            result.onSuccess { effects ->
                for (index in 0 until effects.length()) {
                    effects.optJSONObject(index)?.let { applyEffect(it, action.pluginId) }
                }
            }.onFailure { failure ->
                Toast.makeText(context, "插件动作失败：${failure.message?.take(60)}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    if (actions.isNotEmpty()) {
        Row(
            modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            actions.forEach { action ->
                Text(
                    text = action.label.take(12),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .heightIn(min = 32.dp)
                        .clip(RoundedCornerShape(50))
                        .background(MiuixTheme.colorScheme.surfaceContainerHigh)
                        .clickable { runStaticOrInvoke(action) }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }

    panelTarget?.let { panel ->
        val (pluginId, panelId, title) = panel
        EtaWindowDialog(
            show = true,
            title = title,
            summary = "DSH Go 原生插件界面",
            onDismissRequest = { panelTarget = null },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
            ) {
                DshGoPanelView(
                    ownerId = ownerId,
                    pluginId = pluginId,
                    panelId = panelId,
                    scope = JSONObject().apply {
                        conversationId?.takeIf { it.isNotBlank() }?.let { put("sessionId", it) }
                    },
                    onEffect = { effect ->
                        when (effect.optString("type")) {
                            "insert" -> {
                                val text = effect.optString("text")
                                if (text.isNotEmpty()) onInsertText(text)
                            }
                            "toast" -> Toast.makeText(context, effect.optString("text"), Toast.LENGTH_SHORT).show()
                            "copy" -> {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                clipboard?.setPrimaryClip(ClipData.newPlainText("Eta 插件", effect.optString("text")))
                                Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                            }
                            "link" -> {
                                val url = effect.optString("url")
                                if (url.startsWith("https://")) {
                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                                }
                            }
                        }
                    },
                )
            }
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                DialogActions(
                    confirmText = "关闭",
                    onCancel = { panelTarget = null },
                    onConfirm = { panelTarget = null },
                )
            }
        }
    }
}

private fun clipboardText(context: Context): String? {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
    val clip = clipboard.primaryClip ?: return null
    if (clip.itemCount <= 0) return null
    return clip.getItemAt(0).coerceToText(context)?.toString()?.take(16 * 1024)
}

private data class DshGoStripItem(
    val pluginId: String,
    val pluginTitle: String,
    val id: String,
    val staticText: String,
    val tone: String,
    val panel: String,
    val live: Boolean,
)

/**
 * DSH Go 原生 `composer.strip` 状态条：输入框上方一行，实时数据按需轮询，空闲由侧车自动释放。
 * 同一时刻只展示一条；生成中让位，不打扰流式输出。
 */
@Composable
internal fun DshGoComposerStripRow(
    ownerId: String,
    draft: String,
    conversationId: String?,
    isStreaming: Boolean,
    onInsertText: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (isStreaming) return
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var items by remember(ownerId) { mutableStateOf<List<DshGoStripItem>>(emptyList()) }
    var liveData by remember { mutableStateOf<JSONObject?>(null) }
    var panelTarget by remember { mutableStateOf<Triple<String, String, String>?>(null) }

    LaunchedEffect(ownerId) {
        val result = withContext(Dispatchers.IO) {
            runCatching { DshGoNativeBridge.contributions(ownerId) }
        }
        result.onSuccess { root ->
            val collected = ArrayList<DshGoStripItem>()
            val plugins = root.optJSONArray("plugins") ?: JSONArray()
            for (index in 0 until plugins.length()) {
                val plugin = plugins.optJSONObject(index) ?: continue
                val pluginId = plugin.optString("pluginId")
                if (pluginId.isBlank()) continue
                val contributes = plugin.optJSONObject("contributes") ?: continue
                val strips = contributes.optJSONArray("composer.strip") ?: continue
                val registered = plugin.optJSONObject("registered")
                val liveIds = registered?.optJSONArray("strips")
                val title = dshGoLocalized(plugin.opt("title")).ifBlank { plugin.optString("pkg") }
                for (itemIndex in 0 until strips.length()) {
                    val item = strips.optJSONObject(itemIndex) ?: continue
                    val id = item.optString("id")
                    if (id.isBlank()) continue
                    var isLive = false
                    if (liveIds != null) {
                        for (liveIndex in 0 until liveIds.length()) {
                            if (liveIds.optString(liveIndex) == id) { isLive = true; break }
                        }
                    }
                    val staticText = dshGoLocalized(item.opt("text")).take(24)
                    if (!isLive && staticText.isBlank()) continue
                    collected.add(
                        DshGoStripItem(
                            pluginId = pluginId,
                            pluginTitle = title,
                            id = id,
                            staticText = staticText,
                            tone = item.optString("tone"),
                            panel = item.optString("panel"),
                            live = isLive,
                        ),
                    )
                }
            }
            items = collected.take(4)
        }
    }

    val active = items.firstOrNull { it.live || it.staticText.isNotBlank() }

    LaunchedEffect(active?.pluginId, active?.id, conversationId) {
        liveData = null
        val strip = active ?: return@LaunchedEffect
        if (!strip.live) return@LaunchedEffect
        val scope = JSONObject().apply {
            conversationId?.takeIf { it.isNotBlank() }?.let { put("sessionId", it) }
        }
        while (true) {
            val result = withContext(Dispatchers.IO) {
                runCatching { DshGoNativeBridge.data(ownerId, strip.pluginId, strip.id, scope, surface = "strip") }
            }
            result.onSuccess { snapshot ->
                val data = snapshot.optJSONObject("data")
                if (data != null) liveData = data
                else if (snapshot.opt("data") == JSONObject.NULL) liveData = JSONObject().put("text", JSONObject.NULL)
            }
            delay(2000)
        }
    }

    fun applyEffect(effect: JSONObject, pluginId: String) {
        when (effect.optString("type")) {
            "toast" -> Toast.makeText(context, effect.optString("text"), Toast.LENGTH_SHORT).show()
            "insert" -> {
                val text = effect.optString("text")
                if (text.isNotEmpty()) onInsertText(text)
            }
            "copy" -> {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("Eta 插件", effect.optString("text")))
                Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
            }
            "link" -> {
                val url = effect.optString("url")
                if (url.startsWith("https://")) {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                        .onFailure { Toast.makeText(context, "无法打开链接", Toast.LENGTH_SHORT).show() }
                }
            }
            "open" -> {
                val page = effect.optString("page")
                if (page.startsWith("panel:")) {
                    val target = page.removePrefix("panel:")
                    if (target.isNotBlank()) panelTarget = Triple(pluginId, target, "插件面板")
                }
            }
            "command" -> Toast.makeText(context, "插件命令：${effect.optString("name").take(40)}", Toast.LENGTH_SHORT).show()
        }
    }

    val strip = active
    val liveText = liveData?.let { data ->
        if (data.isNull("text")) null else data.optString("text").takeIf { it.isNotBlank() }
    }
    val displayText: String? = if (strip != null) {
        if (strip.live) {
            if (liveData == null) strip.staticText.takeIf { it.isNotBlank() } else liveText?.take(24)
        } else strip.staticText.takeIf { it.isNotBlank() }
    } else null

    if (strip != null && displayText != null) {
        Row(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            Text(
                text = displayText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .heightIn(min = 28.dp)
                    .clip(RoundedCornerShape(50))
                    .background(MiuixTheme.colorScheme.surfaceContainer)
                    .clickable {
                        if (strip.panel.isNotBlank()) {
                            panelTarget = Triple(strip.pluginId, strip.panel, strip.pluginTitle)
                        } else {
                            coroutineScope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching {
                                        DshGoNativeBridge.invokeAwaitPending(
                                            ownerId = ownerId,
                                            pluginId = strip.pluginId,
                                            contributionId = strip.id,
                                            surface = "composer.strip",
                                            scope = JSONObject().apply {
                                                conversationId?.takeIf { it.isNotBlank() }?.let { put("sessionId", it) }
                                            },
                                            draft = draft.take(16 * 1024),
                                            clipboard = clipboardText(context),
                                        )
                                    }
                                }
                                result.onSuccess { effects ->
                                    for (index in 0 until effects.length()) {
                                        effects.optJSONObject(index)?.let { applyEffect(it, strip.pluginId) }
                                    }
                                }
                            }
                        }
                    }
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }
    }

    panelTarget?.let { panel ->
        val (pluginId, panelId, title) = panel
        EtaWindowDialog(
            show = true,
            title = title,
            summary = "DSH Go 原生插件界面",
            onDismissRequest = { panelTarget = null },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
            ) {
                DshGoPanelView(
                    ownerId = ownerId,
                    pluginId = pluginId,
                    panelId = panelId,
                    scope = JSONObject().apply {
                        conversationId?.takeIf { it.isNotBlank() }?.let { put("sessionId", it) }
                    },
                    onEffect = { effect ->
                        when (effect.optString("type")) {
                            "insert" -> {
                                val text = effect.optString("text")
                                if (text.isNotEmpty()) onInsertText(text)
                            }
                            "toast" -> Toast.makeText(context, effect.optString("text"), Toast.LENGTH_SHORT).show()
                            "copy" -> {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                clipboard?.setPrimaryClip(ClipData.newPlainText("Eta 插件", effect.optString("text")))
                                Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                            }
                            "link" -> {
                                val url = effect.optString("url")
                                if (url.startsWith("https://")) {
                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                                }
                            }
                        }
                    },
                )
            }
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                DialogActions(
                    confirmText = "关闭",
                    onCancel = { panelTarget = null },
                    onConfirm = { panelTarget = null },
                )
            }
        }
    }
}

internal data class DshGoTurnNote(
    val text: String,
    val tone: String,
)

/**
 * 订阅 DSH Go 原生 `turn.note`：按当前会话拉取各插件给出的回合脚注，供消息列表渲染。
 * 没有已装插件时零请求；离开聊天界面后协程停止，侧车 15 秒空闲自动释放数据源。
 */
@Composable
internal fun rememberDshGoTurnNotes(
    ownerId: String,
    conversationId: String?,
): Map<Int, List<DshGoTurnNote>> {
    var notes by remember(ownerId, conversationId) { mutableStateOf<Map<Int, List<DshGoTurnNote>>>(emptyMap()) }
    LaunchedEffect(ownerId, conversationId) {
        if (conversationId.isNullOrBlank()) {
            notes = emptyMap()
            return@LaunchedEffect
        }
        val targets = withContext(Dispatchers.IO) {
            runCatching {
                val root = DshGoNativeBridge.contributions(ownerId)
                val out = ArrayList<Pair<String, String>>()
                val plugins = root.optJSONArray("plugins") ?: JSONArray()
                for (index in 0 until plugins.length()) {
                    if (out.size >= 8) break
                    val plugin = plugins.optJSONObject(index) ?: continue
                    val pluginId = plugin.optString("pluginId")
                    if (pluginId.isBlank()) continue
                    val contributes = plugin.optJSONObject("contributes") ?: continue
                    val items = contributes.optJSONArray("turn.note") ?: continue
                    for (itemIndex in 0 until items.length()) {
                        if (out.size >= 8) break
                        val id = items.optJSONObject(itemIndex)?.optString("id").orEmpty()
                        if (id.isNotBlank()) out.add(pluginId to id)
                    }
                }
                out
            }.getOrDefault(emptyList())
        }
        if (targets.isEmpty()) {
            notes = emptyMap()
            return@LaunchedEffect
        }
        val scope = JSONObject().put("sessionId", conversationId)
        while (true) {
            val merged = HashMap<Int, MutableList<DshGoTurnNote>>()
            for ((pluginId, id) in targets) {
                val result = withContext(Dispatchers.IO) {
                    runCatching { DshGoNativeBridge.data(ownerId, pluginId, id, scope, surface = "turnNote") }
                }
                result.onSuccess { snapshot ->
                    val data = snapshot.optJSONObject("data") ?: return@onSuccess
                    val keys = data.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val turn = key.toIntOrNull() ?: continue
                        if (turn <= 0) continue
                        val item = data.optJSONObject(key) ?: continue
                        val text = item.optString("text").take(80)
                        if (text.isBlank()) continue
                        merged.getOrPut(turn) { ArrayList() }.add(DshGoTurnNote(text, item.optString("tone")))
                    }
                }
            }
            notes = merged.mapValues { (_, list) -> list.take(4) }
            delay(3000)
        }
    }
    return notes
}

/** 读取某个原生 surface（composer.actions / composer.tools / message.actions）的静态贡献。 */
@Composable
internal fun rememberDshGoSurfaceActions(
    ownerId: String,
    surface: String,
): List<DshGoChatAction> {
    var actions by remember(ownerId, surface) { mutableStateOf<List<DshGoChatAction>>(emptyList()) }
    LaunchedEffect(ownerId, surface) {
        val result = withContext(Dispatchers.IO) {
            runCatching { DshGoNativeBridge.contributions(ownerId) }
        }
        result.onSuccess { root ->
            val collected = ArrayList<DshGoChatAction>()
            val plugins = root.optJSONArray("plugins") ?: JSONArray()
            for (index in 0 until plugins.length()) {
                if (collected.size >= 8) break
                val plugin = plugins.optJSONObject(index) ?: continue
                val pluginId = plugin.optString("pluginId")
                if (pluginId.isBlank()) continue
                val contributes = plugin.optJSONObject("contributes") ?: continue
                val items = contributes.optJSONArray(surface) ?: continue
                val title = dshGoLocalized(plugin.opt("title")).ifBlank { plugin.optString("pkg") }
                for (itemIndex in 0 until items.length()) {
                    if (collected.size >= 8) break
                    val item = items.optJSONObject(itemIndex) ?: continue
                    val id = item.optString("id")
                    val label = dshGoLocalized(item.opt("label")).ifBlank { title }
                    if (id.isBlank() || label.isBlank()) continue
                    if (collected.none { it.pluginId == pluginId && it.id == id }) {
                        collected.add(DshGoChatAction(pluginId, title, id, label, item.opt("effect") ?: item.opt("panel")?.let { panel ->
                            JSONObject().put("type", "open").put("page", "panel:$panel")
                        }))
                    }
                }
            }
            actions = collected
        }
    }
    return actions
}

/** 消息气泡下方的 DSH Go 原生 `message.actions` 操作行。 */
@Composable
internal fun DshGoMessageActionsRow(
    actions: List<DshGoChatAction>,
    ownerId: String,
    messageId: String,
    messageText: String,
    draft: String,
    conversationId: String?,
    onInsertText: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (actions.isEmpty()) return
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var panelTarget by remember { mutableStateOf<Triple<String, String, String>?>(null) }

    fun applyEffect(effect: JSONObject, pluginId: String) {
        when (effect.optString("type")) {
            "toast" -> Toast.makeText(context, effect.optString("text"), Toast.LENGTH_SHORT).show()
            "insert" -> {
                val text = effect.optString("text")
                if (text.isNotEmpty()) onInsertText(text)
            }
            "copy" -> {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("Eta 插件", effect.optString("text")))
                Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
            }
            "link" -> {
                val url = effect.optString("url")
                if (url.startsWith("https://")) {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                        .onFailure { Toast.makeText(context, "无法打开链接", Toast.LENGTH_SHORT).show() }
                }
            }
            "open" -> {
                val page = effect.optString("page")
                if (page.startsWith("panel:")) {
                    val target = page.removePrefix("panel:")
                    if (target.isNotBlank()) panelTarget = Triple(pluginId, target, "插件面板")
                }
            }
            "command" -> Toast.makeText(context, "插件命令：${effect.optString("name").take(40)}", Toast.LENGTH_SHORT).show()
        }
    }

    fun runAction(action: DshGoChatAction) {
        val staticEffects = dshGoEffectsOf(action.effect)
        if (staticEffects.isNotEmpty()) {
            staticEffects.forEach { effect ->
                val normalized = if (effect.has("type")) effect else {
                    val keys = effect.keys()
                    if (!keys.hasNext()) return@forEach
                    val key = keys.next()
                    JSONObject().put("type", key).put("text", effect.opt(key)?.toString().orEmpty()).apply {
                        if (key == "open") put("page", effect.optString(key))
                        if (key == "link") put("url", effect.optString(key))
                        if (key == "command") {
                            val value = effect.opt(key)
                            if (value is JSONObject) { put("name", value.optString("name")); put("args", value.optString("args")) }
                            else put("name", value?.toString().orEmpty())
                        }
                    }
                }
                applyEffect(normalized, action.pluginId)
            }
            return
        }
        coroutineScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    DshGoNativeBridge.invokeAwaitPending(
                        ownerId = ownerId,
                        pluginId = action.pluginId,
                        contributionId = action.id,
                        surface = "message.actions",
                        scope = JSONObject().apply {
                            conversationId?.takeIf { it.isNotBlank() }?.let { put("sessionId", it) }
                            put("messageId", messageId)
                        },
                        draft = draft.take(16 * 1024),
                        clipboard = clipboardText(context),
                        message = messageText.take(16 * 1024),
                    )
                }
            }
            result.onSuccess { effects ->
                for (index in 0 until effects.length()) {
                    effects.optJSONObject(index)?.let { applyEffect(it, action.pluginId) }
                }
            }.onFailure { failure ->
                Toast.makeText(context, "插件动作失败：${failure.message?.take(60)}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        actions.forEach { action ->
            Text(
                text = action.label.take(12),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .heightIn(min = 26.dp)
                    .clip(RoundedCornerShape(50))
                    .background(MiuixTheme.colorScheme.surfaceContainer)
                    .clickable { runAction(action) }
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }

    panelTarget?.let { panel ->
        val (pluginId, panelId, title) = panel
        EtaWindowDialog(
            show = true,
            title = title,
            summary = "DSH Go 原生插件界面",
            onDismissRequest = { panelTarget = null },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
            ) {
                DshGoPanelView(
                    ownerId = ownerId,
                    pluginId = pluginId,
                    panelId = panelId,
                    scope = JSONObject().apply {
                        conversationId?.takeIf { it.isNotBlank() }?.let { put("sessionId", it) }
                        put("messageId", messageId)
                    },
                )
            }
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                DialogActions(
                    confirmText = "关闭",
                    onCancel = { panelTarget = null },
                    onConfirm = { panelTarget = null },
                )
            }
        }
    }
}

/** 会话信息面板里的 DSH Go 原生 `session.actions` 入口。 */
@Composable
internal fun DshGoSessionActionsSection(
    ownerId: String,
    sessionId: String?,
    modifier: Modifier = Modifier,
) {
    val actions = rememberDshGoSurfaceActions(ownerId, "session.actions")
    if (actions.isEmpty() || sessionId.isNullOrBlank()) return
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var panelTarget by remember { mutableStateOf<Triple<String, String, String>?>(null) }

    fun applyEffect(effect: JSONObject, pluginId: String) {
        when (effect.optString("type")) {
            "toast" -> Toast.makeText(context, effect.optString("text"), Toast.LENGTH_SHORT).show()
            "insert", "copy" -> {
                val text = effect.optString("text")
                if (text.isNotEmpty()) {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    clipboard?.setPrimaryClip(ClipData.newPlainText("Eta 插件", text))
                    Toast.makeText(context, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
                }
            }
            "link" -> {
                val url = effect.optString("url")
                if (url.startsWith("https://")) {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                        .onFailure { Toast.makeText(context, "无法打开链接", Toast.LENGTH_SHORT).show() }
                }
            }
            "open" -> {
                val page = effect.optString("page")
                if (page.startsWith("panel:")) {
                    val target = page.removePrefix("panel:")
                    if (target.isNotBlank()) panelTarget = Triple(pluginId, target, "插件面板")
                }
            }
            "command" -> Toast.makeText(context, "插件命令：${effect.optString("name").take(40)}", Toast.LENGTH_SHORT).show()
        }
    }

    fun runAction(action: DshGoChatAction) {
        val staticEffects = dshGoEffectsOf(action.effect)
        if (staticEffects.isNotEmpty()) {
            staticEffects.forEach { effect ->
                val normalized = if (effect.has("type")) effect else {
                    val keys = effect.keys()
                    if (!keys.hasNext()) return@forEach
                    val key = keys.next()
                    JSONObject().put("type", key).put("text", effect.opt(key)?.toString().orEmpty()).apply {
                        if (key == "open") put("page", effect.optString(key))
                        if (key == "link") put("url", effect.optString(key))
                        if (key == "command") {
                            val value = effect.opt(key)
                            if (value is JSONObject) { put("name", value.optString("name")); put("args", value.optString("args")) }
                            else put("name", value?.toString().orEmpty())
                        }
                    }
                }
                applyEffect(normalized, action.pluginId)
            }
            return
        }
        coroutineScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    DshGoNativeBridge.invokeAwaitPending(
                        ownerId = ownerId,
                        pluginId = action.pluginId,
                        contributionId = action.id,
                        surface = "session.actions",
                        scope = JSONObject().put("sessionId", sessionId),
                        clipboard = clipboardText(context),
                    )
                }
            }
            result.onSuccess { effects ->
                for (index in 0 until effects.length()) {
                    effects.optJSONObject(index)?.let { applyEffect(it, action.pluginId) }
                }
            }.onFailure { failure ->
                Toast.makeText(context, "插件动作失败：${failure.message?.take(60)}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text = "插件会话动作", style = MiuixTheme.textStyles.title3)
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            actions.forEach { action ->
                Text(
                    text = action.label.take(12),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .heightIn(min = 32.dp)
                        .clip(RoundedCornerShape(50))
                        .background(MiuixTheme.colorScheme.surfaceContainerHigh)
                        .clickable { runAction(action) }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }

    panelTarget?.let { panel ->
        val (pluginId, panelId, title) = panel
        EtaWindowDialog(
            show = true,
            title = title,
            summary = "DSH Go 原生插件界面",
            onDismissRequest = { panelTarget = null },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
            ) {
                DshGoPanelView(
                    ownerId = ownerId,
                    pluginId = pluginId,
                    panelId = panelId,
                    scope = JSONObject().put("sessionId", sessionId),
                )
            }
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                DialogActions(
                    confirmText = "关闭",
                    onCancel = { panelTarget = null },
                    onConfirm = { panelTarget = null },
                )
            }
        }
    }
}

/** 在首页/会话页上报 DSH Go 生命周期事件（session.opened）。 */
@Composable
internal fun DshGoSessionOpenedEffect(ownerId: String, conversationId: String?) {
    LaunchedEffect(conversationId) {
        val id = conversationId?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        withContext(Dispatchers.IO) {
            runCatching {
                DshGoNativeBridge.hook(
                    ownerId = ownerId,
                    action = "event",
                    event = "session.opened",
                    scope = JSONObject().put("sessionId", id),
                )
            }
        }
    }
}

/** DSH Go `micro` 通道字幕条：只对声明并注册了 micro 的插件按需轮询，没有插件时零请求。 */
@Composable
internal fun DshGoMicroCaptionRow(
    ownerId: String,
    conversationId: String?,
    modifier: Modifier = Modifier,
) {
    var channels by remember(ownerId) { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var caption by remember { mutableStateOf<Pair<String, Int>?>(null) }

    LaunchedEffect(ownerId) {
        val result = withContext(Dispatchers.IO) {
            runCatching { DshGoNativeBridge.contributions(ownerId) }
        }
        result.onSuccess { root ->
            val found = ArrayList<Pair<String, String>>()
            val plugins = root.optJSONArray("plugins") ?: JSONArray()
            for (index in 0 until plugins.length()) {
                val plugin = plugins.optJSONObject(index) ?: continue
                val pluginId = plugin.optString("pluginId")
                if (pluginId.isBlank()) continue
                val capabilities = plugin.optJSONArray("capabilities")
                var hasMicro = false
                if (capabilities != null) {
                    for (capIndex in 0 until capabilities.length()) {
                        if (capabilities.optString(capIndex) == "micro") { hasMicro = true; break }
                    }
                }
                if (!hasMicro) continue
                val registered = plugin.optJSONObject("registered")?.optJSONArray("micro") ?: continue
                for (microIndex in 0 until registered.length()) {
                    val id = registered.optString(microIndex)
                    if (id.isNotBlank()) found.add(pluginId to id)
                }
            }
            channels = found.take(2)
        }
    }

    LaunchedEffect(channels, conversationId) {
        caption = null
        if (channels.isEmpty()) return@LaunchedEffect
        val scope = JSONObject().apply {
            conversationId?.takeIf { it.isNotBlank() }?.let { put("sessionId", it) }
        }
        while (true) {
            var next: Pair<String, Int>? = null
            for ((pluginId, channelId) in channels) {
                val snapshot = withContext(Dispatchers.IO) {
                    runCatching { DshGoNativeBridge.data(ownerId, pluginId, channelId, scope, surface = "micro") }.getOrNull()
                } ?: continue
                val data = snapshot.optJSONObject("data") ?: continue
                val text = dshGoLocalized(data.opt("text")).replace(Regex("[\\u0000-\\u001f]+"), " ").replace(Regex("\\s+"), " ").trim().take(240)
                if (text.isNotBlank()) {
                    next = text to data.optInt("progress", -1)
                    break
                }
            }
            caption = next
            delay(700L)
        }
    }

    val current = caption ?: return
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Text(
            text = current.first,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(MiuixTheme.colorScheme.surfaceContainerHigh)
                .padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}

