package io.github.mangi.eta.ui.screens.device

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.BridgeAddress
import io.github.mangi.eta.agent.device.PairingClient
import io.github.mangi.eta.data.repository.DeviceSpaceRepository
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.EtaTextButton
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.ui.text.style.TextAlign

internal sealed interface PairPhase {
    data object Scanning : PairPhase
    data object Claiming : PairPhase
    data class Waiting(val pcName: String) : PairPhase
    data object Done : PairPhase
    data class Failed(val message: String) : PairPhase
}

internal const val APPROVAL_TIMEOUT_MS = 120_000L

@Composable
internal fun DevicePairScreen(onPaired: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var phase by remember { mutableStateOf<PairPhase>(PairPhase.Scanning) }
    var cameraGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        cameraGranted = it
    }
    LaunchedEffect(Unit) {
        if (!cameraGranted) permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    val claimStarted = remember { AtomicBoolean(false) }

    fun startClaim(payload: String) {
        if (!claimStarted.compareAndSet(false, true)) return
        val uri = runCatching { Uri.parse(payload) }.getOrNull()
        val host = uri?.takeIf { it.scheme == "eta" && it.host == "pair" }?.getQueryParameter("h")
        val port = uri?.getQueryParameter("p")?.toIntOrNull()
        val code = uri?.let { it.getQueryParameter("s") ?: it.getQueryParameter("c") }
        if (host.isNullOrBlank() || port == null || code.isNullOrBlank()) {
            claimStarted.set(false)
            return
        }
        val password = code
        phase = PairPhase.Claiming
        scope.launch {
            val address = BridgeAddress(host, port)
            try {
                val claim = PairingClient.claim(
                    address = address,
                    codeOrSecret = password,
                    phoneName = Build.MODEL ?: "Android",
                    model = Build.MODEL ?: "",
                )
                val pcName = claim.pcName ?: host
                val saved = DeviceSpaceRepository.addDevice(pcName, host, port, claim.token)
                phase = PairPhase.Waiting(pcName)
                val deadline = System.currentTimeMillis() + APPROVAL_TIMEOUT_MS
                while (System.currentTimeMillis() < deadline) {
                    delay(1500)
                    when (PairingClient.status(address, claim.token)) {
                        true -> {
                            phase = PairPhase.Done
                            return@launch
                        }
                        null -> {
                            DeviceSpaceRepository.removeDevice(saved.id)
                            phase = PairPhase.Failed(resources.getString(R.string.device_pair_denied))
                            return@launch
                        }
                        false -> Unit
                    }
                }
                phase = PairPhase.Failed(resources.getString(R.string.device_pair_timeout))
            } catch (failure: Exception) {
                phase = PairPhase.Failed(
                    resources.getString(R.string.device_pair_failed, failure.message ?: "error"),
                )
            }
        }
    }

    ScaffoldPage(title = stringResource(R.string.device_space_scan), onBack = onBack) {
        item(key = "camera") {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(400.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    !cameraGranted -> Text(
                        text = stringResource(R.string.device_pair_camera_required),
                        color = Color.White,
                        modifier = Modifier.padding(24.dp),
                    )
                    phase is PairPhase.Scanning -> QrCameraPreview(onCode = ::startClaim)
                    else -> Unit
                }
                if (phase !is PairPhase.Scanning) {
                    Text(
                        text = when (val current = phase) {
                            is PairPhase.Claiming -> stringResource(R.string.device_pair_claiming)
                            is PairPhase.Waiting -> stringResource(R.string.device_pair_waiting, current.pcName)
                            is PairPhase.Done -> stringResource(R.string.device_pair_done)
                            is PairPhase.Failed -> current.message
                            PairPhase.Scanning -> ""
                        },
                        color = Color.White,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(24.dp),
                    )
                }
            }
        }
        item(key = "hint") {
            Text(
                text = stringResource(R.string.device_space_scan_hint),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 12.dp),
            )
        }
        if (phase is PairPhase.Done) {
            item(key = "done") {
                EtaTextButton(
                    text = stringResource(R.string.device_pair_finish),
                    onClick = onPaired,
                )
            }
        } else if (phase is PairPhase.Failed) {
            item(key = "retry") {
                Column {
                    EtaTextButton(
                        text = stringResource(R.string.device_pair_retry),
                        onClick = {
                            claimStarted.set(false)
                            phase = PairPhase.Scanning
                        },
                    )
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }
}

@Composable
private fun QrCameraPreview(onCode: (String) -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember {
        PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
    }

    DisposableEffect(Unit) {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        val mainExecutor = ContextCompat.getMainExecutor(context)
        val analysisExecutor = Executors.newSingleThreadExecutor()
        var bound = false
        providerFuture.addListener({
            val provider = providerFuture.get()
            val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                android.util.Size(1280, 720),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                            ),
                        )
                        .build(),
                )
                .build()
            var lastAttemptAt = 0L
            analysis.setAnalyzer(analysisExecutor) { image ->
                try {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastAttemptAt >= 120) {
                        lastAttemptAt = now
                        decodePairPayload(image)?.let(onCode)
                    }
                } finally {
                    image.close()
                }
            }
            try {
                provider.unbindAll()
                provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                bound = true
            } catch (_: Exception) {
                // 相机被占用或没有后摄时保持黑屏，页面提示仍然有效。
            }
        }, mainExecutor)
        onDispose {
            analysisExecutor.shutdown()
            if (bound) {
                runCatching { providerFuture.get().unbindAll() }
            }
        }
    }

    AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
}

private class LuminanceFrame(val data: ByteArray, val width: Int, val height: Int)

private fun decodePairPayload(image: ImageProxy): String? {
    val plane = image.planes.firstOrNull() ?: return null
    val width = image.width
    val height = image.height
    val rowStride = plane.rowStride
    val pixelStride = plane.pixelStride
    val buffer = plane.buffer
    val luminance = ByteArray(width * height)
    val row = ByteArray(rowStride)
    var index = 0
    for (rowIndex in 0 until height) {
        buffer.position(rowIndex * rowStride)
        val count = minOf(rowStride, buffer.remaining())
        if (count <= 0) break
        buffer.get(row, 0, count)
        var offset = 0
        for (column in 0 until width) {
            luminance[index++] = if (offset < count) row[offset] else 0
            offset += pixelStride
        }
    }
    val rotated = rotateLuminance(luminance, width, height, image.imageInfo.rotationDegrees) ?: return null
    val source = PlanarYUVLuminanceSource(
        rotated.data, rotated.width, rotated.height, 0, 0, rotated.width, rotated.height, false,
    )
    val bitmap = BinaryBitmap(HybridBinarizer(source))
    val hints = mapOf(DecodeHintType.POSSIBLE_FORMATS to arrayListOf(BarcodeFormat.QR_CODE))
    val text = try {
        MultiFormatReader().decode(bitmap, hints).text
    } catch (_: NotFoundException) {
        null
    } catch (_: Exception) {
        null
    }
    return text?.takeIf { it.startsWith("eta://pair") }
}

private fun rotateLuminance(data: ByteArray, width: Int, height: Int, degrees: Int): LuminanceFrame? {
    return when (((degrees % 360) + 360) % 360) {
        0 -> LuminanceFrame(data, width, height)
        90 -> {
            val out = ByteArray(data.size)
            var index = 0
            for (x in 0 until width) {
                for (y in height - 1 downTo 0) {
                    out[index++] = data[y * width + x]
                }
            }
            LuminanceFrame(out, height, width)
        }
        180 -> {
            val out = ByteArray(data.size)
            var index = 0
            for (y in height - 1 downTo 0) {
                for (x in width - 1 downTo 0) {
                    out[index++] = data[y * width + x]
                }
            }
            LuminanceFrame(out, width, height)
        }
        270 -> {
            val out = ByteArray(data.size)
            var index = 0
            for (x in width - 1 downTo 0) {
                for (y in 0 until height) {
                    out[index++] = data[y * width + x]
                }
            }
            LuminanceFrame(out, height, width)
        }
        else -> null
    }
}

