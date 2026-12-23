package io.github.mangi.eta.plugin

import org.json.JSONObject

internal class EtapBackgroundEventConsumer(
    private val script: String,
    private val executor: EtapScriptExecutionContext,
    private val onDelivered: (PluginBackgroundEvent) -> Unit,
) : PluginBackgroundEventListener {
    override fun onBackgroundEvent(event: PluginBackgroundEvent) {
        executor.executeBackgroundEventScript(
            script,
            JSONObject()
                .put("eventKey", event.eventKey)
                .put("sourcePackageName", event.sourcePackageName ?: JSONObject.NULL)
                .put("timestamp", event.occurredAtEpochMs)
                .toString(),
        )
        onDelivered(event)
    }
}
