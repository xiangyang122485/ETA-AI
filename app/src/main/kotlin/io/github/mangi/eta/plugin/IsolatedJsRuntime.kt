package io.github.mangi.eta.plugin

import java.util.UUID

/** 隔离 JS 运行时共享的代际登记与取消句柄；V8 与宿主之间只通过该表撤销执行权。 */
internal object IsolatedJsCalls {
    private data class Call(val generation: Long, val cancel: () -> Unit)

    private val activeGenerations = mutableMapOf<String, Long>()
    private val calls = mutableMapOf<String, MutableMap<String, Call>>()

    fun activate(pluginId: String, generation: Long) = synchronized(calls) {
        activeGenerations[pluginId] = generation
    }

    fun register(pluginId: String, generation: Long, callId: String, cancel: () -> Unit): Boolean = synchronized(calls) {
        if (activeGenerations[pluginId] != generation) return@synchronized false
        calls.getOrPut(pluginId, ::mutableMapOf)[callId] = Call(generation, cancel)
        true
    }

    fun remove(pluginId: String, callId: String) = synchronized(calls) {
        calls[pluginId]?.let { owned ->
            owned.remove(callId)
            if (owned.isEmpty()) calls.remove(pluginId)
        }
    }

    fun cancelPlugin(pluginId: String, generation: Long) {
        val owned = synchronized(calls) {
            if (activeGenerations[pluginId] != generation) return@synchronized emptyList()
            activeGenerations.remove(pluginId)
            val current = calls[pluginId] ?: return@synchronized emptyList()
            val matching = current.values.filter { it.generation == generation }.map(Call::cancel)
            current.keys.filter { current.getValue(it).generation == generation }.forEach { current.remove(it) }
            if (current.isEmpty()) calls.remove(pluginId)
            matching
        }
        owned.forEach { runCatching(it) }
    }
}

internal fun isolatedInstanceName(): String = UUID.randomUUID().toString().replace("-", "")
