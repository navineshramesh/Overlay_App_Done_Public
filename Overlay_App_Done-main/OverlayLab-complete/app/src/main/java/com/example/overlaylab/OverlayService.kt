package com.example.overlaylab

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class OverlayService : Service() {

    companion object {
        const val ACTION_START = "com.example.overlaylab.START"
        const val ACTION_STOP = "com.example.overlaylab.STOP"
        const val EXTRA_TRIGGER_PKG = "trigger_pkg"

        private const val CHANNEL_ID = "overlay_channel"
        private const val NOTIF_ID = 1001

        @Volatile var isRunning = false
        @Volatile var triggeredBy: String? = null
    }

    private lateinit var windowManager: WindowManager
    private lateinit var prefs: SharedPreferences
    private val mainHandler = Handler(Looper.getMainLooper())

    private var overlayView: ImageView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var cachedBitmap: Bitmap? = null
    private var loadedVersion = -1L
    private var loadedOpaque: Boolean? = null
    private var applyPosted = false

    private var startX = 0
    private var startY = 0
    private var touchStartX = 0f
    private var touchStartY = 0f
    private var dragging = false

    private val applyPreferencesRunnable = Runnable {
        applyPosted = false
        if (overlayView != null) applyFromPrefs()
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            OverlayPrefs.KEY_X,
            OverlayPrefs.KEY_Y,
            OverlayPrefs.KEY_WIDTH_DP,
            OverlayPrefs.KEY_HEIGHT_DP,
            OverlayPrefs.KEY_OPACITY_PERCENT,
            OverlayPrefs.KEY_TOUCH_THROUGH,
            OverlayPrefs.KEY_LOCK_POSITION,
            OverlayPrefs.KEY_IMAGE_VERSION -> scheduleApplyFromPrefs()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = OverlayPrefs.of(this)
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        // A non-null trigger package marks an automatically-triggered overlay.
        triggeredBy = intent?.getStringExtra(EXTRA_TRIGGER_PKG)
        enterForeground()

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        applyFromPrefs()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        triggeredBy = null
        mainHandler.removeCallbacks(applyPreferencesRunnable)
        applyPosted = false
        prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        overlayView?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
            }
            view.setImageDrawable(null)
        }
        overlayView = null
        layoutParams = null
        cachedBitmap?.let { if (!it.isRecycled) it.recycle() }
        cachedBitmap = null
        super.onDestroy()
    }

    private fun scheduleApplyFromPrefs() {
        if (applyPosted) return
        applyPosted = true
        mainHandler.post(applyPreferencesRunnable)
    }

    private fun windowFlags(touchThrough: Boolean): Int {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (touchThrough) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return flags
    }

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics
    ).toInt()

    private fun applyFromPrefs() {
        if (!File(filesDir, OverlayPrefs.IMAGE_FILE).exists()) {
            stopSelf()
            return
        }

        val autoTriggered = triggeredBy != null
        val storedTouchThrough = prefs.getBoolean(OverlayPrefs.KEY_TOUCH_THROUGH, true)
        val touchThrough = autoTriggered || storedTouchThrough
        val lockPosition = autoTriggered || prefs.getBoolean(
            OverlayPrefs.KEY_LOCK_POSITION,
            OverlayPrefs.DEFAULT_LOCK_POSITION
        )
        val allowDragging = !autoTriggered && !touchThrough && !lockPosition

        val widthPx = dp(
            prefs.getInt(OverlayPrefs.KEY_WIDTH_DP, OverlayPrefs.DEFAULT_WIDTH_DP)
                .coerceIn(OverlayPrefs.MIN_DP, OverlayPrefs.MAX_DP)
        )
        val heightPx = dp(
            prefs.getInt(OverlayPrefs.KEY_HEIGHT_DP, OverlayPrefs.DEFAULT_HEIGHT_DP)
                .coerceIn(OverlayPrefs.MIN_DP, OverlayPrefs.MAX_DP)
        )
        val opacityPercent = prefs.getInt(
            OverlayPrefs.KEY_OPACITY_PERCENT,
            OverlayPrefs.DEFAULT_OPACITY_PERCENT
        ).coerceIn(10, 100)
        val opacity = opacityPercent / 100f
        val opaqueMode = opacityPercent >= 99
        val version = prefs.getLong(OverlayPrefs.KEY_IMAGE_VERSION, 0L)

        val existing = overlayView
        val view = existing ?: ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_XY
        }

        try {
            if (!loadBitmapInto(view, version, opaqueMode)) {
                stopSelf()
                return
            }

            val desiredFormat = if (opaqueMode && cachedBitmap?.hasAlpha() == false) {
                PixelFormat.OPAQUE
            } else {
                PixelFormat.TRANSLUCENT
            }

            val lp = layoutParams ?: WindowManager.LayoutParams(
                widthPx,
                heightPx,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                windowFlags(touchThrough),
                desiredFormat
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }.also { layoutParams = it }

            val oldFormat = lp.format
            lp.width = widthPx
            lp.height = heightPx
            lp.x = prefs.getInt(OverlayPrefs.KEY_X, OverlayPrefs.DEFAULT_X)
            lp.y = prefs.getInt(OverlayPrefs.KEY_Y, OverlayPrefs.DEFAULT_Y)
            lp.flags = windowFlags(touchThrough)
            lp.format = desiredFormat
            lp.alpha = if (opaqueMode) 1.0f else opacity
            view.alpha = 1.0f
            view.setOnTouchListener(if (allowDragging) touchListener else null)

            if (existing == null) {
                windowManager.addView(view, lp)
                overlayView = view
            } else if (oldFormat != desiredFormat) {
                // Recreate only when the pixel format changes so SurfaceFlinger gets a new layer.
                windowManager.removeView(existing)
                windowManager.addView(existing, lp)
            } else {
                windowManager.updateViewLayout(existing, lp)
            }
        } catch (_: Exception) {
            stopSelf()
        }
    }

    /** Loads and caches one bitmap per image version and alpha mode. */
    private fun loadBitmapInto(view: ImageView, version: Long, opaqueMode: Boolean): Boolean {
        val current = cachedBitmap
        if (current != null && !current.isRecycled &&
            loadedVersion == version && loadedOpaque == opaqueMode
        ) {
            if (view.drawable == null) view.setImageBitmap(current)
            return true
        }

        val decoded = BitmapFactory.decodeFile(File(filesDir, OverlayPrefs.IMAGE_FILE).path)
            ?: return false
        val replacement = if (opaqueMode) {
            // RGB_565 has no alpha channel. Flatten transparent source pixels to black.
            val opaque = Bitmap.createBitmap(decoded.width, decoded.height, Bitmap.Config.RGB_565)
            Canvas(opaque).apply {
                drawColor(Color.BLACK)
                drawBitmap(decoded, 0f, 0f, null)
            }
            if (decoded !== opaque && !decoded.isRecycled) decoded.recycle()
            opaque
        } else {
            decoded
        }

        view.setImageBitmap(replacement)
        if (current != null && current !== replacement && !current.isRecycled) current.recycle()
        cachedBitmap = replacement
        loadedVersion = version
        loadedOpaque = opaqueMode
        return true
    }

    // ---------- Drag + pinch: only enabled in manual preview when both switches allow it ----------

    private val scaleDetector by lazy {
        ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val lp = layoutParams ?: return false
                val view = overlayView ?: return false
                val minPx = dp(OverlayPrefs.MIN_DP).toFloat()
                val maxPx = dp(OverlayPrefs.MAX_DP).toFloat()
                val lo = max(minPx / lp.width, minPx / lp.height)
                val hi = min(maxPx / lp.width, maxPx / lp.height)
                if (lo > hi) return false
                val factor = detector.scaleFactor.coerceIn(lo, hi)
                lp.width = (lp.width * factor).roundToInt()
                lp.height = (lp.height * factor).roundToInt()
                try {
                    windowManager.updateViewLayout(view, lp)
                } catch (_: Exception) {
                }
                return true
            }
        })
    }

    @SuppressLint("ClickableViewAccessibility")
    private val touchListener = View.OnTouchListener { view, event ->
        scaleDetector.onTouchEvent(event)
        val lp = layoutParams ?: return@OnTouchListener false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = lp.x
                startY = lp.y
                touchStartX = event.rawX
                touchStartY = event.rawY
                dragging = true
            }
            MotionEvent.ACTION_POINTER_DOWN -> dragging = false
            MotionEvent.ACTION_MOVE -> {
                if (dragging && event.pointerCount == 1 && !scaleDetector.isInProgress) {
                    lp.x = startX + (event.rawX - touchStartX).toInt()
                    lp.y = startY + (event.rawY - touchStartY).toInt()
                    try {
                        windowManager.updateViewLayout(view, lp)
                    } catch (_: Exception) {
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                saveGeometry()
                view.performClick()
            }
        }
        true
    }

    private fun saveGeometry() {
        val lp = layoutParams ?: return
        val density = resources.displayMetrics.density
        prefs.edit()
            .putInt(OverlayPrefs.KEY_X, lp.x)
            .putInt(OverlayPrefs.KEY_Y, lp.y)
            .putInt(
                OverlayPrefs.KEY_WIDTH_DP,
                (lp.width / density).roundToInt().coerceIn(OverlayPrefs.MIN_DP, OverlayPrefs.MAX_DP)
            )
            .putInt(
                OverlayPrefs.KEY_HEIGHT_DP,
                (lp.height / density).roundToInt().coerceIn(OverlayPrefs.MIN_DP, OverlayPrefs.MAX_DP)
            )
            .apply()
    }

    // ---------- Notification ----------

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Overlay service",
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun enterForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "Stop Overlay",
            stopIntent
        ).build()

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Overlay is running")
            .setContentText("Tap 'Stop Overlay' to remove it")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(stopAction)
            .build()
    }
}
