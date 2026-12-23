package io.github.mangi.eta.agent.notes

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Environment
import java.io.File
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * 便签本地 HTTP 服务的 Android 侧：令牌存放、唤醒 Provider、在线探测与请求。
 *
 * 服务不常驻：60 秒没请求就自己关掉（文档 §5.1），所以每次业务调用前都要先确保它在线；
 * 唤醒只能由同设备上的 App 通过 `contentResolver.query` 触发，笔记 App 收到后在自己进程里起前台服务。
 *
 * 令牌是用户在便签里亲手生成的凭据：只存在应用私有 SharedPreferences，只进请求头，不进结果也不进日志。
 * 下面所有 HTTP/IO 异常都被 `runCatching` 吞成 null、换成 [NotesCliProtocol] 里那句人话再回给用户，
 * 所以异常原文（可能整条抄出请求地址）根本没有外流；哪天要开始记异常文本，先过 [NotesCliProtocol.redact]。
 */
internal object VivoNotesCli {
    class Reply(val status: Int, val body: String)

    private const val PREFS = "eta_notes_cli"
    private const val KEY_TOKEN = "token"
    private const val KEY_PORT = "port"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    /** 服务起来要时间：每 0.5 秒探一次，最多 8 秒，与官方示例一致。 */
    private const val HEALTH_POLL_INTERVAL_MS = 500L
    private const val HEALTH_POLL_ATTEMPTS = 16

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun token(context: Context): String = prefs(context).getString(KEY_TOKEN, null)?.trim().orEmpty()

    /** 空串等于收回授权：能力表随即把三条便签工具从模型面前撤掉。 */
    fun saveToken(context: Context, value: String) {
        val trimmed = value.trim()
        val editor = prefs(context).edit()
        if (trimmed.isEmpty()) editor.remove(KEY_TOKEN) else editor.putString(KEY_TOKEN, trimmed)
        editor.apply()
    }

    fun notesPackage(context: Context): String? =
        NotesCliProtocol.packages.firstOrNull { installed(context, it) }

    private fun installed(context: Context, packageName: String): Boolean =
        runCatching { context.packageManager.getPackageInfo(packageName, 0) }.isSuccess

    /** 有没有这条通路：装了便签、且用户填过令牌。两项缺一就当我们没有便签数据源，不去撞墙。 */
    fun configured(context: Context): Boolean = token(context).isNotBlank() && notesPackage(context) != null

    private fun port(context: Context): Int {
        prefs(context).getInt(KEY_PORT, 0).takeIf { it in 1..65535 }?.let { return it }
        val fromFile = NotesCliProtocol.portFromText(readPortFile())
        if (fromFile != null) return fromFile
        return NotesCliProtocol.DEFAULT_PORT
    }

    /** 便签把实际端口写在共享存储里；Android 13+ 常常读不到，读不到就用默认端口，不算失败。 */
    private fun readPortFile(): String? = runCatching {
        File(Environment.getExternalStorageDirectory(), NotesCliProtocol.PORT_FILE)
            .takeIf { it.isFile && it.canRead() }
            ?.readText()
    }.getOrNull()

    private fun execute(context: Context, builder: Request.Builder): Reply? = runCatching {
        client.newCall(builder.build()).execute().use { response ->
            Reply(response.code, response.body.string())
        }
    }.getOrNull()

    private fun health(context: Context, base: String): Boolean {
        val reply = execute(context, Request.Builder().url("$base/health").get()) ?: return false
        return reply.status == 200 && NotesCliProtocol.isHealthy(reply.body)
    }

    /** 官方 §5.3 的顺序：先探健康，不在线就唤醒，再轮询到在线为止。 */
    fun ensureOnline(context: Context): Boolean {
        var base = NotesCliProtocol.baseUrl(port(context))
        if (health(context, base)) return true
        val woke = wake(context) ?: return false
        if (woke != NotesCliProtocol.DEFAULT_PORT) {
            prefs(context).edit().putInt(KEY_PORT, woke).apply()
            base = NotesCliProtocol.baseUrl(woke)
        }
        repeat(HEALTH_POLL_ATTEMPTS) {
            Thread.sleep(HEALTH_POLL_INTERVAL_MS)
            if (health(context, base)) return true
        }
        return false
    }

    /** 唤醒回执里 `disabled` 表示 CLI 总开关没开，`denied` 表示口令不对；两种都不该继续轮询。 */
    private fun wake(context: Context): Int? {
        val packageName = notesPackage(context) ?: return null
        val uri = Uri.parse(NotesCliProtocol.wakeUri(packageName))
        return runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val status = cursor.stringColumn("status")
                if (status != "ok") return@use null
                cursor.intColumn("port")?.takeIf { it in 1..65535 } ?: NotesCliProtocol.DEFAULT_PORT
            }
        }.getOrNull()
    }

    private fun Cursor.stringColumn(name: String): String? =
        getColumnIndex(name).takeIf { it >= 0 }?.let { getString(it) }

    private fun Cursor.intColumn(name: String): Int? =
        getColumnIndex(name).takeIf { it >= 0 && !isNull(it) }?.let { getInt(it) }

    fun get(context: Context, path: String): Reply? {
        val base = NotesCliProtocol.baseUrl(port(context))
        return execute(context, authorized(context, base + path).get())
    }

    fun post(context: Context, path: String, body: String): Reply? {
        val base = NotesCliProtocol.baseUrl(port(context))
        return execute(context, authorized(context, base + path).post(body.toRequestBody(JSON_MEDIA)))
    }

    /** 401 说明令牌废了：把记住的端口清掉，下次重新走唤醒，避免一直对着旧端口空转。 */
    fun dropRememberedPort(context: Context) {
        prefs(context).edit().remove(KEY_PORT).apply()
    }

    private fun authorized(context: Context, url: String): Request.Builder =
        Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer ${token(context)}")
}
