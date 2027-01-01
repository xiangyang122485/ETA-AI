package io.github.mangi.eta.agent.pet

import io.github.mangi.eta.agent.overlay.AgentOverlayPhase
import io.github.mangi.eta.agent.overlay.AgentOverlayState
import io.github.mangi.eta.agent.overlay.AgentOverlayStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Semantic state of the desktop pet, fed by Eta's existing runtime overlay state. */
internal enum class PetMood {
    IDLE,
    THINKING,
    WORKING,
    WAITING,
    HAPPY,
    ERROR,
}

/**
 * Process-local bridge between AgentRuntimeService and PetOverlayService.
 *
 * The runtime already folds every AgentEvent into AgentOverlayState; hooking the single
 * overlay host setter avoids adding polling or a second event pipeline.
 */
internal object PetMoodBus {
    private val _mood = MutableStateFlow(PetMood.IDLE)
    val mood: StateFlow<PetMood> = _mood.asStateFlow()

    fun publish(state: AgentOverlayState) {
        val next = when (state.phase) {
            AgentOverlayPhase.PAUSED -> PetMood.WAITING
            AgentOverlayPhase.FINISHED -> PetMood.HAPPY
            AgentOverlayPhase.FAILED -> PetMood.ERROR
            AgentOverlayPhase.RUNNING -> when (state.status) {
                is AgentOverlayStatus.RunningTool,
                is AgentOverlayStatus.HostedToolRunning -> PetMood.WORKING
                AgentOverlayStatus.Paused,
                AgentOverlayStatus.Stopping,
                AgentOverlayStatus.Stopped,
                -> PetMood.WAITING
                AgentOverlayStatus.GeneratingAnswer -> PetMood.THINKING
                else -> PetMood.THINKING
            }
        }
        if (_mood.value != next) _mood.value = next
    }

    fun publishIdle() {
        if (_mood.value != PetMood.IDLE) _mood.value = PetMood.IDLE
    }
}
