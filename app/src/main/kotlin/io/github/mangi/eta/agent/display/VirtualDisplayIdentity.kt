package io.github.mangi.eta.agent.display

internal data class VirtualDisplayIdentity(
    val ownerPid: Int,
    val displayId: Int,
    val generation: Long,
) {
    fun matches(ownerPid: Int, displayId: Int, generation: Long): Boolean =
        this.ownerPid == ownerPid && this.displayId == displayId && this.generation == generation
}
