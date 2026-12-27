package io.github.mangi.eta.ui.screens.plugins

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.plugin.DshGoNativeBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Text

data class DshGoViewAction(
    val id: String,
    val args: JSONObject = JSONObject(),
)

private val dshGoMutedColor = Color(0x14000000)
private val dshGoCardColor = Color(0x0D000000)
private val dshGoAccentColor = Color(0xFF2F6FED)

internal fun dshGoResolveBinding(value: Any?, data: JSONObject?, drafts: Map<String, Any?> = emptyMap()): Any? {
    if (value is JSONObject) {
        if (value.length() == 1 && value.has("$")) {
            return dshGoResolvePath(value.optString("$"), data, drafts)
        }
        if (value.length() == 1 && value.has("=")) {
            return dshGoEvalFormula(value.optString("="), data, drafts) ?: JSONObject.NULL
        }
        val out = JSONObject()
        val keys = value.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            out.put(key, dshGoWrap(dshGoResolveBinding(value.opt(key), data, drafts)))
        }
        val bind = out.optString("bind")
        if (bind.startsWith("data.") && !out.has("_bound")) {
            val bound = if (drafts.containsKey(bind)) drafts[bind] else dshGoResolvePath(bind, data, drafts)
            out.put("_bound", dshGoWrap(bound))
        }
        return out
    }
    if (value is JSONArray) {
        val out = JSONArray()
        for (index in 0 until value.length()) {
            out.put(dshGoWrap(dshGoResolveBinding(value.opt(index), data, drafts)))
        }
        return out
    }
    return value
}

private fun dshGoWrap(value: Any?): Any = when (value) {
    null -> JSONObject.NULL
    is JSONObject, is JSONArray, is String, is Number, is Boolean -> value
    else -> value.toString()
}

internal fun dshGoResolvePath(path: String, data: JSONObject?, drafts: Map<String, Any?> = emptyMap()): Any? {
    if (drafts.containsKey(path)) return drafts[path]
    if (data == null || path != "data" && !path.startsWith("data.") && !path.startsWith("data[")) return null
    if (path == "data") return data
    var current: Any? = data
    val suffix = path.removePrefix("data")
    val tokens = Regex("\\.([^.\\[\\]]+)|\\[([0-9]+)]").findAll(suffix)
    var count = 0
    for (match in tokens) {
        if (++count > 16) return null
        val key = match.groupValues[1]
        val index = match.groupValues[2].toIntOrNull()
        current = when {
            key.isNotEmpty() && current is JSONObject -> current.opt(key)
            index != null && current is JSONArray -> if (index in 0 until current.length()) current.opt(index) else null
            else -> null
        }
        if (current == null || current == JSONObject.NULL) return null
    }
    return current
}

internal fun dshGoText(value: Any?): String = when (value) {
    null, JSONObject.NULL -> "—"
    is Boolean -> if (value) "是" else "否"
    is String -> value
    is Number -> {
        val asLong = value.toLong()
        if (value.toDouble() == asLong.toDouble() && kotlin.math.abs(asLong) >= 10_000) {
            String.format("%,d", asLong)
        } else value.toString()
    }
    else -> value.toString()
}

internal fun dshGoAction(node: JSONObject): DshGoViewAction? {
    val raw = node.opt("action") ?: return null
    if (raw is String) return raw.takeIf { it.isNotBlank() }?.let { DshGoViewAction(it) }
    if (raw is JSONObject) {
        val id = raw.optString("id").takeIf { it.isNotBlank() } ?: return null
        val args = raw.optJSONObject("args") ?: JSONObject()
        return DshGoViewAction(id, args)
    }
    return null
}

private fun dshGoMergePatch(target: JSONObject?, patch: Any?): JSONObject {
    val merged = JSONObject()
    if (target != null) {
        val keys = target.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = target.opt(key)
            if (value != null && value != JSONObject.NULL) merged.put(key, value)
        }
    }
    if (patch !is JSONObject) return merged
    val keys = patch.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        val value = patch.opt(key)
        when {
            value == null || value == JSONObject.NULL -> merged.remove(key)
            value is JSONObject -> merged.put(key, dshGoMergePatch(merged.optJSONObject(key), value))
            else -> merged.put(key, value)
        }
    }
    return merged
}

internal fun dshGoToneColor(tone: String): Color = when (tone.lowercase()) {
    "good", "success", "positive" -> Color(0x1A2E7D32)
    "warn", "warning", "caution" -> Color(0x1AEF6C00)
    "bad", "danger", "error", "negative" -> Color(0x1AC62828)
    "info", "note" -> Color(0x1A1565C0)
    else -> dshGoCardColor
}

@Composable
internal fun DshGoNativeView(
    view: JSONObject,
    data: JSONObject? = null,
    modifier: Modifier = Modifier,
    onAction: (DshGoViewAction) -> Unit = {},
) {
    var drafts by remember(view.toString()) { mutableStateOf<Map<String, Any?>>(emptyMap()) }
    var errors by remember(view.toString()) { mutableStateOf<Map<String, String>>(emptyMap()) }
    val resolved = remember(view.toString(), data?.toString(), drafts) {
        dshGoResolveBinding(view, data, drafts) as? JSONObject
    }
    if (resolved == null) {
        Text(text = "插件界面有误", modifier = modifier.padding(12.dp))
        return
    }
    val env = DshGoFormEnv(
        drafts = drafts,
        errors = errors,
        onDraft = { key, value ->
            drafts = if (value == null) drafts - key else drafts + (key to value)
            errors = errors - key
        },
        onErrors = { errors = it },
        onAction = onAction,
    )
    CompositionLocalProvider(LocalDshGoFormEnv provides env) {
        Column(
            modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DshGoNode(node = resolved, depth = 0, onAction = onAction)
        }
    }
}

@Composable
private fun DshGoNode(node: JSONObject, depth: Int, onAction: (DshGoViewAction) -> Unit) {
    if (depth > 16) {
        Text(text = "插件界面层级过深，已截断")
        return
    }
    val type = node.optString("type").lowercase()
    when (type) {
        "stack", "column", "container", "card", "section" -> {
            node.optString("title").takeIf { it.isNotBlank() }?.let { Text(text = it) }
            val children = node.optJSONArray("children")
            if (children != null) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (index in 0 until children.length()) {
                        val child = children.optJSONObject(index) ?: continue
                        DshGoNode(child, depth + 1, onAction)
                    }
                }
            }
            nodeValueRows(node, depth, onAction)
        }
        "row" -> {
            val children = node.optJSONArray("children")
            if (children != null) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (index in 0 until children.length()) {
                        val child = children.optJSONObject(index) ?: continue
                        Box(modifier = Modifier.width(160.dp)) {
                            DshGoNode(child, depth + 1, onAction)
                        }
                    }
                }
            }
        }
        "text", "markdown", "codeblock", "code" -> {
            val text = node.optString("text").ifBlank { node.optString("code") }.ifBlank { node.optString("content") }
            Box(modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(dshGoCardColor).padding(10.dp)) {
                Text(text = dshGoText(text))
            }
        }
        "callout", "banner", "alert" -> {
            val tone = node.optString("tone")
            Box(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                    .background(dshGoToneColor(tone)).padding(10.dp),
            ) {
                Text(text = dshGoText(node.opt("text")))
            }
        }
        "metric", "stat" -> {
            Column(modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(dshGoCardColor).padding(10.dp)) {
                Text(text = dshGoText(node.opt("label")))
                Text(text = dshGoText(node.opt("value")))
                node.optString("caption").takeIf { it.isNotBlank() }?.let { Text(text = it) }
            }
        }
        "keyvalue", "kv" -> {
            val items = node.opt("items")
            Column(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(dshGoCardColor).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                when (items) {
                    is JSONArray -> for (index in 0 until items.length()) {
                        when (val item = items.opt(index)) {
                            is JSONArray -> if (item.length() >= 2) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(text = dshGoText(item.opt(0)))
                                    Text(text = dshGoText(item.opt(1)))
                                }
                            }
                            is JSONObject -> Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(text = dshGoText(item.opt("label") ?: item.opt("name")))
                                Text(text = dshGoText(item.opt("value")))
                            }
                        }
                    }
                    is JSONObject -> {
                        val keys = items.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(text = key)
                                Text(text = dshGoText(items.opt(key)))
                            }
                        }
                    }
                }
            }
        }
        "list" -> {
            val items = node.optJSONArray("items")
            if (items == null || items.length() == 0) {
                Text(text = "暂无数据")
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(dshGoCardColor).padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    for (index in 0 until items.length()) {
                        val item = items.optJSONObject(index) ?: continue
                        val action = dshGoAction(item)
                        Column(
                            modifier = Modifier.fillMaxWidth()
                                .then(if (action != null) Modifier.clickable { onAction(action) } else Modifier)
                                .padding(vertical = 6.dp, horizontal = 4.dp),
                        ) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(text = dshGoText(item.opt("title") ?: item.opt("label")))
                                item.opt("trailing")?.let { if (dshGoText(it).isNotBlank()) Text(text = dshGoText(it)) }
                            }
                            val subtitle = item.optString("subtitle")
                            if (subtitle.isNotBlank()) Text(text = subtitle)
                        }
                    }
                }
            }
        }
        "progress" -> {
            val value = node.optDouble("value", 0.0)
            val max = node.optDouble("max", 100.0).let { if (it <= 0.0) 100.0 else it }
            val fraction = (value / max).coerceIn(0.0, 1.0).toFloat()
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                node.optString("label").takeIf { it.isNotBlank() }?.let { Text(text = it) }
                Box(
                    modifier = Modifier.fillMaxWidth().height(8.dp)
                        .clip(RoundedCornerShape(4.dp)).background(dshGoMutedColor),
                ) {
                    Box(
                        modifier = Modifier.fillMaxWidth(fraction).height(8.dp)
                            .clip(RoundedCornerShape(4.dp)).background(dshGoAccentColor),
                    )
                }
                Text(text = node.optString("caption").ifBlank { "${(fraction * 100).toInt()}%" })
            }
        }
        "table" -> {
            val columns = node.optJSONArray("columns")
            val rows = node.optJSONArray("rows")
            if (rows == null || rows.length() == 0) {
                Text(text = "暂无数据")
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                        .clip(RoundedCornerShape(8.dp)).background(dshGoCardColor).padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (columns != null) {
                        val headers = (0 until columns.length()).joinToString("  |  ") { index ->
                            val column = columns.opt(index)
                            when (column) {
                                is JSONObject -> dshGoText(column.opt("label"))
                                else -> dshGoText(column)
                            }
                        }
                        Text(text = headers)
                    }
                    for (rowIndex in 0 until rows.length()) {
                        val row = rows.optJSONArray(rowIndex) ?: continue
                        val cells = (0 until row.length()).joinToString("  |  ") { dshGoText(row.opt(it)) }
                        Text(text = cells)
                    }
                }
            }
        }
        "actions", "buttons" -> {
            val items = node.optJSONArray("items")
            if (items != null) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (index in 0 until items.length()) {
                        val item = items.optJSONObject(index) ?: continue
                        val action = dshGoAction(item)
                        if (action != null) {
                            DshGoActionButton(label = dshGoText(item.opt("label")), primary = item.optString("style") == "primary") {
                                onAction(action)
                            }
                        }
                    }
                }
            }
        }
        "options" -> {
            val optionId = node.optString("id")
            val options = node.optJSONArray("options")
            val multi = node.optBoolean("multi", false)
            val selectedValues = remember(optionId, node.toString()) {
                mutableSetOf<String>().also { set ->
                    when (val selected = node.opt("selected")) {
                        is JSONArray -> for (i in 0 until selected.length()) set.add(dshGoText(selected.opt(i)))
                        is String, is Number, is Boolean -> set.add(dshGoText(selected))
                    }
                }
            }
            if (options != null && optionId.isNotBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (index in 0 until options.length()) {
                        val option = options.optJSONObject(index) ?: continue
                        val value = dshGoText(option.opt("value") ?: option.opt("label"))
                        val selected = value in selectedValues
                        Column(
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                                .background(if (selected) Color(0x222F6FED) else dshGoCardColor)
                                .clickable {
                                    if (multi) {
                                        if (selected) selectedValues.remove(value) else selectedValues.add(value)
                                        val values = JSONArray()
                                        selectedValues.forEach { values.put(it) }
                                        onAction(DshGoViewAction(optionId, JSONObject().put("values", values)))
                                    } else {
                                        selectedValues.clear()
                                        selectedValues.add(value)
                                        onAction(DshGoViewAction(optionId, JSONObject().put("value", value)))
                                    }
                                }.padding(10.dp),
                        ) {
                            Text(text = (if (selected) "✓ " else "") + dshGoText(option.opt("label")))
                            option.optString("description").takeIf { it.isNotBlank() }?.let { Text(text = it) }
                        }
                    }
                }
            }
        }
        "confirm" -> {
            val confirmId = node.optString("id")
            if (confirmId.isNotBlank()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DshGoActionButton(label = node.optString("confirmLabel").ifBlank { "确认" }, primary = true) {
                        onAction(DshGoViewAction(confirmId, JSONObject().put("confirmed", true)))
                    }
                    DshGoActionButton(label = node.optString("cancelLabel").ifBlank { "取消" }, primary = false) {
                        onAction(DshGoViewAction(confirmId, JSONObject().put("confirmed", false)))
                    }
                }
            }
        }
        "steps", "timeline" -> {
            val items = node.optJSONArray("items")
            if (items != null) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (index in 0 until items.length()) {
                        val item = items.optJSONObject(index) ?: continue
                        val status = item.optString("status")
                        val marker = when (status) {
                            "done", "completed" -> "✓"
                            "current", "active" -> "●"
                            "failed", "error" -> "✕"
                            else -> "○"
                        }
                        Column(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(dshGoCardColor).padding(8.dp)) {
                            Text(text = "$marker ${dshGoText(item.opt("label") ?: item.opt("title"))}")
                            item.optString("detail").takeIf { it.isNotBlank() }?.let { Text(text = it) }
                        }
                    }
                }
            }
        }
        "chart" -> {
            val categories = node.optJSONArray("categories")
            val series = node.optJSONArray("series")
            Column(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(dshGoCardColor).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val firstSeries = if (series != null && series.length() > 0) series.optJSONObject(0) else null
                val values = firstSeries?.optJSONArray("values")
                if (categories != null && values != null) {
                    val maxValue = (0 until values.length()).maxOfOrNull { values.optDouble(it, 0.0) } ?: 0.0
                    for (index in 0 until minOf(categories.length(), values.length())) {
                        val value = values.optDouble(index, 0.0)
                        val fraction = if (maxValue > 0.0) (value / maxValue).coerceIn(0.0, 1.0).toFloat() else 0f
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(modifier = Modifier.width(72.dp)) { Text(text = dshGoText(categories.opt(index))) }
                            Box(modifier = Modifier.weight(1f).height(8.dp).clip(RoundedCornerShape(4.dp)).background(dshGoMutedColor)) {
                                Box(modifier = Modifier.fillMaxWidth(fraction).height(8.dp).background(dshGoAccentColor))
                            }
                            Text(text = dshGoText(value) + node.optString("unit"))
                        }
                    }
                } else {
                    Text(text = "图表数据不可用")
                }
                node.optString("caption").takeIf { it.isNotBlank() }?.let { Text(text = it) }
            }
        }
        "compare" -> {
            val items = node.optJSONArray("items")
            if (items != null) {
                Row(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (index in 0 until items.length()) {
                        val item = items.optJSONObject(index) ?: continue
                        Column(
                            modifier = Modifier.width(180.dp).clip(RoundedCornerShape(8.dp)).background(dshGoCardColor).padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(text = dshGoText(item.opt("title")))
                            item.optString("badge").takeIf { it.isNotBlank() }?.let { Text(text = it) }
                            val rows = item.optJSONArray("rows")
                            if (rows != null) for (r in 0 until rows.length()) {
                                val row = rows.optJSONArray(r) ?: continue
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(text = dshGoText(row.opt(0)))
                                    Text(text = dshGoText(row.opt(1)))
                                }
                            }
                        }
                    }
                }
            }
        }
        "image", "avatar" -> {
            val alt = node.optString("alt").ifBlank { node.optString("caption") }
            Box(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(dshGoCardColor).padding(12.dp)) {
                Text(text = if (alt.isNotBlank()) "[图片] $alt" else "[图片]")
            }
        }
        "divider", "separator" -> Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(dshGoMutedColor))
        "spacer" -> Box(modifier = Modifier.height(12.dp))
        "badge", "tag", "chip" -> Box(modifier = Modifier.clip(RoundedCornerShape(12.dp)).background(dshGoCardColor).padding(horizontal = 8.dp, vertical = 4.dp)) {
            Text(text = dshGoText(node.opt("text") ?: node.opt("label")))
        }
        else -> {
            if (!dshGoV2Node(node, depth, { child, childDepth -> DshGoNode(child, childDepth, onAction) }, onAction)) {
                val text = node.optString("text").ifBlank { node.optString("label") }
                Box(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(dshGoCardColor).padding(10.dp)) {
                    Text(text = text.ifBlank { "未支持的插件组件：$type" })
                }
            }
        }
    }
}

@Composable
private fun nodeValueRows(node: JSONObject, depth: Int, onAction: (DshGoViewAction) -> Unit) {
    val nested = node.optJSONObject("data") ?: return
    // 某些插件把子节点放在 data/items 里；这里只做一层通用展开。
    val keys = nested.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        val value = nested.opt(key)
        if (value is JSONObject) DshGoNode(value, depth + 1, onAction)
    }
}

@Composable
internal fun DshGoActionButton(label: String, primary: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier.clip(RoundedCornerShape(8.dp))
            .background(if (primary) dshGoAccentColor else dshGoCardColor)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
    ) {
        Text(text = label)
    }
}

@Composable
internal fun DshGoPanelView(
    ownerId: String,
    pluginId: String,
    panelId: String,
    scope: JSONObject = JSONObject(),
    modifier: Modifier = Modifier,
    onEffect: (JSONObject) -> Unit = {},
) {
    var activePanelId by remember(ownerId, pluginId, panelId) { mutableStateOf(panelId) }
    var reloadToken by remember(ownerId, pluginId, panelId) { mutableStateOf(0) }
    var view by remember(ownerId, pluginId, activePanelId, reloadToken) { mutableStateOf<JSONObject?>(null) }
    var data by remember(ownerId, pluginId, activePanelId, reloadToken) { mutableStateOf<JSONObject?>(null) }
    var error by remember(ownerId, pluginId, activePanelId, reloadToken) { mutableStateOf<String?>(null) }
    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(ownerId, pluginId, activePanelId, reloadToken) {
        view = null
        data = null
        error = null
        val result = withContext(Dispatchers.IO) {
            runCatching { DshGoNativeBridge.view(ownerId, pluginId, activePanelId, scope) }
        }
        result.onSuccess { payload ->
            view = payload.optJSONObject("view")
            data = payload.optJSONObject("data")
            error = if (view == null) "插件没有返回可用视图" else null
        }.onFailure { failure ->
            error = failure.message ?: failure.javaClass.simpleName
        }
    }

    LaunchedEffect(ownerId, pluginId, activePanelId, view != null) {
        if (view == null) return@LaunchedEffect
        while (true) {
            delay(1500)
            val result = withContext(Dispatchers.IO) {
                runCatching { DshGoNativeBridge.data(ownerId, pluginId, activePanelId, scope) }
            }
            result.onSuccess { snapshot ->
                if (snapshot.optBoolean("active", false)) {
                    val next = snapshot.optJSONObject("data")
                    if (next != null) data = next
                    else if (snapshot.opt("data") == JSONObject.NULL) data = null
                }
            }
        }
    }

    when {
        error != null -> Text(text = "插件面板加载失败：$error", modifier = modifier.padding(12.dp))
        view == null -> Text(text = "正在加载插件面板…", modifier = modifier.padding(12.dp))
        else -> DshGoNativeView(
            view = view!!,
            data = data,
            modifier = modifier,
            onAction = { action ->
                coroutineScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            DshGoNativeBridge.invokeAwaitPending(
                                ownerId = ownerId,
                                pluginId = pluginId,
                                contributionId = activePanelId,
                                action = action.id,
                                value = action.args,
                                scope = scope,
                            )
                        }
                    }
                    result.onSuccess { effects ->
                        for (index in 0 until effects.length()) {
                            val effect = effects.optJSONObject(index) ?: continue
                            when (effect.optString("type")) {
                                "refresh" -> {
                                    val target = effect.optString("id")
                                    if (target.isNotBlank() && target != activePanelId) activePanelId = target
                                    reloadToken += 1
                                }
                                "patch" -> data = dshGoMergePatch(data, effect.opt("data"))
                                "open" -> {
                                    val page = effect.optString("page")
                                    if (page.startsWith("panel:")) {
                                        val target = page.removePrefix("panel:")
                                        if (target.isNotBlank()) activePanelId = target
                                    } else onEffect(effect)
                                }
                                else -> onEffect(effect)
                            }
                        }
                    }
                }
            },
        )
    }
}
