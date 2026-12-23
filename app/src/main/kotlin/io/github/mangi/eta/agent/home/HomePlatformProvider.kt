package io.github.mangi.eta.agent.home

import io.github.mangi.eta.data.model.HomeCapability
import io.github.mangi.eta.data.model.HomeDevice
import io.github.mangi.eta.data.model.HomePlatform
import io.github.mangi.eta.data.model.HomePlatformAccount
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/** 平台凭据；[secret] 是用户在设置页填写的那一段，其余是运行期可刷新的令牌。 */
internal data class HomeCredentials(
    val secret: String = "",
    val accessToken: String = "",
    val refreshToken: String = "",
    val expiresAt: Long = 0L,
    val uid: String = "",
)

internal interface HomeCredentialSink {
    fun save(credentials: HomeCredentials)
}

internal class HomePlatformException(
    val code: String,
    message: String,
) : IOException(message)

internal interface HomePlatformProvider {
    val platform: HomePlatform

    suspend fun discover(
        account: HomePlatformAccount,
        credentials: HomeCredentials,
        sink: HomeCredentialSink,
    ): List<HomeDevice>

    suspend fun read(
        account: HomePlatformAccount,
        credentials: HomeCredentials,
        device: HomeDevice,
        sink: HomeCredentialSink,
    ): List<HomeCapability>

    suspend fun write(
        account: HomePlatformAccount,
        credentials: HomeCredentials,
        device: HomeDevice,
        capability: HomeCapability,
        value: String,
        sink: HomeCredentialSink,
    ): List<HomeCapability>
}

/** 独立的短超时客户端：家居请求都是小 JSON，不能沿用模型侧的长读等待。 */
internal object HomeHttp {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    /**
     * 自签证书的 Home Assistant 很常见（局域网 IP + 自签 HTTPS）。
     * 用户显式打开「信任自签证书」时才使用这个客户端，默认仍走系统信任链。
     */
    private val insecureClient: OkHttpClient by lazy {
        val trustManager = object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
        }
        val sslContext = javax.net.ssl.SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustManager), java.security.SecureRandom())
        }
        OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    fun execute(request: Request, insecureTls: Boolean = false): String {
        val target = if (insecureTls) insecureClient else client
        target.newCall(request).execute().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) {
                throw HomePlatformException(
                    code = "HTTP_${response.code}",
                    message = text.take(400).ifBlank { "HTTP ${response.code}" },
                )
            }
            return text
        }
    }
}

internal fun String.normalizedBaseUrl(): String {
    val trimmed = trim().trimEnd('/')
    if (trimmed.isBlank()) return trimmed
    return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
        trimmed
    } else {
        "http://$trimmed"
    }
}

internal fun HomeCapability.withValue(newValue: String): HomeCapability =
    copy(value = newValue, label = label.ifBlank { key })
