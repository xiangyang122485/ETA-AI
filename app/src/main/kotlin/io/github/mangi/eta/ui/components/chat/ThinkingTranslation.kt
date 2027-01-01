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
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray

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
 * 思考内容自动翻译：只处理 UI 展示层的思考文本，使用 Bing / Google 的免登录匿名翻译接口，
 * 不向对话模型发额外请求，也不改变模型的思考语言或系统提示词。
 */
internal object ThinkingTranslationStore {
    private const val MAX_INPUT_CHARS = 24_000
    private const val CHUNK_CHARS = 4_000
    private const val BING_ENDPOINT = "https://edge.microsoft.com/translate/translatetext"
    private const val GOOGLE_ENDPOINT = "https://translate.googleapis.com/translate_a/single"

    val states = mutableStateMapOf<String, ThinkingTranslationState>()
    private val cache = ConcurrentHashMap<String, String>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val httpClient: OkHttpClient by lazy {
        AgentHttpClient.client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(18, TimeUnit.SECONDS)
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

    /** 根据文字的主要书写系统判断是否值得翻译，避免中英混排时无意义地重写全文。 */
    internal fun needsTranslation(text: String, language: ThinkingTranslationLanguage): Boolean {
        val sample = text.trim()
        if (sample.length < 24) return false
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
        if (letters < 16) return false
        return when {
            language.tag.startsWith("zh") -> cjk.toDouble() / letters < 0.18 && latin >= 16
            language.tag.startsWith("ja") -> kana == 0 && cjk.toDouble() / letters > 0.5
            language.tag.startsWith("ko") -> hangul.toDouble() / letters < 0.35 && (cjk + latin) >= 16
            language.tag.startsWith("en") -> latin.toDouble() / letters < 0.55 && cjk >= 16
            else -> cjk.toDouble() / letters > 0.55 || latin.toDouble() / letters > 0.55
        }
    }

    private suspend fun translate(
        content: String,
        language: ThinkingTranslationLanguage,
        provider: String,
    ): String {
        val text = content.trim().take(MAX_INPUT_CHARS)
        val chunks = chunkText(text, CHUNK_CHARS)
        val translated = buildString {
            chunks.forEachIndexed { index, chunk ->
                if (index > 0) append("\n\n")
                append(translateChunk(chunk, language, provider))
            }
        }.trim()
        require(translated.isNotBlank()) { "翻译服务没有返回译文" }
        return translated
    }

    private suspend fun translateChunk(
        chunk: String,
        language: ThinkingTranslationLanguage,
        provider: String,
    ): String = withContext(Dispatchers.IO) {
        when (provider) {
            "google" -> translateWithGoogle(chunk, language)
            else -> translateWithBing(chunk, language)
        }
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
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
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
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
            .header("Accept", "application/json,text/plain,*/*")
            .post(form)
            .build()
        return httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("Google 翻译请求失败（HTTP ${response.code}）")
            val payload = runCatching { JSONArray(response.body?.string().orEmpty()) }.getOrElse {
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

    private fun String.encodeQuery(): String = java.net.URLEncoder.encode(this, "UTF-8")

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

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
}
