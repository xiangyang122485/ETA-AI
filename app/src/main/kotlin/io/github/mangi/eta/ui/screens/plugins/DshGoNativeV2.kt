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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class DshGoFormEnv(
    val drafts: Map<String, Any?>,
    val errors: Map<String, String>,
    val onDraft: (String, Any?) -> Unit,
    val onErrors: (Map<String, String>) -> Unit,
    val onAction: (DshGoViewAction) -> Unit,
)

internal val LocalDshGoFormEnv = staticCompositionLocalOf<DshGoFormEnv?> { null }

private val dshGoInputTypes = setOf(
    "textfield", "number", "stepper", "toggle", "slider", "select",
    "segmented", "chips", "date", "time", "rating",
)

internal fun dshGoEvalFormula(expr: String, data: JSONObject?, drafts: Map<String, Any?>): Any? {
    if (expr.isBlank() || expr.length > 256) return null
    val parser = DshGoFormulaParser(expr, data, drafts)
    val value = parser.parseExpression() ?: return null
    if (!parser.atEnd()) return null
    return if (value.isFinite()) value else null
}

private class DshGoFormulaParser(
    private val text: String,
    private val data: JSONObject?,
    private val drafts: Map<String, Any?>,
) {
    private var index = 0
    private var depth = 0

    fun atEnd(): Boolean {
        skipSpace()
        return index >= text.length
    }

    private fun skipSpace() {
        while (index < text.length && text[index].isWhitespace()) index += 1
    }

    fun parseExpression(): Double? {
        if (++depth > 16) return null
        var left = parseTerm() ?: return null
        while (true) {
            skipSpace()
            if (index >= text.length) break
            val op = text[index]
            if (op != '+' && op != '-') break
            index += 1
            val right = parseTerm() ?: return null
            left = if (op == '+') left + right else left - right
        }
        depth -= 1
        return left
    }

    private fun parseTerm(): Double? {
        var left = parseUnary() ?: return null
        while (true) {
            skipSpace()
            if (index >= text.length) break
            val op = text[index]
            if (op != '*' && op != '/' && op != '%') break
            index += 1
            val right = parseUnary() ?: return null
            left = when (op) {
                '*' -> left * right
                '/' -> if (right == 0.0) return null else left / right
                else -> if (right == 0.0) return null else ((left % right) + right) % right
            }
        }
        return left
    }

    private fun parseUnary(): Double? {
        skipSpace()
        if (index < text.length && (text[index] == '+' || text[index] == '-')) {
            val negate = text[index] == '-'
            index += 1
            val value = parseUnary() ?: return null
            return if (negate) -value else value
        }
        return parsePrimary()
    }

    private fun parsePrimary(): Double? {
        skipSpace()
        if (index >= text.length) return null
        val ch = text[index]
        if (ch == '(') {
            index += 1
            val value = parseExpression() ?: return null
            skipSpace()
            if (index >= text.length || text[index] != ')') return null
            index += 1
            return value
        }
        if (ch.isDigit() || ch == '.') {
            val start = index
            while (index < text.length && (text[index].isDigit() || text[index] == '.')) index += 1
            return text.substring(start, index).toDoubleOrNull()
        }
        if (ch.isLetter() || ch == '_') {
            val start = index
            while (index < text.length && (text[index].isLetterOrDigit() || text[index] == '_' || text[index] == '.')) index += 1
            val ident = text.substring(start, index)
            skipSpace()
            if (index < text.length && text[index] == '(') {
                index += 1
                val args = mutableListOf<Double>()
                skipSpace()
                if (index < text.length && text[index] == ')') {
                    index += 1
                } else {
                    while (true) {
                        val arg = parseExpression() ?: return null
                        args.add(arg)
                        skipSpace()
                        if (index < text.length && text[index] == ',') { index += 1; continue }
                        if (index < text.length && text[index] == ')') { index += 1; break }
                        return null
                    }
                }
                return when (ident) {
                    "abs" -> args.takeIf { it.size == 1 }?.get(0)?.let { kotlin.math.abs(it) }
                    "min" -> if (args.size == 2) minOf(args[0], args[1]) else null
                    "max" -> if (args.size == 2) maxOf(args[0], args[1]) else null
                    "clamp" -> if (args.size == 3) args[0].coerceIn(minOf(args[1], args[2]), maxOf(args[1], args[2])) else null
                    else -> null
                }
            }
            return numericValue(dshGoResolvePath(ident, data, drafts))
        }
        return null
    }

    private fun numericValue(value: Any?): Double? = when (value) {
        is Number -> value.toDouble()
        is String -> value.trim().toDoubleOrNull()
        else -> null
    }
}

private fun numericValue(value: Any?): Double? = when (value) {
    is Number -> value.toDouble()
    is String -> value.trim().toDoubleOrNull()
    else -> null
}

private fun dshGoFormatNumber(value: Double): String {
    val asLong = value.toLong()
    return if (value == asLong.toDouble()) asLong.toString() else value.toString()
}

private fun dshGoJsonValue(value: Any?): Any = when (value) {
    null -> JSONObject.NULL
    is JSONObject, is JSONArray, is String, is Number, is Boolean -> value
    is Collection<*> -> JSONArray().also { array -> value.forEach { array.put(dshGoJsonValue(it)) } }
    else -> value.toString()
}

private fun dshGoCurrentValue(node: JSONObject, env: DshGoFormEnv?): Any? {
    val bind = node.optString("bind")
    if (bind.startsWith("data.") && env != null && env.drafts.containsKey(bind)) return env.drafts[bind]
    if (node.has("_bound")) {
        val bound = node.opt("_bound")
        if (bound != null && bound != JSONObject.NULL) return bound
    }
    val value = node.opt("value")
    return if (value == null || value == JSONObject.NULL) null else value
}

private fun dshGoNamedAction(node: JSONObject, key: String): DshGoViewAction? {
    val raw = node.opt(key) ?: return null
    if (raw is String) return raw.takeIf { it.isNotBlank() }?.let { DshGoViewAction(it) }
    if (raw is JSONObject) {
        val id = raw.optString("id").takeIf { it.isNotBlank() } ?: return null
        val args = raw.optJSONObject("args") ?: JSONObject()
        return DshGoViewAction(id, args)
    }
    return null
}

private fun dshGoCommitField(node: JSONObject, env: DshGoFormEnv, value: Any?) {
    val bind = node.optString("bind")
    val readOnly = node.optBoolean("readOnly", false) || bind.isBlank()
    if (!readOnly) env.onDraft(bind, value)
    val action = dshGoNamedAction(node, "onChange") ?: return
    if (readOnly) return
    val payload = JSONObject()
    val keys = action.args.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        payload.put(key, action.args.opt(key))
    }
    payload.put("bind", bind)
    payload.put("value", dshGoJsonValue(value))
    env.onAction(DshGoViewAction(action.id, payload))
}

private fun dshGoReadChoiceList(options: JSONArray?): List<Pair<String, String>> {
    if (options == null) return emptyList()
    val out = mutableListOf<Pair<String, String>>()
    for (index in 0 until options.length()) {
        when (val item = options.opt(index)) {
            is JSONObject -> {
                val label = dshGoText(item.opt("label"))
                val value = item.optString("value").ifBlank { label }
                out.add(label to value)
            }
            null, JSONObject.NULL -> Unit
            else -> {
                val text = dshGoText(item)
                out.add(text to text)
            }
        }
    }
    return out
}

private fun dshGoIsEmptyValue(value: Any?): Boolean = when (value) {
    null, JSONObject.NULL -> true
    is String -> value.isEmpty()
    is JSONArray -> value.length() == 0
    is Collection<*> -> value.isEmpty()
    else -> false
}

private fun dshGoValidateInput(node: JSONObject, value: Any?): String? {
    val type = node.optString("type").lowercase()
    val label = node.optString("label").ifBlank { "此项" }
    val empty = dshGoIsEmptyValue(value)
    if (node.optBoolean("required", false) && empty) return "请填写$label"
    if (empty) return null
    when (type) {
        "number", "stepper", "slider" -> {
            val number = numericValue(value) ?: return "$label 需要数字"
            val min = node.optDouble("min", Double.NaN)
            val max = node.optDouble("max", Double.NaN)
            if (!min.isNaN() && number < min) return "$label 不能小于 ${dshGoFormatNumber(min)}"
            if (!max.isNaN() && number > max) return "$label 不能大于 ${dshGoFormatNumber(max)}"
            if (node.optBoolean("range", false)) {
                val array = value as? JSONArray ?: return "$label 需要区间"
                if (array.length() != 2) return "$label 需要两个数值"
                val a = array.optDouble(0, Double.NaN)
                val b = array.optDouble(1, Double.NaN)
                if (a.isNaN() || b.isNaN() || a > b) return "$label 区间无效"
            }
        }
        "rating" -> {
            val number = numericValue(value) ?: return "$label 需要评分"
            val max = node.optInt("max", 5).coerceIn(1, 10)
            if (number < 0 || number > max) return "$label 应在 0–$max 之间"
        }
        "textfield", "date", "time" -> {
            val text = value?.toString().orEmpty()
            val minLength = node.optInt("minLength", 0)
            val maxLength = node.optInt("maxLength", 2000).coerceIn(1, 2000)
            if (minLength > 0 && text.length < minLength) return "$label 至少 $minLength 个字符"
            if (text.length > maxLength) return "$label 最多 $maxLength 个字符"
            val pattern = node.optString("pattern")
            val ok = when (pattern) {
                "email" -> Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$").matches(text)
                "integer" -> Regex("^-?\\d+$").matches(text)
                "decimal" -> Regex("^-?\\d+(\\.\\d+)?$").matches(text)
                "alphanumeric" -> Regex("^[A-Za-z0-9]+$").matches(text)
                "slug" -> Regex("^[a-z0-9]+(?:-[a-z0-9]+)*$").matches(text)
                "" -> true
                else -> true
            }
            if (!ok) return "$label 格式不正确"
            if (type == "date") {
                if (!Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(text)) return "$label 日期格式应为 YYYY-MM-DD"
                val minDate = node.optString("minDate")
                val maxDate = node.optString("maxDate")
                if (minDate.isNotBlank() && text < minDate) return "$label 不能早于 $minDate"
                if (maxDate.isNotBlank() && text > maxDate) return "$label 不能晚于 $maxDate"
            }
            if (type == "time" && !Regex("^([01]\\d|2[0-3]):[0-5]\\d$").matches(text)) {
                return "$label 时间格式应为 HH:mm"
            }
        }
        "select", "segmented" -> {
            val choices = dshGoReadChoiceList(node.optJSONArray("options"))
            if (choices.isNotEmpty() && choices.none { it.first == value?.toString() || it.second == value?.toString() }) {
                return "$label 不在可选项内"
            }
        }
        "chips" -> {
            val choices = dshGoReadChoiceList(node.optJSONArray("options"))
            val selected = when (value) {
                is JSONArray -> (0 until value.length()).map { value.optString(it) }
                else -> listOf(value?.toString().orEmpty())
            }
            if (choices.isNotEmpty() && selected.any { picked -> choices.none { it.first == picked || it.second == picked } }) {
                return "$label 含有无效选项"
            }
        }
    }
    return null
}

private fun dshGoCollectInputs(node: JSONObject, out: MutableList<JSONObject>) {
    val type = node.optString("type").lowercase()
    if (type in dshGoInputTypes) {
        val bind = node.optString("bind")
        if (bind.startsWith("data.") && !node.optBoolean("readOnly", false)) out.add(node)
        return
    }
    node.optJSONArray("children")?.let { children ->
        for (index in 0 until children.length()) {
            children.optJSONObject(index)?.let { dshGoCollectInputs(it, out) }
        }
    }
    node.optJSONArray("items")?.let { items ->
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            item.optJSONArray("children")?.let { children ->
                for (childIndex in 0 until children.length()) {
                    children.optJSONObject(childIndex)?.let { dshGoCollectInputs(it, out) }
                }
            }
        }
    }
}

private fun dshGoSubmitForm(form: JSONObject, env: DshGoFormEnv) {
    val fields = mutableListOf<JSONObject>()
    dshGoCollectInputs(form, fields)
    val nextErrors = mutableMapOf<String, String>()
    val values = JSONObject()
    for (field in fields) {
        val bind = field.optString("bind")
        if (!bind.startsWith("data.")) continue
        val value = dshGoCurrentValue(field, env)
        val error = dshGoValidateInput(field, value)
        if (error != null) {
            nextErrors[bind] = error
        } else {
            values.put(bind, dshGoJsonValue(value))
        }
    }
    if (nextErrors.isNotEmpty()) {
        env.onErrors(nextErrors)
        return
    }
    env.onErrors(emptyMap())
    val submit = dshGoNamedAction(form, "submit") ?: return
    val payload = JSONObject()
    val keys = submit.args.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        payload.put(key, submit.args.opt(key))
    }
    payload.put("values", values)
    env.onAction(DshGoViewAction(submit.id, payload))
}

@Composable
internal fun dshGoV2Node(
    node: JSONObject,
    depth: Int,
    renderChild: @Composable (JSONObject, Int) -> Unit,
    onAction: (DshGoViewAction) -> Unit,
): Boolean {
    if (depth > 16) return false
    val env = LocalDshGoFormEnv.current
    val type = node.optString("type").lowercase()
    return when (type) {
        "textfield", "date", "time" -> {
            DshGoV2TextField(node, env)
            true
        }
        "number" -> {
            DshGoV2NumberField(node, env)
            true
        }
        "stepper" -> {
            DshGoV2Stepper(node, env)
            true
        }
        "toggle" -> {
            DshGoV2Toggle(node, env)
            true
        }
        "slider" -> {
            DshGoV2Slider(node, env)
            true
        }
        "select", "segmented", "chips" -> {
            DshGoV2ChoiceField(node, env, type)
            true
        }
        "rating" -> {
            DshGoV2Rating(node, env)
            true
        }
        "form" -> {
            DshGoV2Form(node, env, depth, renderChild)
            true
        }
        "tabs" -> {
            DshGoV2Tabs(node, depth, renderChild);
            true
        }
        "collapsible" -> {
            DshGoV2Collapsible(node, depth, renderChild)
            true
        }
        "accordion" -> {
            DshGoV2Accordion(node, depth, renderChild)
            true
        }
        "carousel" -> {
            DshGoV2Carousel(node, depth, renderChild)
            true
        }
        "grid" -> {
            DshGoV2Grid(node, depth, renderChild)
            true
        }
        "emptystate" -> {
            DshGoV2EmptyState(node, onAction)
            true
        }
        "gallery" -> {
            DshGoV2Gallery(node)
            true
        }
        else -> false
    }
}

@Composable
private fun DshGoFieldError(error: String?) {
    if (!error.isNullOrBlank()) Text(text = "⚠ $error")
}

@Composable
private fun DshGoV2TextField(node: JSONObject, env: DshGoFormEnv?) {
    val type = node.optString("type").lowercase()
    val bind = node.optString("bind")
    val readOnly = node.optBoolean("readOnly", false) || bind.isBlank()
    val value = dshGoCurrentValue(node, env)
    val text = if (value == null || value == JSONObject.NULL) "" else value.toString()
    val label = node.optString("label").ifBlank { if (type == "date") "日期" else if (type == "time") "时间" else "输入" }
    val colors = MiuixTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = label)
        Box(
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(colors.surfaceContainer).padding(10.dp),
        ) {
            if (text.isEmpty() && node.optString("placeholder").isNotBlank()) {
                Text(text = node.optString("placeholder"))
            }
            BasicTextField(
                value = text,
                onValueChange = { next ->
                    if (!readOnly && env != null) dshGoCommitField(node, env, next.take(node.optInt("maxLength", 2000).coerceIn(1, 2000)))
                },
                enabled = !readOnly,
                singleLine = type != "textfield" || !node.optBoolean("multiline", false),
                maxLines = if (type == "textfield" && node.optBoolean("multiline", false)) node.optInt("maxLines", 4).coerceIn(1, 8) else 1,
                textStyle = MiuixTheme.textStyles.body1.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        DshGoFieldError(if (bind.isNotBlank()) env?.errors?.get(bind) else null)
    }
}

@Composable
private fun DshGoV2NumberField(node: JSONObject, env: DshGoFormEnv?) {
    val bind = node.optString("bind")
    val readOnly = node.optBoolean("readOnly", false) || bind.isBlank()
    val value = dshGoCurrentValue(node, env)
    val text = when (value) {
        null, JSONObject.NULL -> ""
        is Number -> dshGoFormatNumber(value.toDouble())
        else -> value.toString()
    }
    val colors = MiuixTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = node.optString("label").ifBlank { "数值" })
        Box(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(colors.surfaceContainer).padding(10.dp)) {
            if (text.isEmpty() && node.optString("placeholder").isNotBlank()) Text(text = node.optString("placeholder"))
            BasicTextField(
                value = text,
                onValueChange = { next ->
                    if (!readOnly && env != null) {
                        val cleaned = next.take(40)
                        val parsed: Any? = when {
                            cleaned.isBlank() -> null
                            else -> cleaned.toDoubleOrNull() ?: cleaned
                        }
                        dshGoCommitField(node, env, parsed)
                    }
                },
                enabled = !readOnly,
                singleLine = true,
                textStyle = MiuixTheme.textStyles.body1.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        DshGoFieldError(if (bind.isNotBlank()) env?.errors?.get(bind) else null)
    }
}

@Composable
private fun DshGoV2Stepper(node: JSONObject, env: DshGoFormEnv?) {
    val bind = node.optString("bind")
    val readOnly = node.optBoolean("readOnly", false) || bind.isBlank()
    val value = dshGoCurrentValue(node, env)?.let { numericValue(it) } ?: 0.0
    val min = node.optDouble("min", -1_000_000_000.0)
    val max = node.optDouble("max", 1_000_000_000.0)
    val step = node.optDouble("step", 1.0).let { if (it > 0.0) it else 1.0 }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = node.optString("label").ifBlank { "步进" })
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DshGoV2SmallButton("−", enabled = !readOnly && value - step >= min - 1e-9) {
                if (env != null) dshGoCommitField(node, env, (value - step).coerceAtLeast(min))
            }
            Text(text = dshGoFormatNumber(value))
            DshGoV2SmallButton("＋", enabled = !readOnly && value + step <= max + 1e-9) {
                if (env != null) dshGoCommitField(node, env, (value + step).coerceAtMost(max))
            }
        }
        DshGoFieldError(if (bind.isNotBlank()) env?.errors?.get(bind) else null)
    }
}

@Composable
private fun DshGoV2Toggle(node: JSONObject, env: DshGoFormEnv?) {
    val bind = node.optString("bind")
    val readOnly = node.optBoolean("readOnly", false) || bind.isBlank()
    val current = when (val value = dshGoCurrentValue(node, env)) {
        is Boolean -> value
        is String -> value.equals("true", true)
        is Number -> value.toInt() != 0
        else -> false
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(dshGoToneColor(if (current) "info" else "muted"))
                .then(if (readOnly) Modifier else Modifier.clickable { if (env != null) dshGoCommitField(node, env, !current) })
                .padding(10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = node.optString("label").ifBlank { "开关" })
            Text(text = if (current) "✓ 已开启" else "○ 已关闭")
        }
        DshGoFieldError(if (bind.isNotBlank()) env?.errors?.get(bind) else null)
    }
}

@Composable
private fun DshGoV2Slider(node: JSONObject, env: DshGoFormEnv?) {
    val bind = node.optString("bind")
    val readOnly = node.optBoolean("readOnly", false) || bind.isBlank()
    val value = dshGoCurrentValue(node, env)?.let { numericValue(it) } ?: node.optDouble("min", 0.0)
    val min = node.optDouble("min", 0.0)
    val max = node.optDouble("max", 100.0).let { if (it <= min) min + 100.0 else it }
    val step = node.optDouble("step", 1.0).let { if (it > 0.0) it else 1.0 }
    val fraction = ((value - min) / (max - min)).coerceIn(0.0, 1.0).toFloat()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(text = node.optString("label").ifBlank { "滑动条" })
            Text(text = dshGoFormatNumber(value))
        }
        Box(modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(Color(0x22000000))) {
            Box(modifier = Modifier.fillMaxWidth(fraction).height(8.dp).background(Color(0xFF2F6FED)))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DshGoV2SmallButton("−", enabled = !readOnly && value - step >= min - 1e-9) {
                if (env != null) dshGoCommitField(node, env, (value - step).coerceAtLeast(min))
            }
            Text(text = "${dshGoFormatNumber(min)} … ${dshGoFormatNumber(max)}")
            DshGoV2SmallButton("＋", enabled = !readOnly && value + step <= max + 1e-9) {
                if (env != null) dshGoCommitField(node, env, (value + step).coerceAtMost(max))
            }
        }
        DshGoFieldError(if (bind.isNotBlank()) env?.errors?.get(bind) else null)
    }
}

@Composable
private fun DshGoV2ChoiceField(node: JSONObject, env: DshGoFormEnv?, type: String) {
    val bind = node.optString("bind")
    val readOnly = node.optBoolean("readOnly", false) || bind.isBlank()
    val choices = dshGoReadChoiceList(node.optJSONArray("options"))
    val current = dshGoCurrentValue(node, env)
    val multi = type == "chips" && node.optBoolean("multi", false)
    val selectedValues: List<String> = when {
        multi && current is JSONArray -> (0 until current.length()).map { current.optString(it) }
        current == null || current == JSONObject.NULL -> emptyList()
        else -> listOf(current.toString())
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = node.optString("label").ifBlank { "选项" })
        if (type == "select") {
            Column(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Color(0x0D000000))) {
                choices.forEach { (label, value) ->
                    val selected = value in selectedValues || label in selectedValues
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .then(if (readOnly) Modifier else Modifier.clickable { if (env != null) dshGoCommitField(node, env, value) })
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(text = label)
                        if (selected) Text(text = "✓")
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                choices.forEach { (label, value) ->
                    val selected = value in selectedValues || label in selectedValues
                    Box(
                        modifier = Modifier.clip(RoundedCornerShape(16.dp))
                            .background(if (selected) Color(0x332F6FED) else Color(0x0D000000))
                            .then(if (readOnly) Modifier else Modifier.clickable {
                                if (env != null) {
                                    if (multi) {
                                        val next = selectedValues.toMutableList()
                                        if (value in next) next.remove(value) else next.add(value)
                                        dshGoCommitField(node, env, JSONArray(next))
                                    } else {
                                        dshGoCommitField(node, env, value)
                                    }
                                }
                            }).padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(text = (if (selected) "✓ " else "") + label)
                    }
                }
            }
        }
        DshGoFieldError(if (bind.isNotBlank()) env?.errors?.get(bind) else null)
    }
}

@Composable
private fun DshGoV2Rating(node: JSONObject, env: DshGoFormEnv?) {
    val bind = node.optString("bind")
    val readOnly = node.optBoolean("readOnly", false) || bind.isBlank()
    val max = node.optInt("max", 5).coerceIn(1, 10)
    val current = dshGoCurrentValue(node, env)?.let { numericValue(it) }?.toInt() ?: 0
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = node.optString("label").ifBlank { "评分" })
        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (star in 1..max) {
                Box(
                    modifier = Modifier.clip(RoundedCornerShape(8.dp))
                        .background(if (star <= current) Color(0x33EF6C00) else Color(0x0D000000))
                        .then(if (readOnly) Modifier else Modifier.clickable { if (env != null) dshGoCommitField(node, env, star) })
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    Text(text = if (star <= current) "★" else "☆")
                }
            }
        }
        DshGoFieldError(if (bind.isNotBlank()) env?.errors?.get(bind) else null)
    }
}

@Composable
private fun DshGoV2Form(
    node: JSONObject,
    env: DshGoFormEnv?,
    depth: Int,
    renderChild: @Composable (JSONObject, Int) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0x0D000000)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        node.optString("label").takeIf { it.isNotBlank() }?.let { Text(text = it) }
        node.optJSONArray("children")?.let { children ->
            for (index in 0 until children.length()) {
                children.optJSONObject(index)?.let { child -> renderChild(child, depth + 1) }
            }
        }
        DshGoActionButton(
            label = node.optString("submitLabel").ifBlank { "提交" },
            primary = true,
        ) {
            if (env != null) dshGoSubmitForm(node, env)
        }
        if (env != null && env.errors.isNotEmpty()) {
            Text(text = "表单有 ${env.errors.size} 项需要修正")
        }
    }
}

@Composable
private fun DshGoV2Tabs(node: JSONObject, depth: Int, renderChild: @Composable (JSONObject, Int) -> Unit) {
    val items = node.optJSONArray("items")
    val labels = (0 until (items?.length() ?: 0)).map { index -> dshGoText(items?.optJSONObject(index)?.opt("label")) }
    var selected by remember(node.toString()) { mutableStateOf(0) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            labels.forEachIndexed { index, label ->
                Box(
                    modifier = Modifier.clip(RoundedCornerShape(16.dp))
                        .background(if (index == selected) Color(0x332F6FED) else Color(0x0D000000))
                        .clickable { selected = index }.padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(text = label)
                }
            }
        }
        items?.optJSONObject(selected)?.optJSONArray("children")?.let { children ->
            for (index in 0 until children.length()) {
                children.optJSONObject(index)?.let { child -> renderChild(child, depth + 1) }
            }
        }
    }
}

@Composable
private fun DshGoV2Collapsible(node: JSONObject, depth: Int, renderChild: @Composable (JSONObject, Int) -> Unit) {
    var expanded by remember(node.toString()) { mutableStateOf(node.optBoolean("expanded", false)) }
    Column(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Color(0x0D000000)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(text = node.optString("label").ifBlank { "展开" })
            Text(text = if (expanded) "▾" else "▸")
        }
        if (expanded) {
            node.optJSONArray("children")?.let { children ->
                for (index in 0 until children.length()) {
                    children.optJSONObject(index)?.let { child -> renderChild(child, depth + 1) }
                }
            }
        }
    }
}

@Composable
private fun DshGoV2Accordion(node: JSONObject, depth: Int, renderChild: @Composable (JSONObject, Int) -> Unit) {
    val items = node.optJSONArray("items")
    var open by remember(node.toString()) {
        mutableStateOf(if (node.optBoolean("expanded", false)) setOf(0) else emptySet())
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (index in 0 until (items?.length() ?: 0)) {
            val item = items?.optJSONObject(index) ?: continue
            val isOpen = index in open
            Column(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Color(0x0D000000)).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { open = if (isOpen) open - index else open + index },
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(text = dshGoText(item.opt("label")))
                    Text(text = if (isOpen) "▾" else "▸")
                }
                if (isOpen) {
                    item.optJSONArray("children")?.let { children ->
                        for (childIndex in 0 until children.length()) {
                            children.optJSONObject(childIndex)?.let { child -> renderChild(child, depth + 1) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DshGoV2Carousel(node: JSONObject, depth: Int, renderChild: @Composable (JSONObject, Int) -> Unit) {
    val items = node.optJSONArray("items")
    val count = items?.length() ?: 0
    var index by remember(node.toString()) { mutableStateOf(0) }
    if (count == 0) return
    val current = index.coerceIn(0, count - 1)
    val item = items?.optJSONObject(current)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item?.opt("label")?.let { if (dshGoText(it).isNotBlank()) Text(text = "${current + 1}/${count} · ${dshGoText(it)}") }
        item?.optJSONArray("children")?.let { children ->
            for (childIndex in 0 until children.length()) {
                children.optJSONObject(childIndex)?.let { child -> renderChild(child, depth + 1) }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DshGoV2SmallButton("上一页", enabled = current > 0) { index = (current - 1).coerceAtLeast(0) }
            DshGoV2SmallButton("下一页", enabled = current < count - 1) { index = (current + 1).coerceAtMost(count - 1) }
        }
    }
}

@Composable
private fun DshGoV2Grid(node: JSONObject, depth: Int, renderChild: @Composable (JSONObject, Int) -> Unit) {
    val children = node.optJSONArray("children") ?: return
    val columns = node.optInt("columns", 2).coerceIn(1, 4)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        var start = 0
        while (start < children.length()) {
            val rowItems = (0 until columns).mapNotNull { offset ->
                children.optJSONObject(start + offset)
            }
            start += columns
            if (rowItems.isNotEmpty()) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    rowItems.forEach { child ->
                        Box(modifier = Modifier.weight(1f)) { renderChild(child, depth + 1) }
                    }
                    repeat(columns - rowItems.size) { Box(modifier = Modifier.weight(1f)) {} }
                }
            }
        }
    }
}

@Composable
private fun DshGoV2EmptyState(node: JSONObject, onAction: (DshGoViewAction) -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0x0D000000)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text = node.optString("icon").ifBlank { "◇" })
        Text(text = dshGoText(node.opt("title")))
        node.optString("message").takeIf { it.isNotBlank() }?.let { Text(text = it) }
        node.optJSONObject("action")?.let { actionItem ->
            val action = dshGoAction(actionItem)
            if (action != null) {
                DshGoActionButton(label = dshGoText(actionItem.opt("label")), primary = true) { onAction(action) }
            }
        }
    }
}

@Composable
private fun DshGoV2Gallery(node: JSONObject) {
    val items = node.optJSONArray("items") ?: return
    val columns = node.optInt("columns", 3).coerceIn(2, 4)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        var start = 0
        while (start < items.length()) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (offset in 0 until columns) {
                    val item = items.optJSONObject(start + offset)
                    Box(modifier = Modifier.weight(1f)) {
                        if (item != null) {
                            val caption = item.optString("caption").ifBlank { item.optString("alt") }
                            Box(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Color(0x0D000000)).padding(8.dp)) {
                                Text(text = caption.ifBlank { "[图片]" })
                            }
                        }
                    }
                }
            }
            start += columns
        }
    }
}

@Composable
private fun DshGoV2SmallButton(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Color(0x0D000000))
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier).padding(horizontal = 10.dp, vertical = 7.dp),
    ) {
        Text(text = label)
    }
}
