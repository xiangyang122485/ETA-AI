package io.github.mangi.eta.agent.display

import java.io.File
import java.io.IOException

/**
 * 静音恢复的进程外看门狗：宿主被信号杀掉时，由它把音量推回去。
 *
 * 宿主进程里没有任何可用的死亡通知：`kill -TERM` 下 JVM shutdown hook 不执行（2026-11-16 实测），
 * Android 也没有 `sun.misc.Signal`（同日探针实测 ClassNotFoundException）。而这份静音只活在音频服务的
 * 内存里，宿主一死就再没人会推第二次——他主屏上那个 App 会一直哑着。所以恢复必须活在宿主之外：
 *
 * fork 一个独立 app_process，它的 stdin 是宿主手里的那根管道；宿主一死（含 SIGKILL）内核关管道，
 * worker 读到 EOF 才动手。静音集合每次变化后由宿主原子落盘，worker 读到的就是宿主死前的最后一份。
 */
internal class VdAudioWatchdog private constructor(
    private val stateFile: File,
    private val worker: Process,
) {

    /** 静音集合变了就调一次：看门狗只在宿主死后读，所以写到哪一版都行，最后一版算数。 */
    fun sync(entries: Map<String, String>) {
        writeState(stateFile, entries)
    }

    /** 正常退出路径：宿主自己已经撤完，删掉状态文件、送走 worker。 */
    fun close() {
        stateFile.delete()
        runCatching { worker.destroy() }
    }

    companion object {
        private const val WORKER_CLASS = "io.github.mangi.eta.agent.display.VdAudioWatchdogWorker"
        private const val STATE_FILE = "audio-state.txt"
        private const val WATCHDOG_LOG = "audio-watchdog.log"

        /** 搭不起来返回 null：少一层保险，宿主自己的 stop 还原路还在。 */
        fun start(directory: File, initial: Map<String, String>): VdAudioWatchdog? =
            runCatching {
                val stateFile = File(directory, STATE_FILE)
                // 文件还在＝上一轮死在信号上、而那次连 worker 也没跑成（例如整组被杀）。先补一次再删。
                if (stateFile.isFile) {
                    val leftovers = decode(stateFile.readText())
                    val failed = restore(leftovers)
                    println("[audio] watchdog leftovers=" + leftovers.keys.joinToString("+").ifEmpty { "none" } +
                        " failed=" + failed.joinToString("+").ifEmpty { "none" })
                    stateFile.delete()
                }
                writeState(stateFile, initial)
                val classpath = System.getenv("CLASSPATH")
                    ?: System.getProperty("java.class.path").orEmpty()
                val log = File(directory, WATCHDOG_LOG)
                val process = ProcessBuilder(
                    "/system/bin/app_process",
                    "/system/bin",
                    WORKER_CLASS,
                    stateFile.absolutePath,
                ).apply {
                    environment()["CLASSPATH"] = classpath
                    redirectErrorStream(true)
                    redirectOutput(ProcessBuilder.Redirect.appendTo(log))
                }.start()
                println("[audio] watchdog started")
                VdAudioWatchdog(stateFile, process)
            }.getOrElse {
                println("[audio] watchdog unavailable ${it.javaClass.simpleName} ${it.message}")
                null
            }

        internal fun encode(entries: Map<String, String>): String =
            entries.entries.sortedBy { it.key }
                .joinToString("") { (pkg, value) -> "$pkg=$value\n" }

        internal fun decode(text: String): Map<String, String> {
            val result = LinkedHashMap<String, String>()
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                val at = line.indexOf('=')
                if (at <= 0) continue
                val pkg = line.substring(0, at)
                val value = line.substring(at + 1)
                if (pkg.any { it.isWhitespace() } || value.toIntOrNull() == null) continue
                result[pkg] = value
            }
            return result
        }

        /** 先写 tmp 再 rename：worker 可能正好在宿主死亡那一刻读，不许让它看到半张表。 */
        internal fun writeState(file: File, entries: Map<String, String>) {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(encode(entries))
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        }

        /** 逐条推回；返回没推成的包名（入口拿不到也算整批没推成）。 */
        internal fun restore(entries: Map<String, String>): List<String> {
            if (entries.isEmpty()) return emptyList()
            val method =
                runCatching {
                    Class.forName("android.media.AudioSystem")
                        .getMethod("setParameters", String::class.java)
                }.getOrNull() ?: return entries.keys.toList()
            return entries.filterNot { (pkg, value) ->
                runCatching {
                    ((method.invoke(null, "appMediaVol_$pkg=$value") as? Int) ?: -1) == 0
                }.getOrDefault(false)
            }.keys.toList()
        }
    }
}

/**
 * 恢复端：stdin 只用来等宿主咽气，读到 EOF 即宿主已死。
 *
 * 必须是顶层 object：app_process 按二进制名找类，嵌在 companion 里就成了 `$Companion$Worker`
 * （2026-11-16 实测 ClassNotFoundException → 进程 abort）。
 */
internal object VdAudioWatchdogWorker {
    @JvmStatic
    fun main(args: Array<String>) {
        exemptHiddenApis()
        waitForHolderExit()
        val stateFile = File(args.firstOrNull().orEmpty())
        val pending = if (stateFile.isFile) VdAudioWatchdog.decode(stateFile.readText()) else emptyMap()
        val failed = VdAudioWatchdog.restore(pending)
        println(
            "[audio] watchdog restored=" + pending.keys.joinToString("+").ifEmpty { "none" } +
                " failed=" + failed.joinToString("+").ifEmpty { "none" },
        )
        System.out.flush()
        stateFile.delete()
    }

    private fun waitForHolderExit() {
        try {
            val stdin = System.`in`
            while (stdin.read() >= 0) Unit
        } catch (_: IOException) {
        }
    }
}
