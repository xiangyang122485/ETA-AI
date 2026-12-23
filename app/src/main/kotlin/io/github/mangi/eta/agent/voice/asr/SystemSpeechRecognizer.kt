package io.github.mangi.eta.agent.voice.asr

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import io.github.mangi.eta.core.AndroidAgentLogger
import java.util.concurrent.atomic.AtomicBoolean

internal class RecognitionDelegationGuard {
    private val active = AtomicBoolean(false)

    fun tryBegin(): Boolean = active.compareAndSet(false, true)

    fun end() {
        active.set(false)
    }
}

internal object SystemSpeechRecognizer {
    fun create(context: Context): SpeechRecognizer? {
        val appContext = context.applicationContext
        if (SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)) {
            return SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
        }
        val component = systemRecognitionComponent(appContext) ?: return null
        if (isVivoRecognitionStub(component)) {
            AndroidAgentLogger.warn("Eta system recognizer unavailable reason=vivo_stub component=${component.flattenToShortString()}")
            return null
        }
        AndroidAgentLogger.info("Eta system recognizer selected=${component.flattenToShortString()}")
        return runCatching { SpeechRecognizer.createSpeechRecognizer(appContext, component) }.getOrNull()
    }
}

internal fun isVivoRecognitionStub(component: ComponentName): Boolean =
    component.packageName == "com.vivo.ai.copilot" &&
        component.className == "com.vivo.ai.copilot.framework.wakeup.CopilotRecognitionService"

internal fun systemRecognitionComponent(context: Context): ComponentName? {
    val intent = Intent(RecognitionService.SERVICE_INTERFACE)
    val defaultComponent = context.packageManager.resolveService(intent, 0)?.serviceInfo?.let {
        ComponentName(it.packageName, it.name)
    }
    val services = context.packageManager.queryIntentServices(intent, 0)
    val candidates = services.mapNotNull { ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) }
    val systemPackages = services.mapNotNull { it.serviceInfo.applicationInfo }
        .filter {
            it.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        }
        .map { it.packageName }
        .toSet()
    return selectRecognitionService(context.packageName, defaultComponent, candidates, systemPackages)
}

internal fun selectRecognitionService(
    ownPackage: String,
    defaultComponent: ComponentName?,
    candidates: List<ComponentName>,
    systemPackages: Set<String>,
): ComponentName? {
    val external = (listOfNotNull(defaultComponent) + candidates)
        .filter { it.packageName != ownPackage }
        .filter { !it.className.endsWith(".agent.voice.EtaRecognitionService") }
        .distinctBy { it.flattenToShortString() }
    return external.firstOrNull { it.packageName in systemPackages } ?: external.firstOrNull()
}
