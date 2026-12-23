package io.github.mangi.eta.data.repository

import android.content.Context
import io.github.mangi.eta.agent.home.HomeAssistantDiscovery
import io.github.mangi.eta.agent.home.HomeAssistantProvider
import io.github.mangi.eta.agent.home.HomeCredentialSink
import io.github.mangi.eta.agent.home.HomeCredentials
import io.github.mangi.eta.agent.home.HomePlatformException
import io.github.mangi.eta.agent.home.HomePlatformProvider
import io.github.mangi.eta.agent.home.TuyaHomeProvider
import io.github.mangi.eta.agent.home.normalizedBaseUrl
import io.github.mangi.eta.agent.mcp.BuiltinHomeMcp
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.model.HomeDevice
import io.github.mangi.eta.data.model.HomePlatform
import io.github.mangi.eta.data.model.HomePlatformAccount
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * 家居平台账号与设备缓存。
 *
 * 账号清单、设备快照进 DataStore；Access Secret / HA 令牌 / 涂鸦 access token 只进 Keystore。
 * 所有写操作串行化，避免同步与控制同时改同一份快照时互相覆盖。
 */
internal object HomeDeviceRepository {
    @Volatile
    private lateinit var applicationContext: Context
    private lateinit var secretStore: DeviceSecretStore
    private val mutex = Mutex()

    fun init(context: Context) {
        applicationContext = context.applicationContext
        secretStore = DeviceSecretStore(applicationContext)
    }

    fun accountsFlow(): Flow<List<HomePlatformAccount>> =
        SettingsDataStore.deviceSpaceSettingsFlow().map { it.homeAccounts }

    fun devicesFlow(): Flow<List<HomeDevice>> =
        SettingsDataStore.deviceSpaceSettingsFlow().map { it.homeDevices }

    suspend fun accounts(): List<HomePlatformAccount> =
        SettingsDataStore.deviceSpaceSettings().homeAccounts

    suspend fun devices(): List<HomeDevice> =
        SettingsDataStore.deviceSpaceSettings().homeDevices

    suspend fun devicesForAccount(accountId: String): List<HomeDevice> =
        devices().filter { it.accountId == accountId }

    suspend fun device(id: String): HomeDevice? = devices().firstOrNull { it.id == id }

    suspend fun account(id: String): HomePlatformAccount? =
        accounts().firstOrNull { it.id == id }

    fun credentials(accountId: String): HomeCredentials {
        val secret = secretStore.homeSecret(accountId).orEmpty()
        val raw = secretStore.homeToken(accountId)
        if (raw.isNullOrBlank()) return HomeCredentials(secret = secret)
        val json = runCatching { JSONObject(raw) }.getOrNull()
            ?: return HomeCredentials(secret = secret)
        return HomeCredentials(
            secret = secret,
            accessToken = json.optString("access_token"),
            refreshToken = json.optString("refresh_token"),
            expiresAt = json.optLong("expires_at"),
            uid = json.optString("uid"),
        )
    }

    /**
     * 先验证再落盘：令牌/地址不对时，清单里不会出现一个永远同步失败的账号。
     * 涂鸦的首次 Token 与设备列表都在 [provider.discover] 里完成。
     */
    suspend fun addAccount(account: HomePlatformAccount, secret: String): HomePlatformAccount =
        mutex.withLock {
            val endpoint = when (account.platform) {
                HomePlatform.TUYA -> account.endpoint.trim().ifBlank {
                    TuyaHomeProvider.endpointFor(account.region)
                }
                HomePlatform.HOME_ASSISTANT -> account.endpoint.normalizedBaseUrl()
            }
            val stored = account.copy(
                id = account.id.ifBlank { UUID.randomUUID().toString() },
                name = account.name.trim().ifBlank {
                    if (account.platform == HomePlatform.TUYA) "Tuya" else "Home Assistant"
                },
                endpoint = endpoint,
                clientId = account.clientId.trim(),
                lastError = null,
            )
            secretStore.setHomeSecret(stored.id, secret.trim())
            try {
                val provider = providerFor(stored.platform)
                var active = stored
                val discovered = try {
                    provider.discover(active, credentials(active.id), sinkFor(active.id))
                } catch (failure: Throwable) {
                    val retried = resolveLocalHost(active, failure)
                    if (retried == null) throw failure
                    active = retried
                    provider.discover(active, credentials(active.id), sinkFor(active.id))
                }
                val now = System.currentTimeMillis()
                val synced = active.copy(
                    lastSyncAt = now,
                    deviceCount = discovered.size,
                    lastError = null,
                )
                val current = SettingsDataStore.deviceSpaceSettings()
                SettingsDataStore.setDeviceSpaceSettings(
                    current.copy(
                        homeAccounts = current.homeAccounts + synced,
                        homeDevices = current.homeDevices.filterNot { it.accountId == synced.id } + discovered,
                    ),
                )
                runCatching { BuiltinHomeMcp.seedIfNeeded(applicationContext) }
                synced
            } catch (failure: Throwable) {
                secretStore.clearHome(stored.id)
                throw failure
            }
        }

    suspend fun removeAccount(accountId: String) = mutex.withLock {
        val current = SettingsDataStore.deviceSpaceSettings()
        SettingsDataStore.setDeviceSpaceSettings(
            current.copy(
                homeAccounts = current.homeAccounts.filterNot { it.id == accountId },
                homeDevices = current.homeDevices.filterNot { it.accountId == accountId },
            ),
        )
        secretStore.clearHome(accountId)
    }

    suspend fun refreshAccount(accountId: String): List<HomeDevice> = mutex.withLock {
        val account = account(accountId)
            ?: throw HomePlatformException("ACCOUNT_NOT_FOUND", "这个家居平台账号已不存在")
        val provider = providerFor(account.platform)
        try {
            var active = account
            val discovered = try {
                provider.discover(active, credentials(accountId), sinkFor(accountId))
            } catch (failure: Throwable) {
                val retried = resolveLocalHost(active, failure)
                if (retried == null) throw failure
                active = retried
                provider.discover(active, credentials(accountId), sinkFor(accountId))
            }
            val now = System.currentTimeMillis()
            val current = SettingsDataStore.deviceSpaceSettings()
            SettingsDataStore.setDeviceSpaceSettings(
                current.copy(
                    homeAccounts = current.homeAccounts.map {
                        if (it.id == accountId) {
                            it.copy(
                                endpoint = active.endpoint,
                                lastSyncAt = now,
                                deviceCount = discovered.size,
                                lastError = null,
                            )
                        } else {
                            it
                        }
                    },
                    homeDevices = current.homeDevices.filterNot { it.accountId == accountId } + discovered,
                ),
            )
            discovered
        } catch (failure: Throwable) {
            recordAccountError(accountId, failure.message ?: "同步失败")
            throw failure
        }
    }

    suspend fun refreshDevice(id: String): HomeDevice = mutex.withLock {
        val device = device(id)
            ?: throw HomePlatformException("DEVICE_NOT_FOUND", "这个设备已不存在")
        val account = account(device.accountId)
            ?: throw HomePlatformException("ACCOUNT_NOT_FOUND", "设备所属账号已删除")
        val capabilities = providerFor(account.platform).read(
            account,
            credentials(account.id),
            device,
            sinkFor(account.id),
        )
        val updated = device.copy(capabilities = capabilities, updatedAt = System.currentTimeMillis())
        replaceDevice(updated)
        updated
    }

    suspend fun control(id: String, capabilityKey: String, value: String): HomeDevice =
        mutex.withLock {
            val device = device(id)
                ?: throw HomePlatformException("DEVICE_NOT_FOUND", "这个设备已不存在")
            val account = account(device.accountId)
                ?: throw HomePlatformException("ACCOUNT_NOT_FOUND", "设备所属账号已删除")
            val capability = device.capability(capabilityKey)
                ?: throw HomePlatformException("CAPABILITY_NOT_FOUND", "设备没有 $capabilityKey 这项能力")
            if (!capability.writable) {
                throw HomePlatformException("CAPABILITY_READ_ONLY", "${capability.label} 只能读取")
            }
            val capabilities = providerFor(account.platform).write(
                account,
                credentials(account.id),
                device,
                capability,
                value,
                sinkFor(account.id),
            )
            val updated = device.copy(capabilities = capabilities, updatedAt = System.currentTimeMillis())
            replaceDevice(updated)
            updated
        }

    private suspend fun replaceDevice(device: HomeDevice) {
        val current = SettingsDataStore.deviceSpaceSettings()
        SettingsDataStore.setDeviceSpaceSettings(
            current.copy(
                homeDevices = current.homeDevices.map { if (it.id == device.id) device else it },
            ),
        )
    }

    private suspend fun recordAccountError(accountId: String, message: String) {
        val current = SettingsDataStore.deviceSpaceSettings()
        SettingsDataStore.setDeviceSpaceSettings(
            current.copy(
                homeAccounts = current.homeAccounts.map {
                    if (it.id == accountId) it.copy(lastError = message.take(300)) else it
                },
            ),
        )
    }

    /**
     * Android 的系统 DNS 解析不了 `.local`。只有当地址是 `.local` 且确实报 DNS 错误时，
     * 才用 NsdManager 扫一次 Home Assistant 的真实 IP，避免每次同步都白等 6 秒。
     */
    private suspend fun resolveLocalHost(
        account: HomePlatformAccount,
        failure: Throwable,
    ): HomePlatformAccount? {
        if (account.platform != HomePlatform.HOME_ASSISTANT) return null
        if (failure !is HomePlatformException || failure.code != "HA_DNS") return null
        if (!account.endpoint.contains(".local", ignoreCase = true)) return null
        val instance = HomeAssistantDiscovery.discover(applicationContext, timeoutMs = 5000)
            .firstOrNull() ?: return null
        return account.copy(endpoint = instance.url)
    }

    private fun providerFor(platform: HomePlatform): HomePlatformProvider = when (platform) {
        HomePlatform.TUYA -> TuyaHomeProvider
        HomePlatform.HOME_ASSISTANT -> HomeAssistantProvider
    }

    private fun sinkFor(accountId: String): HomeCredentialSink = object : HomeCredentialSink {
        override fun save(credentials: HomeCredentials) {
            if (credentials.accessToken.isBlank()) return
            val json = JSONObject()
                .put("access_token", credentials.accessToken)
                .put("refresh_token", credentials.refreshToken)
                .put("expires_at", credentials.expiresAt)
                .put("uid", credentials.uid)
                .toString()
            secretStore.setHomeToken(accountId, json)
        }
    }
}
