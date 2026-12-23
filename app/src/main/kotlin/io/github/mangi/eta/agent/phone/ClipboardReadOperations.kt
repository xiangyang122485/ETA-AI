package io.github.mangi.eta.agent.phone

import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import org.json.JSONObject

/**
 * 读**当前**系统剪贴板，只在 uid 2000 的 PhoneCommandMain 里执行。
 *
 * 为什么走 binder 而不是 ClipboardManager：App 身份在非焦点状态下读到的永远是 null（Android 13+ 的
 * 剪贴板读取限制），而无障碍一关就连兜底都没了。2026-10-29 00:0x 在这台 vivo 上实测：
 * `IClipboard.getPrimaryClip(...)` 的调用方包名报 `com.android.shell` 直接返回真实内容，
 * 报 `android`（systemMain 上下文的自称）则在 `AppOpsService.checkPackage` 就抛——
 * 与 Wi-Fi PSK 那次一模一样，缺的是身份，不是权限。`getPrimaryClipSource` 同时给出"这段是谁复制的"。
 *
 * 这台 ROM 的 IClipboard **没有** AOSP 的 `getHistory()`（方法面全量列过），所以这里只有当前一条，
 * 没有历史；历史那件事的实测结论写在 [ClipboardReadOutcome] 的注释与工具说明里。
 */
internal class ClipboardReadOperations(private val context: Context) {

    fun read(args: JSONObject): JSONObject {
        PhoneOperation.exemptHiddenApis()
        val limit = args.optInt("max_chars", DEFAULT_LIMIT).coerceIn(1, HARD_LIMIT)
        val offset = args.optInt("offset", 0).coerceAtLeast(0)
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
            ?: return ClipboardReadOutcome.serviceMissing()
        val binder = runCatching { serviceField.get(clipboard) }.getOrNull()
            ?: return ClipboardReadOutcome.unreadable("CLIPBOARD_SERVICE_MISSING", "无法获取系统剪贴板服务接口")
        val text = runCatching { call(binder, "getPrimaryClip", SHELL_PACKAGE)?.let(::extract) }
        val hasClip = runCatching { call(binder, "hasPrimaryClip", SHELL_PACKAGE) as? Boolean }.getOrNull()
        val source = runCatching { call(binder, "getPrimaryClipSource", SHELL_PACKAGE) as? String }.getOrNull()
        val failure = text.exceptionOrNull()?.let { ClipboardReadOutcome.cause(it) }
        return ClipboardReadOutcome.build(
            text = text.getOrNull(),
            hasClip = hasClip,
            source = source,
            failure = failure,
            limit = limit,
            offset = offset,
        )
    }

    /** 参数表按类型填：第一个 String 是调用方包名，其余 String 给 null，int 给 0——这是实测通过的那组值。 */
    private fun call(binder: Any, name: String, caller: String): Any? {
        val method = binder.javaClass.methods.firstOrNull { candidate ->
            candidate.name == name && candidate.parameterTypes.count { it == String::class.java } >= 1
        } ?: return null
        val types = method.parameterTypes
        val values = arrayOfNulls<Any?>(types.size)
        var callerFilled = false
        var ints = 0
        for (index in types.indices) {
            val type = types[index]
            values[index] = when {
                type == String::class.java && !callerFilled -> { callerFilled = true; caller }
                type == String::class.java -> null
                type == java.lang.Integer.TYPE -> if (ints == 0) userId else 0
                type == java.lang.Long.TYPE -> 0L
                type == java.lang.Boolean.TYPE -> false
                type == AttributionSource::class.java -> shellAttribution()
                else -> null
            }
            if (type == java.lang.Integer.TYPE) ints++
        }
        return method.invoke(binder, *values)
    }

    private fun extract(clip: Any?): String? {
        if (clip == null) return null
        val first = runCatching {
            clip.javaClass.getMethod("getItemAt", Int::class.javaPrimitiveType).invoke(clip, 0)
        }.getOrNull() ?: return null
        val text = runCatching { first.javaClass.getMethod("getText").invoke(first) as? CharSequence }.getOrNull()
        if (text != null) return text.toString()
        return runCatching {
            first.javaClass.getMethod("coerceToText", Context::class.java).invoke(first, shellContext())
                ?.toString()
        }.getOrNull()
    }

    /** coerceToText 需要一个能报对包名的 Context（HTML/Intent 负载要靠内容解析器展开）。 */
    private fun shellContext(): Context =
        object : ContextWrapper(context) {
            override fun getPackageName(): String = SHELL_PACKAGE

            override fun getOpPackageName(): String = SHELL_PACKAGE

            override fun getAttributionSource(): AttributionSource =
                shellAttribution() ?: super.getAttributionSource()
        }

    private fun shellAttribution(): AttributionSource? =
        runCatching {
            val builderClass = Class.forName("android.content.AttributionSource\$Builder")
            val builder = builderClass.getConstructor(Int::class.javaPrimitiveType)
                .newInstance(android.os.Process.myUid())
            builderClass.getMethod("setPackageName", String::class.java).invoke(builder, SHELL_PACKAGE)
            builderClass.getMethod("build").invoke(builder) as AttributionSource
        }.getOrNull()

    private val userId: Int get() = android.os.Process.myUid() / 100000

    private val serviceField by lazy {
        clipboardManagerClass().getDeclaredField("mService").apply { isAccessible = true }
    }

    private fun clipboardManagerClass(): Class<*> =
        runCatching { Class.forName("android.content.ClipboardManager") }.getOrElse { Any::class.java }

    companion object {
        const val SHELL_PACKAGE = "com.android.shell"
        const val DEFAULT_LIMIT = 8_000

        /** 执行器的 stdout 上限是 768 KB，这里留出足够余量又不许把整段剪贴板灌进会话库。 */
        const val HARD_LIMIT = 64_000
    }
}

/**
 * 三态分开：读到内容 / 系统明确说没有 / 读不到。
 *
 * 中间那一态必须由系统自己说（`hasPrimaryClip=false`）才允许报"剪贴板为空"；
 * 只有 binder 返回 null 而系统没说没有时，写成"空"就是把读不到当成没有——
 * 这台 vivo 上 getPrimaryClip 被抹掉时确实会安静地返回 null。
 */
internal object ClipboardReadOutcome {

    fun build(
        text: String?,
        hasClip: Boolean?,
        source: String?,
        failure: String?,
        limit: Int,
        offset: Int = 0,
    ): JSONObject {
        if (failure != null) return unreadable("CLIPBOARD_READ_DENIED", failure)
        if (text == null) {
            if (hasClip == false) {
                return PhoneOperation.ok("clipboard_read")
                    .put("text", "")
                    .put("chars", 0)
                    .put("empty", true)
            }
            return if (hasClip == true) {
                unreadable(
                    "CLIPBOARD_READ_MASKED",
                    "系统说剪贴板里有内容，但把内容对这次读取抹平了；这不等于剪贴板为空",
                )
            } else {
                unreadable("CLIPBOARD_READ_UNCONFIRMED", "没能从系统取到剪贴板状态，也没有读到内容")
            }
        }
        return page(
            PhoneOperation.ok("clipboard_read"),
            text = text,
            limit = limit,
            offset = offset,
        ).apply { if (source != null) put("source_package", source) }
    }

    /**
     * 剪贴板正文的一页：整段长度照实报，没给完的留下一步。
     *
     * 偏移是按重新读取的当前剪贴板算的——剪贴板本身就是那份留档，所以不把正文压在内存里；
     * 两次 `chars` 不一致就说明用户在这中间复制了新内容，那两页不许拼在一起当同一篇。
     */
    fun page(json: JSONObject, text: String, limit: Int, offset: Int = 0): JSONObject {
        val start = offset.coerceIn(0, text.length)
        val end = (start + limit).coerceAtMost(text.length)
        val hasMore = end < text.length
        json.put("text", text.substring(start, end))
            .put("chars", text.length)
            .put("offset", start)
            .put("truncated", hasMore)
        if (hasMore) json.put("next_offset", end) else json.remove("next_offset")
        // 续读按字符切，切点落在换行之后才算整行开头；不说明的话模型会拿半行去对上一行的结尾。
        // 空页（偏移越界夹到末尾）不算半行：那里根本没有正文可看。
        if (start > 0 && start < end && text[start - 1] != '\n') {
            json.put("starts_midline", true)
                .put("page_note", "续读按字符切页，切点可能落在行中间：这一页开头可能是上一行剩余的部分。" +
                    "这不是内容被改过，也不是剪贴板里有两份。")
        }
        return json
    }

    fun serviceMissing() =
        unreadable("CLIPBOARD_SERVICE_MISSING", "系统剪贴板服务不可用")

    fun cause(failure: Throwable): String {
        val root = generateSequence(failure) { it.cause }
            .filterNot { it is java.lang.reflect.InvocationTargetException }
            .lastOrNull() ?: failure
        return "${root.javaClass.simpleName}: ${root.message?.take(160).orEmpty()}".trim()
    }

    /** 读不到时统一走这里：三句尾巴是给模型看的，不许把没读到讲成"剪贴板为空"或"没有历史"。 */
    fun unreadable(code: String, message: String) =
        PhoneOperation.failure(code, "$message；读不到不等于剪贴板为空，也不等于没有历史")
}
