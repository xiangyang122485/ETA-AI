package io.github.mangi.eta.ui.screens.audiogen

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.AudioGenBackend
import io.github.mangi.eta.data.model.AudioGenCredentials
import io.github.mangi.eta.data.model.AudioGenSettings
import io.github.mangi.eta.data.repository.AudioGenCredentialsUnavailable
import io.github.mangi.eta.data.repository.AudioGenSettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class AudioGenSettingsStore(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    var settings by mutableStateOf(AudioGenSettings())
        private set
    var credentials by mutableStateOf(AudioGenCredentials())
        private set
    var loading by mutableStateOf(true)
        private set
    var saving by mutableStateOf(false)
        private set
    var statusMessage by mutableStateOf<String?>(null)
        private set
    var errorMessage by mutableStateOf<String?>(null)
        private set

    init { reload() }

    fun reload() {
        scope.launch {
            loading = true
            errorMessage = null
            try {
                settings = AudioGenSettingsRepository.settings()
                credentials = try {
                    AudioGenSettingsRepository.credentials(context)
                } catch (_: AudioGenCredentialsUnavailable) {
                    errorMessage = context.getString(R.string.audiogen_error_decrypt_failed)
                    AudioGenCredentials()
                }
            } catch (_: Exception) {
                errorMessage = context.getString(R.string.audiogen_error_load_failed)
            } finally {
                loading = false
            }
        }
    }

    fun edit(next: AudioGenSettings) {
        settings = next
        statusMessage = null
        errorMessage = null
    }

    fun editApiKey(backend: AudioGenBackend, value: String) {
        credentials = credentials.withApiKey(backend, value)
        statusMessage = null
        errorMessage = null
    }

    fun apiKey(backend: AudioGenBackend): String = credentials.apiKey(backend)

    fun save() {
        if (saving) return
        scope.launch {
            saving = true
            statusMessage = null
            errorMessage = null
            try {
                withContext(Dispatchers.IO) {
                    AudioGenSettingsRepository.save(settings)
                    AudioGenSettingsRepository.saveCredentials(context, credentials)
                }
                statusMessage = context.getString(R.string.audiogen_status_saved)
            } catch (_: Exception) {
                errorMessage = context.getString(R.string.audiogen_error_save_failed)
            } finally {
                saving = false
            }
        }
    }
}
