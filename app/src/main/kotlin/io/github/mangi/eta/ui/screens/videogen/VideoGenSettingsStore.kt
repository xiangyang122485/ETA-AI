package io.github.mangi.eta.ui.screens.videogen

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.eta.agent.multimodal.MultimodalProviderEngine
import io.github.mangi.eta.agent.multimodal.MultimodalProviderOption
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.VideoGenBackend
import io.github.mangi.eta.data.model.VideoGenCredentials
import io.github.mangi.eta.data.model.VideoGenSettings
import io.github.mangi.eta.data.repository.VideoGenCredentialsUnavailable
import io.github.mangi.eta.data.repository.VideoGenSettingsRepository
import io.github.mangi.eta.plugin.MultimodalProviderKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class VideoGenSettingsStore(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    var settings by mutableStateOf(VideoGenSettings())
        private set
    var credentials by mutableStateOf(VideoGenCredentials())
        private set
    var providerOptions by mutableStateOf<List<MultimodalProviderOption>>(emptyList())
        private set
    var loading by mutableStateOf(true)
        private set
    var saving by mutableStateOf(false)
        private set
    var statusMessage by mutableStateOf<String?>(null)
        private set
    var errorMessage by mutableStateOf<String?>(null)
        private set

    init {
        reload()
    }

    fun reload() {
        scope.launch {
            loading = true
            errorMessage = null
            try {
                settings = VideoGenSettingsRepository.settings()
                credentials = try {
                    VideoGenSettingsRepository.credentials(context)
                } catch (_: VideoGenCredentialsUnavailable) {
                    errorMessage = context.getString(R.string.videogen_error_decrypt_failed)
                    VideoGenCredentials()
                }
                providerOptions = withContext(Dispatchers.IO) {
                    MultimodalProviderEngine.pluginOptions(MultimodalProviderKind.VIDEO)
                }
            } catch (_: Exception) {
                errorMessage = context.getString(R.string.videogen_error_load_failed)
            } finally {
                loading = false
            }
        }
    }

    fun edit(next: VideoGenSettings) {
        settings = next
        statusMessage = null
        errorMessage = null
    }

    fun editApiKey(backend: VideoGenBackend, value: String) {
        credentials = credentials.withApiKey(backend, value)
        statusMessage = null
        errorMessage = null
    }

    fun apiKey(backend: VideoGenBackend): String = credentials.apiKey(backend)

    fun save() {
        if (saving) return
        scope.launch {
            saving = true
            statusMessage = null
            errorMessage = null
            try {
                if (settings.providerId.isNotBlank() && settings.enabled && !MultimodalProviderEngine.isAvailable(
                        MultimodalProviderKind.VIDEO,
                        settings.providerId,
                    )
                ) {
                    errorMessage = context.getString(R.string.multimodal_provider_unavailable)
                    return@launch
                }
                withContext(Dispatchers.IO) {
                    VideoGenSettingsRepository.save(settings)
                    VideoGenSettingsRepository.saveCredentials(context, credentials)
                }
                statusMessage = context.getString(R.string.videogen_status_saved)
            } catch (_: Exception) {
                errorMessage = context.getString(R.string.videogen_error_save_failed)
            } finally {
                saving = false
            }
        }
    }
}