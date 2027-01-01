package io.github.mangi.eta.agent.pet

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Collections
import java.util.concurrent.TimeUnit

/** Small, memory-bounded thumbnail loader for pet market cards. */
object PetPreviewLoader {
    private const val MAX_BYTES = 2 * 1024 * 1024
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()
    private const val MAX_DIMENSION_PX = 256
    private val cache = LruCache<String, Bitmap>(32)
    private val failed = Collections.synchronizedSet(HashSet<String>())

    suspend fun load(url: String): Bitmap? = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext null
        cache.get(url)?.let { return@withContext it }
        if (url in failed) return@withContext null
        val bitmap = runCatching {
            val host = runCatching { java.net.URI(url).host.orEmpty() }.getOrDefault("")
            val referer = when {
                host.endsWith("petdex.dev") -> "https://petdex.dev/"
                host.endsWith("codexpethub.com") -> "https://codexpethub.com/"
                host.endsWith("codexpet.top") -> "https://codexpet.top/"
                else -> null
            }
            val builder = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0")
            if (referer != null) builder.header("Referer", referer)
            client.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) return@use null
                if (response.body.contentLength() > MAX_BYTES) return@use null
                val bytes = response.peekBody((MAX_BYTES + 1).toLong()).bytes()
                if (bytes.size > MAX_BYTES) return@use null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@use null
                var sample = 1
                while (bounds.outWidth / sample > MAX_DIMENSION_PX || bounds.outHeight / sample > MAX_DIMENSION_PX) {
                    sample *= 2
                }
                val options = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            }
        }.getOrNull()
        if (bitmap != null) cache.put(url, bitmap) else if (failed.size < 256) failed.add(url)
        bitmap
    }
}
