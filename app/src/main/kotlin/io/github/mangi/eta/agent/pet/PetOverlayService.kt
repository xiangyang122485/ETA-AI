package io.github.mangi.eta.agent.pet

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.MainActivity
import java.io.File
import kotlin.math.abs

class PetOverlayService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val store by lazy { PetMarketStore(this) }
    private var windowManager: WindowManager? = null
    private var petView: PetSpriteView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var currentPetId: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            store.setOverlayEnabled(false)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this)) {
            store.setOverlayEnabled(false)
            Toast.makeText(this, "需要“显示在其他应用上层”权限才能显示桌面宠物", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundSafely()
        val pet = store.selectedPet()
        if (pet == null) {
            store.setOverlayEnabled(false)
            stopSelf()
            return START_NOT_STICKY
        }
        showOrUpdatePet(pet)
        return START_STICKY
    }

    private fun startForegroundSafely() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Eta 桌面宠物", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "保持桌面宠物悬浮显示"
                    }
                )
            }
        }
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PetOverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Eta 桌面宠物")
            .setContentText(store.selectedPet()?.name ?: "桌宠运行中")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_notification), "停止", stopIntent).build())
            .build()
        startForeground(NOTIFICATION_ID, notification)
    }

    private fun showOrUpdatePet(pet: InstalledPet) {
        val bitmap = loadSprite(pet) ?: run {
            toast("宠物图片加载失败，请重新安装")
            store.setOverlayEnabled(false)
            stopSelf()
            return
        }
        val existing = petView
        if (existing != null && currentPetId == pet.id) {
            existing.setSprite(bitmap)
            return
        }
        existing?.let { runCatching { windowManager?.removeView(it) } }
        val size = dp(104)
        val view = PetSpriteView(this, bitmap)
        val params = WindowManager.LayoutParams(
            size,
            (size * 208f / 192f).toInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(18)
            y = dp(260)
        }
        view.onWindowDrag = { dx, dy ->
            val p = layoutParams
            if (p != null) {
                p.x += dx
                p.y += dy
                runCatching { windowManager?.updateViewLayout(view, p) }
            }
        }
        petView = view
        layoutParams = params
        currentPetId = pet.id
        runCatching { windowManager?.addView(view, params) }.onFailure {
            toast("无法显示桌面宠物：${it.message ?: "未知错误"}")
            store.setOverlayEnabled(false)
            stopSelf()
        }
    }

    private fun loadSprite(pet: InstalledPet): Bitmap? {
        val dir = pet.dir.takeIf { it.isNotBlank() }?.let(::File) ?: store.petDir(pet.id)
        val file = listOf(File(dir, "spritesheet.webp"), File(dir, "spritesheet.png")).firstOrNull { it.exists() }
            ?: return null
        return runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
    }

    override fun onDestroy() {
        petView?.let { runCatching { windowManager?.removeView(it) } }
        petView = null
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private fun toast(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val ACTION_START = "io.github.mangi.eta.pet.START"
        const val ACTION_STOP = "io.github.mangi.eta.pet.STOP"
        private const val CHANNEL_ID = "eta_pet_overlay"
        private const val NOTIFICATION_ID = 4312

        fun start(context: Context) {
            val intent = Intent(context, PetOverlayService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, PetOverlayService::class.java))
        }
    }
}

/** Draws the 8x9 Codex sprite atlas. Rows are fixed by the Codex pet format. */
private class PetSpriteView(context: Context, sprite: Bitmap) : View(context) {
    private val handler = Handler(Looper.getMainLooper())
    private var sprite: Bitmap = sprite
    private var row = 0
    private var frames = 6
    private var frame = 0
    private var showingReaction = false
    private val srcRect = Rect()
    private val dstRect = Rect()
    var onWindowDrag: ((Int, Int) -> Unit)? = null

    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var moved = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val ticker = object : Runnable {
        override fun run() {
            frame++
            invalidate()
            handler.postDelayed(this, FRAME_MS)
        }
    }

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
        isClickable = true
    }

    fun setSprite(bitmap: Bitmap) {
        sprite = bitmap
        frame = 0
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        handler.postDelayed(ticker, FRAME_MS)
        playState(0, 6, null)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }

    private fun playState(newRow: Int, newFrames: Int, durationMs: Long?) {
        row = newRow
        frames = newFrames.coerceIn(1, 8)
        frame = 0
        showingReaction = durationMs != null
        invalidate()
        if (durationMs != null) {
            handler.postDelayed({
                if (showingReaction) {
                    showingReaction = false
                    playState(0, 6, null)
                }
            }, durationMs)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cellW = (sprite.width / 8).coerceAtLeast(1)
        val cellH = (sprite.height / 9).coerceAtLeast(1)
        val col = (frame % frames).coerceIn(0, 7)
        val r = row.coerceIn(0, 8)
        srcRect.set(col * cellW, r * cellH, (col + 1) * cellW, (r + 1) * cellH)
        dstRect.set(0, 0, width, height)
        canvas.drawBitmap(sprite, srcRect, dstRect, null)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                lastRawX = downRawX
                lastRawY = downRawY
                moved = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - lastRawX).toInt()
                val dy = (event.rawY - lastRawY).toInt()
                if (abs(event.rawX - downRawX) > touchSlop || abs(event.rawY - downRawY) > touchSlop) moved = true
                if (moved && (dx != 0 || dy != 0)) {
                    onWindowDrag?.invoke(dx, dy)
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!moved) {
                    // Tap reaction: row 3 is waving (4 frames).
                    playState(3, 4, 1600L)
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    companion object {
        private const val FRAME_MS = 160L
    }
}
