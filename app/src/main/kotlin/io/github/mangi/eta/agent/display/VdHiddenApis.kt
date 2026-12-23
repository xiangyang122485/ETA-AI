package io.github.mangi.eta.agent.display

/**
 * 本进程豁免隐藏 API 名单。宿主和它的音量看门狗都要装：两边都会碰 `AudioSystem.setParameters`。
 *
 * 豁免只作用于本进程，装不上也不拦停——各自的功能会照实失败并留日志。
 */
internal fun exemptHiddenApis() {
    runCatching {
        val vm = Class.forName("dalvik.system.VMRuntime")
        val runtime = vm.getDeclaredMethod("getRuntime").invoke(null)
        vm.getDeclaredMethod("setHiddenApiExemptions", Array<String>::class.java)
            .apply { isAccessible = true }
            .invoke(runtime, arrayOf("L"))
        println("[hidden] exemptions installed")
    }.onFailure { println("[hidden] exemptions unavailable ${it.javaClass.simpleName}") }
    System.out.flush()
}
