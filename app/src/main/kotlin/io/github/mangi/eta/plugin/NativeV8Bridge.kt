package io.github.mangi.eta.plugin

/**
 * Rust/V8 JNI 桥接层：隔离进程内共享一个热 Isolate，插件按 contextKey 拥有独立 V8 Context。
 * 脚本编译、Context 创建、全局隔离、hostCall 与 TTS emitPcm 回调都在原生层完成。
 */
internal interface NativeV8Host {
    fun hostCall(method: String, payload: String): String
    fun emitPcm(pcm: ByteArray)
}

internal object NativeV8Bridge {
    private val loadError: String? = runCatching { System.loadLibrary("eta_v8") }.exceptionOrNull()?.let { error ->
        val firstLine = error.message.orEmpty().lineSequence().firstOrNull().orEmpty().trim()
        if (firstLine.isEmpty()) error.javaClass.simpleName else "${error.javaClass.simpleName}: $firstLine"
    }
    private val loaded: Boolean = loadError == null
    val isAvailable: Boolean get() = loaded

    private external fun nativeExecute(
        contextKey: String,
        bootstrap: String,
        scriptName: String,
        source: String,
        host: NativeV8Host,
    ): String

    private external fun nativeDispose()
    private external fun nativeTerminate()

    fun execute(
        contextKey: String,
        bootstrap: String,
        scriptName: String,
        source: String,
        host: NativeV8Host,
    ): String {
        if (!loaded) {
            val detail = loadError?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            throw PluginException("V8_NATIVE_UNAVAILABLE", "native V8 library is unavailable$detail")
        }
        return nativeExecute(contextKey, bootstrap, scriptName, source, host)
    }

    fun dispose() {
        if (loaded) runCatching { nativeDispose() }
    }

    /** 从 watchdog/取消线程中断当前 V8 脚本执行，由 native 层调用 terminate_execution。 */
    fun terminate() {
        if (loaded) runCatching { nativeTerminate() }
    }
}
