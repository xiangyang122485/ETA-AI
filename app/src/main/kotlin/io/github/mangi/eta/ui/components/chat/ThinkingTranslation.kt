package io.github.mangi.eta.ui.components.chat

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.config.Prefs
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal data class ThinkingTranslationLanguage(
    val tag: String,
    val displayName: String,
    val promptName: String,
)

internal sealed interface ThinkingTranslationState {
    data object Loading : ThinkingTranslationState
    data class Done(val text: String) : ThinkingTranslationState
    data class Failed(val message: String) : ThinkingTranslationState
}

/**
 * 思考内容自动翻译：只处理 UI 展示层的思考文本，使用多个免登录免费翻译接口，
 * 不向对话模型发额外请求，也不改变模型的思考语言、思考档位或系统提示词。
 */
internal object ThinkingTranslationStore {
    private const val MAX_INPUT_CHARS = 24_000
    private const val CHUNK_CHARS = 3_000
    private const val MYMEMORY_CHUNK_BYTES = 450
    private const val MOZHI_CHUNK_CHARS = 1_000
    private const val LIBRE_CHUNK_CHARS = 1_800
    private const val PROVIDER_COOLDOWN_MS = 45_000L
    private const val HOST_COOLDOWN_MS = 60_000L

    private val AUTO_ORDER = listOf("bing", "google", "mymemory", "mozhi", "libretranslate")
    private val BING_ENDPOINT = "https://edge.microsoft.com/translate/translatetext"
    private val GOOGLE_ENDPOINT = "https://translate.googleapis.com/translate_a/single"
    private val MYMEMORY_ENDPOINT = "https://api.mymemory.translated.net/get"

    // Mozhi 是开源的翻译前端，单个实例可代理 DuckDuckGo(Bing)、Google、MyMemory 等免费引擎。
    private val MOZHI_INSTANCES = listOf(
        "https://mozhi.pussthecat.org",
        "https://mozhi.aryak.me",
        "https://translate.projectsegfau.lt",
        "https://mozhi.ducks.party",
        "https://mozhi.adminforge.de",
        "https://translate.privacyredirect.com",
    )
    private val MOZHI_ENGINES = listOf("duckduckgo", "google", "mymemory")

    // LibreTranslate 公共实例（部分实例会限流或要求自建；作为最后的兜底）。
    private val LIBRETRANSLATE_INSTANCES = listOf(
        "https://translate.terraprint.co",
        "https://lt.vern.cc",
        "https://translate.fedilab.app",
        "https://libretranslate.de",
    )

    val states = mutableStateMapOf<String, ThinkingTranslationState>()
    private val cache = ConcurrentHashMap<String, String>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val providerCooldown = ConcurrentHashMap<String, Long>()
    private val hostCooldown = ConcurrentHashMap<String, Long>()
    private val requestGate = Semaphore(2)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val httpClient: OkHttpClient by lazy {
        AgentHttpClient.client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    fun autoEnabled(context: Context): Boolean = runCatching {
        val prefs = Prefs.localAgentPreferences()
        val default = Prefs.Keys.BOOLEAN_DEFAULTS[Prefs.Keys.AGENT_THINKING_TRANSLATION] ?: true
        prefs?.getBoolean(Prefs.Keys.AGENT_THINKING_TRANSLATION, default) ?: default
    }.getOrDefault(true)

    fun setAutoEnabled(context: Context, enabled: Boolean) {
        runCatching {
            Prefs.localAgentPreferences()?.edit()
                ?.putBoolean(Prefs.Keys.AGENT_THINKING_TRANSLATION, enabled)
                ?.apply()
        }
    }

    fun provider(): String = Prefs.thinkingTranslationProvider()

    fun stateKey(
        messageId: String,
        content: String,
        languageTag: String,
        provider: String,
    ): String = "$messageId:${content.hashCode()}:${content.length}:$languageTag:$provider"

    fun ensure(
        key: String,
        content: String,
        language: ThinkingTranslationLanguage,
        provider: String = provider(),
    ) {
        if (content.isBlank() || states[key] is ThinkingTranslationState.Done || inFlight.contains(key)) return
        val cacheKey = "$provider|${language.tag}|${content.hashCode()}|${content.length}"
        cache[cacheKey]?.let { states[key] = ThinkingTranslationState.Done(it); return }
        states[key] = ThinkingTranslationState.Loading
        if (!inFlight.add(key)) return
        scope.launch {
            val result = runCatching { translate(content, language, provider) }
            states[key] = result.fold(
                onSuccess = { translated ->
                    cache[cacheKey] = translated
                    ThinkingTranslationState.Done(translated)
                },
                onFailure = { failure ->
                    ThinkingTranslationState.Failed(failure.message ?: "翻译失败")
                },
            )
            inFlight.remove(key)
        }
    }

    fun retry(
        key: String,
        content: String,
        language: ThinkingTranslationLanguage,
        provider: String = provider(),
    ) {
        states.remove(key)
        ensure(key, content, language, provider)
    }

    internal fun languageFor(locale: Locale): ThinkingTranslationLanguage {
        val lang = locale.language.lowercase()
        val country = locale.country.uppercase()
        return when (lang) {
            "zh" -> if (country == "TW" || country == "HK" || country == "MO" || locale.toLanguageTag().contains("Hant")) {
                ThinkingTranslationLanguage("zh-TW", "繁體中文", "繁體中文")
            } else {
                ThinkingTranslationLanguage("zh-CN", "简体中文", "简体中文")
            }
            "en" -> ThinkingTranslationLanguage("en", "English", "English")
            "ja" -> ThinkingTranslationLanguage("ja", "日本語", "日语")
            "ko" -> ThinkingTranslationLanguage("ko", "한국어", "韩语")
            "ru" -> ThinkingTranslationLanguage("ru", "Русский", "俄语")
            "fr" -> ThinkingTranslationLanguage("fr", "Français", "法语")
            "de" -> ThinkingTranslationLanguage("de", "Deutsch", "德语")
            "es" -> ThinkingTranslationLanguage("es", "Español", "西班牙语")
            "pt" -> ThinkingTranslationLanguage("pt", "Português", "葡萄牙语")
            "it" -> ThinkingTranslationLanguage("it", "Italiano", "意大利语")
            "ar" -> ThinkingTranslationLanguage("ar", "العربية", "阿拉伯语")
            else -> ThinkingTranslationLanguage(locale.toLanguageTag(), locale.displayLanguage, locale.displayLanguage)
        }
    }

    /** 根据主要书写系统判断是否需要翻译；允许中英混排时翻译占主导的外文段落。 */
    internal fun needsTranslation(text: String, language: ThinkingTranslationLanguage): Boolean {
        val sample = text.trim()
        if (sample.length < 12) return false
        var cjk = 0
        var latin = 0
        var kana = 0
        var hangul = 0
        for (ch in sample) {
            when {
                ch.code in 0x4E00..0x9FFF || ch.code in 0x3400..0x4DBF -> cjk++
                ch in '\u3040'..'\u30FF' -> kana++
                ch in '\uAC00'..'\uD7AF' -> hangul++
                ch.isLetter() && ch.code < 128 -> latin++
            }
        }
        val letters = cjk + latin + kana + hangul
        if (letters < 8) return false
        return when {
            language.tag.startsWith("zh") -> {
                val foreign = latin + kana + hangul
                foreign >= 10 && cjk <= (foreign * 1.2).toInt() + 2
            }
            language.tag.startsWith("ja") -> {
                (latin >= 10 && kana + cjk <= (latin * 1.2).toInt() + 2) ||
                    (kana == 0 && cjk >= 10)
            }
            language.tag.startsWith("ko") -> {
                val foreign = latin + cjk
                foreign >= 10 && hangul <= (foreign * 1.2).toInt() + 2
            }
            language.tag.startsWith("en") -> {
                val foreign = cjk + kana + hangul
                foreign >= 10 && latin <= (foreign * 2.5).toInt() + 4
            }
            else -> cjk + kana + hangul >= 10 || latin >= 12
        }
    }

    private suspend fun translate(
        content: String,
        language: ThinkingTranslationLanguage,
        provider: String,
    ): String = withContext(Dispatchers.IO) {
        requestGate.withPermit {
            val text = content.trim().take(MAX_INPUT_CHARS)
            val chunks = chunkText(text, CHUNK_CHARS)
            val translated = buildString {
                chunks.forEachIndexed { index, chunk ->
                    if (index > 0) append("\n\n")
                    append(translateChunkWithFallback(chunk, language, provider))
                }
            }.trim()
            require(translated.isNotBlank()) { "翻译服务没有返回译文" }
            translated
        }
    }

    private fun translateChunkWithFallback(
        chunk: String,
        language: ThinkingTranslationLanguage,
        preferredProvider: String,
    ): String {
        val order = providerOrder(preferredProvider)
        val errors = mutableListOf<String>()
        for (id in order) {
            try {
                val result = translateSingle(id, chunk, language)
                if (result.isNotBlank()) {
                    providerCooldown.remove(id)
                    return result.trim()
                }
                errors += "$id: 返回空译文"
            } catch (error: Throwable) {
                providerCooldown[id] = System.currentTimeMillis() + PROVIDER_COOLDOWN_MS
                errors += "$id: ${error.message ?: error.javaClass.simpleName}"
            }
        }
        error("所有翻译服务均失败：" + errors.joinToString("；"))
    }

    private fun providerOrder(preferred: String): List<String> {
        if (preferred in AUTO_ORDER) {
            // 手选引擎失败时自动切到其余引擎，避免个别思考块停在原文。
            return listOf(preferred) + AUTO_ORDER.filter { it != preferred }
        }
        val now = System.currentTimeMillis()
        val healthy = AUTO_ORDER.filter { (providerCooldown[it] ?: 0L) <= now }
        val cooling = AUTO_ORDER.filter { it !in healthy }
        return healthy + cooling
    }

    private fun translateSingle(
        id: String,
        chunk: String,
        language: ThinkingTranslationLanguage,
    ): String = when (id) {
        "bing" -> translateWithBing(chunk, language)
        "google" -> translateWithGoogle(chunk, language)
        "mymemory" -> translateWithMyMemory(chunk, language)
        "mozhi" -> translateWithMozhi(chunk, language)
        "libretranslate" -> translateWithLibreTranslate(chunk, language)
        else -> error("未知翻译服务：$id")
    }

    private fun translateWithBing(chunk: String, language: ThinkingTranslationLanguage): String {
        val target = when (language.tag.lowercase()) {
            "zh-cn", "zh-sg", "zh-hans" -> "zh-Hans"
            "zh-tw", "zh-hk", "zh-mo", "zh-hant" -> "zh-Hant"
            else -> language.tag
        }
        val url = "$BING_ENDPOINT?to=${target.encodeQuery()}&isEnterpriseClient=false"
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", MOBILE_UA)
            .header("Accept", "application/json,text/plain,*/*")
            .post(JSONArray().put(chunk).toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("Bing 翻译请求失败（HTTP ${response.code}）")
            val payload = runCatching { JSONArray(response.body?.string().orEmpty()) }.getOrElse {
                error("Bing 返回了无法解析的翻译结果")
            }
            val first = payload.optJSONObject(0) ?: error("Bing 返回了空的翻译结果")
            val translations = first.optJSONArray("translations") ?: error("Bing 返回了空的翻译结果")
            val translated = translations.optJSONObject(0)?.optString("text").orEmpty()
            if (translated.isBlank()) error("Bing 没有返回译文")
            translated
        }
    }

    private fun translateWithGoogle(chunk: String, language: ThinkingTranslationLanguage): String {
        val target = when (language.tag.lowercase()) {
            "zh-cn", "zh-sg", "zh-hans" -> "zh-CN"
            "zh-tw", "zh-hk", "zh-mo", "zh-hant" -> "zh-TW"
            else -> language.tag
        }
        val form = FormBody.Builder()
            .add("client", "gtx")
            .add("sl", "auto")
            .add("tl", target)
            .add("dt", "t")
            .add("q", chunk)
            .build()
        val request = Request.Builder()
            .url(GOOGLE_ENDPOINT)
            .header("User-Agent", MOBILE_UA)
            .header("Accept", "application/json,text/plain,*/*")
            .post(form)
            .build()
        return httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("Google 翻译请求失败（HTTP ${response.code}）")
            val body = response.body?.string().orEmpty()
            if (body.trimStart().startsWith("<")) error("Google 返回了限流或验证页面")
            val payload = runCatching { JSONArray(body) }.getOrElse {
                error("Google 返回了无法解析的翻译结果")
            }
            val segments = payload.optJSONArray(0) ?: error("Google 返回了空的翻译结果")
            val translated = buildString {
                for (index in 0 until segments.length()) {
                    val segment = segments.optJSONArray(index) ?: continue
                    val text = segment.optString(0)
                    if (text.isNotEmpty()) append(text)
                }
            }
            if (translated.isBlank()) error("Google 没有返回译文")
            translated
        }
    }

    private fun translateWithMyMemory(chunk: String, language: ThinkingTranslationLanguage): String {
        val target = myMemoryTarget(language.tag)
        val source = guessSourceLanguage(chunk, target)
        if (source == target) error("MyMemory 无法判断源语言")
        val pieces = splitByUtf8Bytes(chunk, MYMEMORY_CHUNK_BYTES)
        return pieces.joinToString("\n") { piece ->
            val url = "$MYMEMORY_ENDPOINT?q=${piece.encodeQuery()}&langpair=${"$source|$target".encodeQuery()}"
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", MOBILE_UA)
                .header("Accept", "application/json")
                .get()
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("MyMemory 翻译请求失败（HTTP ${response.code}）")
                val payload = runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrElse {
                    error("MyMemory 返回了无法解析的翻译结果")
                }
                val status = payload.opt("responseStatus")?.toString()?.toIntOrNull()
                if (status != null && status != 200) {
                    error("MyMemory 拒绝请求：${payload.optString("responseDetails").take(100)}")
                }
                val translated = payload.optJSONObject("responseData")?.optString("translatedText").orEmpty()
                if (translated.isBlank() || translated.contains("MYMEMORY WARNING", ignoreCase = true)) {
                    error("MyMemory 额度用尽或未返回译文")
                }
                if (translated.equals(piece, ignoreCase = true)) error("MyMemory 返回了原文")
                translated
            }
        }
    }

    private fun translateWithMozhi(chunk: String, language: ThinkingTranslationLanguage): String {
        val pieces = chunkText(chunk, MOZHI_CHUNK_CHARS)
        return pieces.joinToString("\n\n") { piece -> translateMozhiPiece(piece, language) }
    }

    private fun translateMozhiPiece(piece: String, language: ThinkingTranslationLanguage): String {
        val now = System.currentTimeMillis()
        val hosts = MOZHI_INSTANCES.sortedBy { (hostCooldown[it] ?: 0L) > now }
        val errors = mutableListOf<String>()
        for (host in hosts) {
            if ((hostCooldown[host] ?: 0L) > now) continue
            for (engine in MOZHI_ENGINES) {
                val target = mozhiTarget(engine, language.tag)
                val url = "$host/api/translate?engine=${engine.encodeQuery()}" +
                    "&from=auto&to=${target.encodeQuery()}&text=${piece.encodeQuery()}"
                try {
                    val request = Request.Builder()
                        .url(url)
                        .header("User-Agent", MOBILE_UA)
                        .header("Accept", "application/json")
                        .get()
                        .build()
                    httpClient.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) {
                            error("HTTP ${response.code}")
                        }
                        val body = response.body?.string().orEmpty()
                        if (body.trimStart().startsWith("<")) error("返回了网页而不是译文")
                        val payload = JSONObject(body)
                        val translated = payload.optString("translated-text").ifBlank {
                            payload.optString("translated_text")
                        }
                        if (translated.isBlank()) error(payload.optString("error").ifBlank { "没有返回译文" })
                        if (translated.equals(piece, ignoreCase = true)) error("返回了原文")
                        hostCooldown.remove(host)
                        return translated
                    }
                } catch (error: Throwable) {
                    errors += "${host.removePrefix("https://")}/$engine: ${error.message ?: "失败"}"
                }
            }
            hostCooldown[host] = System.currentTimeMillis() + HOST_COOLDOWN_MS
        }
        error("Mozhi 翻译失败（${errors.take(3).joinToString("；")}）")
    }

    private fun translateWithLibreTranslate(chunk: String, language: ThinkingTranslationLanguage): String {
        val pieces = chunkText(chunk, LIBRE_CHUNK_CHARS)
        return pieces.joinToString("\n\n") { piece -> translateLibrePiece(piece, language) }
    }

    private fun translateLibrePiece(piece: String, language: ThinkingTranslationLanguage): String {
        val target = if (language.tag.startsWith("zh", ignoreCase = true)) "zh" else language.tag.substringBefore("-")
        val now = System.currentTimeMillis()
        val hosts = LIBRETRANSLATE_INSTANCES.sortedBy { (hostCooldown[it] ?: 0L) > now }
        val errors = mutableListOf<String>()
        for (host in hosts) {
            if ((hostCooldown[host] ?: 0L) > now) continue
            try {
                val body = JSONObject()
                    .put("q", piece)
                    .put("source", "auto")
                    .put("target", target)
                    .put("format", "text")
                    .toString()
                    .toRequestBody(JSON_MEDIA_TYPE)
                val request = Request.Builder()
                    .url("$host/translate")
                    .header("User-Agent", MOBILE_UA)
                    .header("Accept", "application/json")
                    .post(body)
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) error("HTTP ${response.code}")
                    val payload = JSONObject(response.body?.string().orEmpty())
                    val translated = payload.optString("translatedText")
                    if (translated.isBlank()) error(payload.optString("error").ifBlank { "没有返回译文" })
                    if (translated.equals(piece, ignoreCase = true)) error("返回了原文")
                    hostCooldown.remove(host)
                    return translated
                }
            } catch (error: Throwable) {
                errors += "${host.removePrefix("https://")}: ${error.message ?: "失败"}"
                hostCooldown[host] = System.currentTimeMillis() + HOST_COOLDOWN_MS
            }
        }
        error("LibreTranslate 翻译失败（${errors.take(2).joinToString("；")}）")
    }

    private fun myMemoryTarget(tag: String): String = when (tag.lowercase()) {
        "zh-cn", "zh-sg", "zh-hans", "zh-tw", "zh-hk", "zh-mo", "zh-hant" -> tag
        else -> tag.substringBefore("-")
    }

    private fun mozhiTarget(engine: String, tag: String): String = when (engine) {
        "duckduckgo", "yandex", "deepl" -> if (tag.startsWith("zh", ignoreCase = true)) "zh" else tag.substringBefore("-")
        else -> when (tag.lowercase()) {
            "zh-cn", "zh-hans" -> "zh-CN"
            "zh-tw", "zh-hant" -> "zh-TW"
            else -> tag
        }
    }

    private fun guessSourceLanguage(text: String, target: String): String {
        var cjk = 0
        var latin = 0
        var kana = 0
        var hangul = 0
        var cyrillic = 0
        var arabic = 0
        for (ch in text.take(600)) {
            when {
                ch.code in 0x4E00..0x9FFF || ch.code in 0x3400..0x4DBF -> cjk++
                ch in '\u3040'..'\u30FF' -> kana++
                ch in '\uAC00'..'\uD7AF' -> hangul++
                ch.code in 0x0400..0x04FF -> cyrillic++
                ch.code in 0x0600..0x06FF -> arabic++
                ch.isLetter() && ch.code < 128 -> latin++
            }
        }
        val guess = when {
            kana >= 4 -> "ja"
            hangul >= 4 -> "ko"
            cjk >= 4 && cjk >= latin -> "zh-CN"
            cyrillic >= 4 -> "ru"
            arabic >= 4 -> "ar"
            else -> "en"
        }
        if (guess != target) return guess
        return if (target.startsWith("zh")) "zh-CN" else "en"
    }

    private fun String.encodeQuery(): String = java.net.URLEncoder.encode(this, "UTF-8")

    private fun splitByUtf8Bytes(text: String, maxBytes: Int): List<String> {
        if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return listOf(text)
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var bytes = 0
        fun flush() {
            if (current.isNotEmpty()) {
                result += current.toString().trim()
                current.clear()
                bytes = 0
            }
        }
        for (ch in text) {
            val size = ch.toString().toByteArray(Charsets.UTF_8).size
            if (bytes + size > maxBytes) flush()
            current.append(ch)
            bytes += size
        }
        flush()
        return result.filter { it.isNotBlank() }
    }

    private fun chunkText(text: String, maxChars: Int): List<String> {
        if (text.length <= maxChars) return listOf(text)
        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        for (paragraph in text.split(Regex("\\n{2,}"))) {
            val piece = paragraph.trim()
            if (piece.isEmpty()) continue
            if (piece.length > maxChars) {
                if (current.isNotEmpty()) { chunks += current.toString().trim(); current.clear() }
                var start = 0
                while (start < piece.length) {
                    var end = (start + maxChars).coerceAtMost(piece.length)
                    if (end < piece.length) {
                        val cut = piece.lastIndexOfAny(charArrayOf('\n', '。', '.', '！', '？', ';', '；', ' '), end)
                        if (cut > start + maxChars / 2) end = cut + 1
                    }
                    chunks += piece.substring(start, end).trim()
                    start = end
                }
                continue
            }
            if (current.length + piece.length + 2 > maxChars) {
                chunks += current.toString().trim()
                current.clear()
            }
            if (current.isNotEmpty()) current.append("\n\n")
            current.append(piece)
        }
        if (current.isNotEmpty()) chunks += current.toString().trim()
        return chunks.filter { it.isNotBlank() }
    }

    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
}
