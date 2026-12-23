package io.github.mangi.eta.agent.device

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.mangi.eta.agent.tool.device.DeviceMutationResult
import org.json.JSONObject

/**
 * 走到这一支时系统已经认定本机有闪光灯（`AgentToolCapabilities` 按 `FEATURE_CAMERA_FLASH` 放行，
 * 没有闪光灯的设备根本执行不到这里），所以回执只能写"这一问没问到"，不能写"设备没有闪光灯"。
 */
private const val CAMERA_QUERY_FAILED = "系统相机接口未返回带闪光灯的相机，可稍后重试"

/** 应用进程拥有灯光连接，不能随一次工具调用销毁，否则系统会立即熄灯。 */
internal class FlashlightController private constructor(context: Context) {
    private val manager = context.applicationContext.getSystemService(CameraManager::class.java)
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val monitor = Object()
    private val states = mutableMapOf<String, Boolean?>()
    private val resolveLock = Any()

    /**
     * 只缓存解析成功的相机编号。
     *
     * 枚举是瞬时可失败的：相机服务不可用与相机临时离线都会让这一问拿不到结果，
     * 记成结论就再也问不出第二遍，工具到进程结束都返回同一个失败。
     */
    @Volatile private var cameraId: String? = null
    @Volatile private var torchListening = false

    private fun ensureCameraId(): String? =
        cameraId
            ?: synchronized(resolveLock) {
                cameraId
                    ?: flashCameraId()?.also {
                        cameraId = it
                        listenToTorch()
                    }
            }

    private fun flashCameraId(): String? =
        try {
            val cameras =
                manager?.cameraIdList.orEmpty().filter {
                    manager
                        ?.getCameraCharacteristics(it)
                        ?.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                }
            cameras.firstOrNull {
                manager?.getCameraCharacteristics(it)?.get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: cameras.firstOrNull()
        } catch (_: CameraAccessException) {
            null
        } catch (_: SecurityException) {
            null
        }

    /** 回调按系统上报的相机编号记账，与本次选中哪一支无关，所以整个进程只登记一次。 */
    private fun listenToTorch() {
        if (torchListening) return
        manager?.registerTorchCallback(
            object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(id: String, enabled: Boolean) = publish(id, enabled)

                override fun onTorchModeUnavailable(id: String) = publish(id, null)
            },
            Handler(Looper.getMainLooper()),
        )
        torchListening = true
    }

    private fun publish(id: String, value: Boolean?) =
        synchronized(monitor) {
            states[id] = value
            monitor.notifyAll()
        }

    private fun awaitState(expected: Boolean? = null): Boolean? =
        synchronized(monitor) {
            val end = SystemClock.elapsedRealtime() + 1_500
            while (cameraId !in states || expected != null && states[cameraId] != expected) {
                val remaining = end - SystemClock.elapsedRealtime()
                if (remaining <= 0 || Looper.myLooper() == Looper.getMainLooper()) break
                try {
                    monitor.wait(remaining)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            states[cameraId]
        }

    fun state(): JSONObject {
        if (ensureCameraId() == null) return DeviceToolContract.failure("FLASHLIGHT_UNAVAILABLE", CAMERA_QUERY_FAILED)
        val enabled = awaitState()
        return JSONObject()
            .put("ok", enabled != null)
            .put("tool", "get_flashlight")
            .put("enabled", enabled ?: JSONObject.NULL)
            .put("available", enabled != null)
            .also {
                if (enabled == null)
                    it.put("code", "FLASHLIGHT_BUSY").put("message", "闪光灯暂不可用，可能正被相机占用")
            }
    }

    fun set(enabled: Boolean, userId: Int): JSONObject {
        val id = ensureCameraId() ?: return DeviceToolContract.failure("FLASHLIGHT_UNAVAILABLE", CAMERA_QUERY_FAILED)
        val before = awaitState()
        if (before == enabled)
            return DeviceMutationResult.observed(
                "set_flashlight",
                userId,
                "device",
                before,
                before,
                enabled,
                true,
            )
        return try {
            manager!!.setTorchMode(id, enabled)
            DeviceMutationResult.observed(
                "set_flashlight",
                userId,
                "device",
                before,
                awaitState(enabled),
                enabled,
                true,
            )
        } catch (_: CameraAccessException) {
            DeviceToolContract.failure("FLASHLIGHT_BUSY", "系统无法操作闪光灯，请检查相机占用和设备状态")
        } catch (_: SecurityException) {
            DeviceToolContract.failure("FLASHLIGHT_ACCESS_DENIED", "系统拒绝手电筒控制")
        } catch (_: IllegalArgumentException) {
            cameraId = null
            DeviceToolContract.failure("FLASHLIGHT_UNAVAILABLE", "闪光灯设备已不可用")
        }
    }

    companion object {
        @Volatile private var instance: FlashlightController? = null

        fun get(context: Context): FlashlightController =
            instance
                ?: synchronized(this) {
                    instance ?: FlashlightController(context).also { instance = it }
                }
    }
}
