package io.github.mangi.eta.agent.display

import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.system.Os
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Method
import kotlin.concurrent.thread

/**
 * Root 息屏执行的设备侧助手（由 app_process 在 su 下启动，随后切到 system uid）。
 *
 * 做法与 scrcpy 的「仅关闭屏幕」一致：通过 SurfaceControl / DisplayControl 直接把物理显示
 * 切到 POWER_MODE_OFF，同时调用 PowerManager.userActivity 让逻辑显示保持 interactive。
 * 这样物理面板是黑的，但 WindowManager 仍认为屏幕亮着：虚拟屏不会被系统打灭，主屏 GUI、
 * 无障碍取树与输入注入也都能继续工作。收到 disable / 管道关闭时立刻恢复物理背光。
 */
internal object ScreenOffCommandMain {

    private const val READY_PREFIX = "ETA_SCREEN_OFF_READY"
    private const val OK_PREFIX = "ETA_SCREEN_OFF_OK"
    private const val ERROR_PREFIX = "ETA_SCREEN_OFF_ERR"

    private const val POWER_MODE_OFF = 0
    private const val POWER_MODE_NORMAL = 2
    private const val KEEP_ALIVE_INTERVAL_MS = 6_000L

    @Volatile
    private var keepingAwake = false
    @Volatile
    private var physicalDisplaysOff = false
    private var keepAliveThread: Thread? = null

    @JvmStatic
    fun main(arguments: Array<String>) {
        runCatching {
            if (Process.myUid() == Process.ROOT_UID) Os.setuid(Process.SYSTEM_UID)
        }
        runCatching {
            Class.forName("org.lsposed.hiddenapibypass.HiddenApiBypass")
                .getMethod("addHiddenApiExemptions", Array<String>::class.java)
                .invoke(null, arrayOf("Landroid/view/", "Landroid/os/", "Landroid/hardware/display/"))
        }
        val panel = PanelPower.create()
        val power = PowerControl.create()

        Runtime.getRuntime().addShutdownHook(Thread({ restore(panel) }, "eta-screen-off-restore"))

        println(READY_PREFIX)
        System.out.flush()

        try {
            BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    when (line.trim()) {
                        "enable" -> {
                            if (panel == null) {
                                println("$ERROR_PREFIX panel_unavailable")
                                System.out.flush()
                                continue
                            }
                            // 如果开始本轮时屏幕已经熄灭，先把逻辑显示唤醒（wakeUp 会顺带点亮面板），
                            // 随后在同一段代码里立刻把物理背光切回 OFF，避免黑屏后又闪亮数秒。
                            if (power?.isInteractive() == false) {
                                power.wakeUp()
                            }
                            power?.userActivity()
                            if (!panel.setPower(false)) {
                                println("$ERROR_PREFIX panel_off_failed")
                                System.out.flush()
                                continue
                            }
                            keepingAwake = true
                            startKeepAlive(power, panel)
                            println("$OK_PREFIX enable")
                            System.out.flush()
                        }
                        "disable" -> {
                            restore(panel)
                            println("$OK_PREFIX disable")
                            System.out.flush()
                        }
                        "quit" -> break
                    }
                }
            }
        } catch (_: Throwable) {
            // 管道断开同样要走恢复背光的路径。
        } finally {
            restore(panel)
            Process.killProcess(Process.myPid())
            Runtime.getRuntime().halt(0)
        }
    }

    private fun startKeepAlive(power: PowerControl?, panel: PanelPower) {
        keepAliveThread?.interrupt()
        keepAliveThread = thread(name = "eta-screen-off-keepalive", isDaemon = true) {
            while (keepingAwake) {
                runCatching { power?.userActivity() }
                if (keepingAwake && physicalDisplaysOff) {
                    runCatching { panel.setPower(false) }
                }
                try {
                    Thread.sleep(KEEP_ALIVE_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun restore(panel: PanelPower?) {
        keepingAwake = false
        keepAliveThread?.interrupt()
        keepAliveThread = null
        if (physicalDisplaysOff) {
            runCatching { panel?.setPower(true) }
            physicalDisplaysOff = false
        }
    }

    private class PanelPower(private val backend: Backend) {
        fun setPower(on: Boolean): Boolean {
            val ok = backend.setAllPower(if (on) POWER_MODE_NORMAL else POWER_MODE_OFF)
            if (ok) physicalDisplaysOff = !on
            return ok
        }

        interface Backend {
            fun isAvailable(): Boolean
            fun setAllPower(mode: Int): Boolean
        }

        companion object {
            fun create(): PanelPower? {
                if (runCatching { DisplayControlBackend.isAvailable() }.getOrDefault(false)) {
                    return PanelPower(DisplayControlBackend)
                }
                if (runCatching { SurfaceBackend.isAvailable() }.getOrDefault(false)) {
                    return PanelPower(SurfaceBackend)
                }
                return null
            }
        }
    }

    /** Android 10-13：SurfaceControl 仍直接提供物理屏 id / token 与 setDisplayPowerMode。 */
    private object SurfaceBackend : PanelPower.Backend {
        private val surfaceControl: Class<*>? = runCatching { Class.forName("android.view.SurfaceControl") }.getOrNull()
        private val getIds: Method? = surfaceControl?.methods?.firstOrNull {
            it.name == "getPhysicalDisplayIds" && it.parameterCount == 0
        }
        private val getToken: Method? = surfaceControl?.methods?.firstOrNull {
            it.name == "getPhysicalDisplayToken" && it.parameterCount == 1 &&
                it.parameterTypes[0] == Long::class.javaPrimitiveType
        }
        private val getBuiltIn: Method? = surfaceControl?.methods?.firstOrNull {
            it.name == "getBuiltInDisplay" && it.parameterCount <= 1
        }
        private val setMode: Method? = surfaceControl?.methods?.firstOrNull {
            it.name == "setDisplayPowerMode" && it.parameterCount == 2 &&
                it.parameterTypes[0] == IBinder::class.java
        }

        override fun isAvailable(): Boolean =
            setMode != null && (getIds != null && getToken != null || getBuiltIn != null)

        override fun setAllPower(mode: Int): Boolean {
            val modeMethod = setMode ?: return false
            val ids = runCatching { getIds?.invoke(null) as? LongArray }.getOrNull()
            if (ids != null && ids.isNotEmpty()) {
                var allOk = true
                for (id in ids) {
                    val token = runCatching { getToken?.invoke(null, id) as? IBinder }.getOrNull()
                    if (token == null) {
                        allOk = false
                        continue
                    }
                    allOk = allOk and runCatching { modeMethod.invoke(null, token, mode) }.isSuccess
                }
                return allOk
            }
            val builtIn = runCatching {
                getBuiltIn?.let { method ->
                    if (method.parameterCount == 0) method.invoke(null) else method.invoke(null, 0)
                } as? IBinder
            }.getOrNull() ?: return false
            return runCatching { modeMethod.invoke(null, builtIn, mode) }.isSuccess
        }
    }

    /** Android 14+：物理屏控制移到 system server 的 DisplayControl，需要借 system server classpath 加载。 */
    private object DisplayControlBackend : PanelPower.Backend {
        private val displayControl: Class<*>? = runCatching {
            val factory = Class.forName("com.android.internal.os.ClassLoaderFactory")
            val create = factory.getDeclaredMethod(
                "createClassLoader",
                String::class.java,
                String::class.java,
                String::class.java,
                ClassLoader::class.java,
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                String::class.java,
            )
            val classLoader = create.invoke(
                null,
                System.getenv("SYSTEMSERVERCLASSPATH"),
                null,
                null,
                ScreenOffCommandMain::class.java.classLoader,
                0,
                true,
                null,
            ) as ClassLoader
            val loaded = classLoader.loadClass("com.android.server.display.DisplayControl")
            runCatching {
                val loadLibrary = Runtime::class.java.getDeclaredMethod(
                    "loadLibrary0",
                    Class::class.java,
                    String::class.java,
                )
                loadLibrary.isAccessible = true
                loadLibrary.invoke(Runtime.getRuntime(), loaded, "android_servers")
            }
            loaded
        }.getOrNull()
        private val surfaceClass: Class<*>? = runCatching { Class.forName("android.view.SurfaceControl") }.getOrNull()
        private val setMode: Method? = surfaceClass?.methods?.firstOrNull {
            it.name == "setDisplayPowerMode" && it.parameterCount == 2 &&
                it.parameterTypes[0] == IBinder::class.java
        }

        override fun isAvailable(): Boolean {
            val cls = displayControl ?: return false
            if (setMode == null) return false
            return runCatching {
                val ids = cls.getMethod("getPhysicalDisplayIds").invoke(null) as? LongArray
                ids != null && ids.isNotEmpty()
            }.getOrDefault(false)
        }

        override fun setAllPower(mode: Int): Boolean {
            val cls = displayControl ?: return false
            val modeMethod = setMode ?: return false
            return runCatching {
                val ids = cls.getMethod("getPhysicalDisplayIds").invoke(null) as? LongArray
                    ?: return false
                if (ids.isEmpty()) return false
                val tokenMethod = cls.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
                var allOk = true
                for (id in ids) {
                    val token = tokenMethod.invoke(null, id) as? IBinder
                    if (token == null) {
                        allOk = false
                        continue
                    }
                    allOk = allOk and runCatching { modeMethod.invoke(null, token, mode) }.isSuccess
                }
                allOk
            }.getOrDefault(false)
        }
    }
}

/** IPowerManager 的反射封装：只用来保活逻辑显示，不涉及锁屏密码或用户数据。 */
private class PowerControl(private val manager: Any?, private val methods: PowerMethods) {
    fun isInteractive(): Boolean? = runCatching {
        if (methods.isDisplayInteractive != null) {
            methods.isDisplayInteractive.invoke(manager, 0) as? Boolean
        } else {
            methods.isInteractive?.invoke(manager) as? Boolean
        }
    }.getOrNull()

    fun userActivity() {
        runCatching {
            val now = SystemClock.uptimeMillis()
            if (methods.userActivityWithDisplay != null) {
                methods.userActivityWithDisplay.invoke(manager, 0, now, 0, 0)
            } else {
                methods.userActivityLegacy?.invoke(manager, now, 0, 0)
            }
        }
    }

    fun wakeUp() {
        runCatching {
            val now = SystemClock.uptimeMillis()
            methods.wakeUp?.invoke(manager, now, "eta-screen-off-execution", "io.github.mangi.eta")
        }
    }

    class PowerMethods(
        val isInteractive: Method?,
        val isDisplayInteractive: Method?,
        val userActivityLegacy: Method?,
        val userActivityWithDisplay: Method?,
        val wakeUp: Method?,
    )

    companion object {
        fun create(): PowerControl? = runCatching {
            val serviceManager = Class.forName("android.os.ServiceManager")
            val binder = serviceManager.getMethod("getService", String::class.java)
                .invoke(null, "power") as? IBinder ?: return null
            val stub = Class.forName("android.os.IPowerManager\$Stub")
            val manager = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                ?: return null
            val methods = manager.javaClass.methods
            val powerMethods = PowerMethods(
                isInteractive = methods.firstOrNull { it.name == "isInteractive" && it.parameterCount == 0 },
                isDisplayInteractive = methods.firstOrNull {
                    it.name == "isDisplayInteractive" && it.parameterCount == 1 &&
                        it.parameterTypes[0] == Int::class.javaPrimitiveType
                },
                userActivityLegacy = methods.firstOrNull {
                    it.name == "userActivity" && it.parameterCount == 3
                },
                userActivityWithDisplay = methods.firstOrNull {
                    it.name == "userActivity" && it.parameterCount == 4 &&
                        it.parameterTypes[0] == Int::class.javaPrimitiveType
                },
                wakeUp = methods.firstOrNull {
                    it.name == "wakeUp" && it.parameterCount == 3 &&
                        it.parameterTypes[0] == Long::class.javaPrimitiveType
                },
            )
            PowerControl(manager, powerMethods)
        }.getOrNull()
    }
}