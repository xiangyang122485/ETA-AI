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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.plugin.DshGoNativeBridge
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.screens.plugins.DshGoPanelView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class DshGoChatAction(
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
                    DshGoNativeBridge.invoke(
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
