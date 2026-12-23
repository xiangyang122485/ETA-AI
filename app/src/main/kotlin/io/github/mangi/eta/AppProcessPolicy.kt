package io.github.mangi.eta

internal object AppProcessPolicy {
    fun shouldInitializeApplicationServices(isolated: Boolean): Boolean = !isolated

    fun shouldInitializeFullRuntime(processName: String, packageName: String): Boolean =
        processName == packageName
}
