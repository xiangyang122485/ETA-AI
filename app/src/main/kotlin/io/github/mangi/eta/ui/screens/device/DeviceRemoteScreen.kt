package io.github.mangi.eta.ui.screens.device

import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.BridgeRemoteStatus
import io.github.mangi.eta.agent.device.DeviceBridgeClient
import io.github.mangi.eta.agent.device.RemoteH264Player
import io.github.mangi.eta.data.repository.DeviceSpaceRepository
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val SCROLL_STEP_PX = 56f

@Composable
internal fun DeviceRemoteScreen(deviceId: String, onBack: () -> Unit) {
    val devices by DeviceSpaceRepository.devicesFlow().collectAsState(initial = emptyList())
    val device = devices.firstOrNull { it.id == deviceId }
    val token = remember(deviceId) { DeviceSpaceRepository.token(deviceId) }
    val clientState = rememberDeviceClient(device, token)
    val client = (clientState as? DeviceClientState.Ready)?.client
    val scope = rememberCoroutineScope()
    val handler = remember { Handler(Looper.getMainLooper()) }
    val pump = remember(client) { client?.let { InputPump(it, scope) } }
    var frame by remember { mutableStateOf<Bitmap?>(null) }
    var screen by remember { mutableStateOf<BridgeRemoteStatus?>(null) }
    var ended by remember { mutableStateOf<String?>(null) }
    var h264Failed by remember { mutableStateOf(false) }
    var videoLive by remember { mutableStateOf(false) }
    var tunnelOpen by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf(0) }
    var showText by remember { mutableStateOf(false) }
    val view = LocalView.current

    fun retry() {
        ended = null
        h264Failed = false
        videoLive = false
        tunnelOpen = false
        frame = null
        attempt++
    }

    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }

    // 电脑屏幕本身是横的，远程画面页跟着锁横屏；离开时立即锁回竖屏，
    // 否则恢复成「跟随传感器」后手机还横着就继续横屏，回到列表页要转半天。
    val activity = LocalView.current.context as? Activity
    DisposableEffect(activity) {
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    DisposableEffect(client) {
        if (client == null) return@DisposableEffect onDispose {}
        val statusJob = scope.launch {
            screen = runCatching { client.remoteStatus() }.getOrNull()
        }
        onDispose { statusJob.cancel() }
    }

    DisposableEffect(client, h264Failed, attempt) {
        if (client == null || !h264Failed) return@DisposableEffect onDispose {}
        val disposed = AtomicBoolean(false)
        val stream = client.openStream(
            fps = 24,
            quality = 70,
            width = 1280,
            onFrame = { bytes ->
                if (!disposed.get()) {
                    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (decoded != null) handler.post { if (!disposed.get()) frame = decoded }
                }
            },
            onEnded = { failure ->
                handler.post { if (!disposed.get()) ended = failure?.message }
            },
        )
        stream.start()
        onDispose {
            disposed.set(true)
            stream.stop()
            pump?.close()
        }
    }

    var clock by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        val format = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
        while (true) {
            clock = format.format(java.util.Date())
            kotlinx.coroutines.delay(15_000)
        }
    }

    val density = LocalDensity.current
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        val boxW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val boxH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val videoW = (screen?.width ?: 1920).toFloat().coerceAtLeast(1f)
        val videoH = (screen?.height ?: 1080).toFloat().coerceAtLeast(1f)
        val fit = minOf(boxW / videoW, boxH / videoH)
        val drawW = (videoW * fit).roundToInt().coerceAtLeast(1)
        val drawH = (videoH * fit).roundToInt().coerceAtLeast(1)
        val gutterWidth = with(density) { ((boxW - drawW) / 2f).toDp() }
        // 电脑画面是 16:9，手机横屏比它宽，两侧留出的黑边够宽时把工具搬进去，
        // 画面不再被按钮压住，也不浪费那块空白。
        val useGutter = gutterWidth >= 46.dp
        val gestures = remoteGestures(screen, view, drawW, drawH, onEvent = { event -> pump?.send(event) })
        val bitmap = frame

        Box(
            Modifier
                .align(Alignment.Center)
                .size(with(density) { drawW.toDp() }, with(density) { drawH.toDp() }),
        ) {
            if (client != null && !h264Failed) {
                key(attempt) {
                    H264View(
                        client = client,
                        onOpened = { tunnelOpen = true },
                        onLive = {
                            tunnelOpen = true
                            videoLive = true
                        },
                        onFailed = { h264Failed = true },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (!videoLive) {
                    Text(
                        text = stringResource(
                            if (tunnelOpen) R.string.device_remote_waiting_frame else R.string.device_remote_connecting,
                        ),
                        color = Color.White,
                        style = MiuixTheme.textStyles.body1,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    )
                }
            } else if (bitmap != null) {
                RemoteSurface(bitmap = bitmap, modifier = Modifier.fillMaxSize())
            } else {
                val failureText = ended ?: (clientState as? DeviceClientState.Failed)?.detail
                Column(
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = failureText ?: stringResource(R.string.device_remote_connecting),
                        color = Color.White,
                        style = MiuixTheme.textStyles.body1,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = stringResource(
                            if (failureText != null) R.string.device_remote_ended else R.string.device_remote_hint,
                        ),
                        color = Color.White.copy(alpha = 0.6f),
                        style = MiuixTheme.textStyles.footnote2,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            Box(Modifier.matchParentSize().then(gestures))
        }

        val showKeys = bitmap != null || videoLive
        if (useGutter) {
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .fillMaxHeight()
                    .width(gutterWidth),
            ) {
                Column(
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OverlayIconButton(
                        onClick = onBack,
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        description = null,
                    )
                    OverlayIconButton(
                        onClick = { showText = true },
                        icon = Icons.Rounded.Keyboard,
                        description = stringResource(R.string.device_remote_keyboard),
                    )
                }
                Text(
                    text = clock,
                    color = Color.White.copy(alpha = 0.7f),
                    style = MiuixTheme.textStyles.footnote2,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp),
                )
            }
            if (showKeys) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .fillMaxHeight()
                        .width(gutterWidth)
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
                ) {
                    RemoteKeys.forEach { (code, label) ->
                        KeyTile(label) { pump?.send(JSONObject().put("type", "key").put("key", code)) }
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OverlayIconButton(
                    onClick = onBack,
                    icon = Icons.AutoMirrored.Rounded.ArrowBack,
                    description = null,
                )
                Text(
                    text = device?.name.orEmpty(),
                    color = Color.White,
                    style = MiuixTheme.textStyles.body1,
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = 0.35f))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
                OverlayIconButton(
                    onClick = { showText = true },
                    icon = Icons.Rounded.Keyboard,
                    description = stringResource(R.string.device_remote_keyboard),
                )
            }
            if (showKeys) {
                RemoteKeyBar(
                    onKey = { key -> pump?.send(JSONObject().put("type", "key").put("key", key)) },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                )
            }
        }

        if ((ended != null || (h264Failed && frame == null)) && !videoLive) {
            Text(
                text = stringResource(R.string.device_remote_retry),
                color = Color.White,
                style = MiuixTheme.textStyles.body1,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 24.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color.White.copy(alpha = 0.16f))
                    .clickable { retry() }
                    .padding(horizontal = 24.dp, vertical = 10.dp),
            )
        }
    }

    if (showText) {
        RemoteKeyboardSheet(
            onEvent = { event -> pump?.send(event) },
            onDismiss = { showText = false },
        )
    }
}

@Composable
private fun RemoteSurface(bitmap: Bitmap, modifier: Modifier = Modifier) {
    Image(
        bitmap = bitmap.asImageBitmap(),
        contentDescription = stringResource(R.string.device_remote_screen),
        contentScale = ContentScale.Fit,
        modifier = modifier,
    )
}

/** H.264 path: MediaCodec decodes straight onto a SurfaceView; touch rides on top. */
@Composable
private fun H264View(
    client: DeviceBridgeClient,
    onOpened: () -> Unit,
    onLive: () -> Unit,
    onFailed: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val live = rememberUpdatedState(onLive)
    val failed = rememberUpdatedState(onFailed)
    val opened = rememberUpdatedState(onOpened)
    val main = remember { Handler(Looper.getMainLooper()) }
    var player by remember { mutableStateOf<RemoteH264Player?>(null) }

    AndroidView(
        factory = { context ->
            SurfaceView(context).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        player?.stop()
                        val created = RemoteH264Player(
                            client = client,
                            surface = holder.surface,
                            onOpened = { main.post { opened.value() } },
                            onFirstFrame = { main.post { live.value() } },
                            onEnded = { failure ->
                                if (failure != null) main.post { failed.value() }
                            },
                        )
                        player = created
                        created.start()
                    }

                    override fun surfaceChanged(
                        holder: SurfaceHolder,
                        format: Int,
                        width: Int,
                        height: Int,
                    ) = Unit

                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        player?.stop()
                        player = null
                    }
                })
            }
        },
        modifier = modifier,
    )

    DisposableEffect(client) {
        onDispose {
            player?.stop()
            player = null
        }
    }
}

/**
 * Touch maps back into PC virtual-screen coordinates. Unlike detectTapGestures,
 * a tap is sent the moment the finger lifts — waiting out the double-tap timeout
 * adds 300 ms to every click, which is what made the old panel feel unusable.
 */
@Composable
private fun remoteGestures(
    screen: BridgeRemoteStatus?,
    hostView: View,
    widthPx: Int,
    heightPx: Int,
    onEvent: (JSONObject) -> Unit,
): Modifier {
    val screenW = screen?.width ?: 0
    val screenH = screen?.height ?: 0
    val originX = screen?.originX ?: 0
    val originY = screen?.originY ?: 0
    val gesture = remember { RemoteTouchGesture(hostView) }
    gesture.dragSlopPx = with(LocalDensity.current) { 8.dp.toPx() }
    gesture.scrollStepPx = SCROLL_STEP_PX * hostView.resources.displayMetrics.density / 3f
    gesture.onSend = { type, x, y, amount ->
        if (widthPx > 0 && heightPx > 0 && screenW > 0 && screenH > 0) {
            val px = originX + (x / widthPx * screenW).roundToInt()
            val py = originY + (y / heightPx * screenH).roundToInt()
            val event = JSONObject().put("type", type).put("x", px).put("y", py)
            if (amount != 0) event.put("amount", amount)
            onEvent(event)
        }
    }
    return Modifier.pointerInteropFilter { event -> gesture.handle(event) }
}

private class RemoteTouchGesture(private val hostView: View) {
    var onSend: ((String, Float, Float, Int) -> Unit)? = null
    var dragSlopPx = 24f
    var scrollStepPx = SCROLL_STEP_PX

    private var mode = MODE_IDLE
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var lastScrollY = 0f
    private var scrollAcc = 0f

    private val longPress = Runnable {
        if (mode == MODE_TAP) {
            mode = MODE_CONSUMED
            onSend?.invoke("right", downX, downY, 0)
        }
    }

    fun handle(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                hostView.requestUnbufferedDispatch(event)
                mode = MODE_TAP
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                onSend?.invoke("move", event.x, event.y, 0)
                hostView.postDelayed(longPress, LONG_PRESS_MS)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    hostView.removeCallbacks(longPress)
                    if (mode == MODE_DRAG) onSend?.invoke("up", lastX, lastY, 0)
                    mode = MODE_SCROLL
                    lastScrollY = centroidY(event)
                    scrollAcc = 0f
                }
            }

            MotionEvent.ACTION_MOVE -> when (mode) {
                MODE_TAP -> {
                    if (abs(event.x - downX) > dragSlopPx || abs(event.y - downY) > dragSlopPx) {
                        hostView.removeCallbacks(longPress)
                        mode = MODE_DRAG
                        onSend?.invoke("down", downX, downY, 0)
                        lastX = event.x
                        lastY = event.y
                        onSend?.invoke("move", event.x, event.y, 0)
                    }
                }

                MODE_DRAG -> {
                    lastX = event.x
                    lastY = event.y
                    onSend?.invoke("move", event.x, event.y, 0)
                }

                MODE_SCROLL -> {
                    val y = centroidY(event)
                    scrollAcc += y - lastScrollY
                    lastScrollY = y
                    if (abs(scrollAcc) >= scrollStepPx) {
                        val notches = (scrollAcc / scrollStepPx).toInt()
                        scrollAcc -= notches * scrollStepPx
                        if (notches != 0) onSend?.invoke("scroll", lastX, lastY, notches)
                    }
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (mode == MODE_SCROLL && event.pointerCount - 1 < 2) mode = MODE_CONSUMED
            }

            MotionEvent.ACTION_UP -> {
                hostView.removeCallbacks(longPress)
                when (mode) {
                    MODE_TAP -> onSend?.invoke("click", event.x, event.y, 0)
                    MODE_DRAG -> onSend?.invoke("up", event.x, event.y, 0)
                }
                mode = MODE_IDLE
            }

            MotionEvent.ACTION_CANCEL -> {
                hostView.removeCallbacks(longPress)
                if (mode == MODE_DRAG) onSend?.invoke("up", lastX, lastY, 0)
                mode = MODE_IDLE
            }
        }
        return true
    }

    private fun centroidY(event: MotionEvent): Float {
        var sum = 0f
        for (i in 0 until event.pointerCount) sum += event.getY(i)
        return sum / event.pointerCount
    }

    private companion object {
        const val MODE_IDLE = 0
        const val MODE_TAP = 1
        const val MODE_DRAG = 2
        const val MODE_SCROLL = 3
        const val MODE_CONSUMED = 4
        const val LONG_PRESS_MS = 650L
    }
}

private val RemoteKeys = listOf(
    "ESC" to "Esc",
    "TAB" to "Tab",
    "ENTER" to "Enter",
    "BACKSPACE" to "⌫",
    "UP" to "↑",
    "DOWN" to "↓",
    "LEFT" to "←",
    "RIGHT" to "→",
)

@Composable
private fun RemoteKeyBar(onKey: (String) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color.Black.copy(alpha = 0.45f))
            .padding(8.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RemoteKeys.forEach { (code, label) ->
            KeyTile(label) { onKey(code) }
        }
    }
}

@Composable
private fun KeyTile(label: String, onClick: () -> Unit) {
    Text(
        text = label,
        color = Color.White,
        fontSize = 12.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = 0.14f))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
    )
}

@Composable
private fun OverlayIconButton(onClick: () -> Unit, icon: ImageVector, description: String?) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color.Black.copy(alpha = 0.35f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = Color.White,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun RemoteKeyboardSheet(onEvent: (JSONObject) -> Unit, onDismiss: () -> Unit) {
    var mode by remember { mutableStateOf(RemoteKeyboardMode.PC) }
    val ime = LocalSoftwareKeyboardController.current
    fun close() {
        ime?.hide()
        onDismiss()
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { close() },
            ),
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp))
                .background(Color(0xF2161616))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .navigationBarsPadding()
                .padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ModeChip(stringResource(R.string.device_remote_kb_pc), mode == RemoteKeyboardMode.PC) {
                    ime?.hide()
                    mode = RemoteKeyboardMode.PC
                }
                ModeChip(stringResource(R.string.device_remote_kb_phone), mode == RemoteKeyboardMode.PHONE) {
                    mode = RemoteKeyboardMode.PHONE
                }
                Box(Modifier.weight(1f))
                KeyTile(stringResource(R.string.device_remote_kb_hide)) { close() }
            }
            Box(Modifier.padding(top = 8.dp)) {
                when (mode) {
                    RemoteKeyboardMode.PC -> PcKeyboard(onEvent)
                    RemoteKeyboardMode.PHONE -> PhoneKeyboard(onEvent)
                }
            }
        }
    }
}

@Composable
private fun ModeChip(label: String, active: Boolean, onClick: () -> Unit) {
    Text(
        text = label,
        color = if (active) Color.Black else Color.White.copy(alpha = 0.85f),
        fontSize = 13.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) Color.White else Color.White.copy(alpha = 0.14f))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

@Composable
private fun KbKey(
    label: String,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .height(38.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) Color.White else Color.White.copy(alpha = 0.14f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (active) Color.Black else Color.White,
            fontSize = 12.sp,
            maxLines = 1,
        )
    }
}

/** 电脑键盘：按键发到电脑；Ctrl/Alt/Shift/Win 是常驻修饰键，点一下亮、再点灭。 */
@Composable
private fun PcKeyboard(onEvent: (JSONObject) -> Unit) {
    val modifiers = remember { mutableStateMapOf("ctrl" to false, "alt" to false, "shift" to false, "win" to false) }
    fun send(token: String) {
        val active = modifiers.filterValues { it }.keys.toList()
        when {
            active.isNotEmpty() -> onEvent(
                JSONObject().put("type", "hotkey").put("hotkey", (active + token).joinToString("+")),
            )
            token.length == 1 -> onEvent(JSONObject().put("type", "type").put("text", token))
            else -> onEvent(JSONObject().put("type", "key").put("key", token))
        }
    }
    @Composable
    fun RowScope.char(label: String, token: String, weight: Float = 1f) {
        KbKey(label, modifier = Modifier.weight(weight)) { send(token) }
    }
    @Composable
    fun RowScope.mod(label: String, name: String, weight: Float = 1.2f) {
        KbKey(label, modifier = Modifier.weight(weight), active = modifiers[name] == true) {
            modifiers[name] = !(modifiers[name] ?: false)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            char("Esc", "ESC", 1.2f)
            listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0", "-", "=").forEach { char(it, it) }
            char("⌫", "BACKSPACE", 1.4f)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            char("Tab", "TAB", 1.4f)
            listOf("Q", "W", "E", "R", "T", "Y", "U", "I", "O", "P").forEach { char(it, it.lowercase()) }
            char("[", "[")
            char("]", "]")
            char("\\", "\\")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf("A", "S", "D", "F", "G", "H", "J", "K", "L").forEach { char(it, it.lowercase()) }
            char(";", ";")
            char("'", "'")
            char("Enter", "ENTER", 1.8f)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            mod("Shift", "shift", 1.8f)
            listOf("Z", "X", "C", "V", "B", "N", "M").forEach { char(it, it.lowercase()) }
            char(",", ",")
            char(".", ".")
            char("/", "/")
            mod("Shift", "shift", 1.8f)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            mod("Ctrl", "ctrl", 1.4f)
            mod("Win", "win", 1.0f)
            mod("Alt", "alt", 1.0f)
            char("Space", "SPACE", 4f)
            char("←", "LEFT")
            char("↓", "DOWN")
            char("↑", "UP")
            char("→", "RIGHT")
            char("Del", "DELETE", 1.2f)
        }
    }
}

/**
 * 手机键盘：调起系统输入法，已确认的文字按差异发给电脑；
 * 拼音组字过程中不发送，避免半截拼音落进电脑。
 */
@Composable
private fun PhoneKeyboard(onEvent: (JSONObject) -> Unit) {
    val focusRequester = remember { FocusRequester() }
    val ime = LocalSoftwareKeyboardController.current
    var value by remember { mutableStateOf(TextFieldValue("")) }
    var mirrored by remember { mutableStateOf("") }
    fun sendKey(name: String) {
        onEvent(JSONObject().put("type", "key").put("key", name))
    }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(120)
        runCatching { focusRequester.requestFocus() }
        ime?.show()
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            KbKey("⌫", modifier = Modifier.weight(1f)) { sendKey("BACKSPACE") }
            KbKey("Tab", modifier = Modifier.weight(1f)) { sendKey("TAB") }
            KbKey("Esc", modifier = Modifier.weight(1f)) { sendKey("ESC") }
            KbKey("←", modifier = Modifier.weight(1f)) { sendKey("LEFT") }
            KbKey("→", modifier = Modifier.weight(1f)) { sendKey("RIGHT") }
            KbKey("Enter", modifier = Modifier.weight(1.4f)) { sendKey("ENTER") }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Color.White.copy(alpha = 0.10f))
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            BasicTextField(
                value = value,
                onValueChange = { next ->
                    value = next
                    if (next.composition == null) {
                        val text = next.text
                        val shared = commonPrefixLength(mirrored, text)
                        repeat(mirrored.length - shared) { sendKey("BACKSPACE") }
                        val added = text.substring(shared)
                        if (added.isNotEmpty()) onEvent(JSONObject().put("type", "text").put("text", added))
                        mirrored = text
                    }
                },
                textStyle = MiuixTheme.textStyles.body1.copy(color = Color.White),
                cursorBrush = SolidColor(Color.White),
                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
            )
            if (value.text.isEmpty()) {
                Text(
                    text = stringResource(R.string.device_remote_text_hint),
                    color = Color.White.copy(alpha = 0.4f),
                    style = MiuixTheme.textStyles.body1,
                )
            }
        }
    }
}

private enum class RemoteKeyboardMode { PC, PHONE }

private fun commonPrefixLength(a: String, b: String): Int {
    var i = 0
    while (i < a.length && i < b.length && a[i] == b[i]) i++
    return i
}

/** 串行发往桥的输入队列：手势高频事件先入队，再成批 POST，保证顺序且不打爆桥。 */
private class InputPump(private val client: DeviceBridgeClient, scope: CoroutineScope) {
    private val channel = Channel<JSONObject>(Channel.UNLIMITED)
    private val job = scope.launch {
        for (first in channel) {
            val batch = mutableListOf(first)
            while (batch.size < 32) {
                val next = channel.tryReceive().getOrNull() ?: break
                batch += next
            }
            runCatching { client.sendInput(*batch.toTypedArray()) }
        }
    }

    fun send(event: JSONObject) {
        channel.trySend(event)
    }

    fun close() {
        channel.close()
        job.cancel()
    }
}
