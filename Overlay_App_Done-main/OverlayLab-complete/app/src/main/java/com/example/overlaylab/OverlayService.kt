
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
import android.graphics.PixelFormat
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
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

        // Set by TriggerAccessibilityService: the package whose button tap started the overlay.
        const val EXTRA_TRIGGER_PKG = "trigger_pkg"

        private const val CHANNEL_ID = "overlay_channel"
        private const val NOTIF_ID = 1001

        /** True while this service is alive (same process as the accessibility service). */
        @Volatile
        var isRunning = false

        /**
         * Package whose button tap started the running overlay, or null if it was started
         * manually. Only overlays with a value here are ever auto-hidden.
         */
        @Volatile
        var triggeredBy: String? = null
    }

    private lateinit var windowManager: WindowManager
    private lateinit var prefs: SharedPreferences

    private var overlayView: ImageView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var loadedVersion = -1L
    private var cachedBitmap: Bitmap? = null
    private var cachedWidthPx = 0
    private var cachedHeightPx = 0
    private var appliedTouchThrough: Boolean? = null

    // Drag state
    private var startX = 0
    private var startY = 0
    private var touchStartX = 0f
    private var touchStartY = 0f
    private var dragging = false

    // Any change made in the app (sliders, X/Y, switches, new image) lands here live.
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (overlayView != null) applyFromPrefs()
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

        // A start from the accessibility trigger carries its package; a manual start does not.
        triggeredBy = intent?.getStringExtra(EXTRA_TRIGGER_PKG)

        // Must be called quickly after startForegroundService().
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
        prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
            it.setImageDrawable(null)
        }
        overlayView = null
        layoutParams = null
        cachedBitmap?.let { bitmap ->
            if (!bitmap.isRecycled) bitmap.recycle()
        }
        cachedBitmap = null
        loadedVersion = -1L
        cachedWidthPx = 0
        cachedHeightPx = 0
        appliedTouchThrough = null
        super.onDestroy()
    }

    // ---------- Overlay ----------

    private fun windowFlags(touchThrough: Boolean): Int {
        var f = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (touchThrough) f = f or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return f
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()

    /** Reads every setting from SharedPreferences and applies it to the overlay. */
    private fun applyFromPrefs() {
        if (!File(filesDir, OverlayPrefs.IMAGE_FILE).exists()) {
            stopSelf()
            return
        }

        val touchThrough = prefs.getBoolean(OverlayPrefs.KEY_TOUCH_THROUGH, true)
        val wPx = dp(
            prefs.getInt(OverlayPrefs.KEY_WIDTH_DP, OverlayPrefs.DEFAULT_WIDTH_DP)
                .coerceIn(OverlayPrefs.MIN_DP, OverlayPrefs.MAX_DP)
        )
        val hPx = dp(
            prefs.getInt(OverlayPrefs.KEY_HEIGHT_DP, OverlayPrefs.DEFAULT_HEIGHT_DP)
                .coerceIn(OverlayPrefs.MIN_DP, OverlayPrefs.MAX_DP)
        )
        val opacity = prefs.getInt(
            OverlayPrefs.KEY_OPACITY_PERCENT,
            OverlayPrefs.DEFAULT_OPACITY_PERCENT
        ).coerceIn(10, 100) / 100f
        val version = prefs.getLong(OverlayPrefs.KEY_IMAGE_VERSION, 0L)

        val lp = layoutParams ?: WindowManager.LayoutParams(
            wPx,
            hPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            windowFlags(touchThrough),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }.also {
            layoutParams = it
        }

        lp.width = wPx
        lp.height = hPx
        lp.x = prefs.getInt(OverlayPrefs.KEY_X, OverlayPrefs.DEFAULT_X)
        lp.y = prefs.getInt(OverlayPrefs.KEY_Y, OverlayPrefs.DEFAULT_Y)
        lp.flags = windowFlags(touchThrough)
        lp.alpha = opacity
        lp.format = PixelFormat.TRANSLUCENT

        try {
            val existing = overlayView
            if (existing == null) {
                val view = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.FIT_XY
                    alpha = 1f
                }
                if (!loadBitmapInto(view, version, wPx, hPx)) {
                    stopSelf()
                    return
                }
                view.setOnTouchListener(if (touchThrough) null else touchListener)
                windowManager.addView(view, lp)
                overlayView = view
                appliedTouchThrough = touchThrough
                return
            }

            if (!loadBitmapInto(existing, version, wPx, hPx)) {
                stopSelf()
                return
            }

            // Window alpha belongs to LayoutParams; keep the child view fully opaque.
            existing.alpha = 1f
            existing.setOnTouchListener(if (touchThrough) null else touchListener)

            // Recreate the window when NOT_TOUCHABLE changes. Some OEM window managers
            // retain stale composition/touch state when only updateViewLayout() is used.
            val touchModeChanged = appliedTouchThrough != null &&
                appliedTouchThrough != touchThrough
            if (touchModeChanged) {
                windowManager.removeView(existing)
                windowManager.addView(existing, lp)
            } else {
                windowManager.updateViewLayout(existing, lp)
            }
            appliedTouchThrough = touchThrough
        } catch (_: Exception) {
            stopSelf()
        }
    }

    /**
     * Reuses the in-memory bitmap when the source version and target dimensions match.
     * Otherwise bounds-decodes the file and samples it down near the actual overlay size.
     */
    private fun loadBitmapInto(
        view: ImageView,
        version: Long,
        requestedWidthPx: Int,
        requestedHeightPx: Int
    ): Boolean {
        val existing = cachedBitmap
        if (existing != null && !existing.isRecycled &&
            loadedVersion == version &&
            cachedWidthPx == requestedWidthPx &&
            cachedHeightPx == requestedHeightPx
        ) {
            view.setImageBitmap(existing)
            return true
        }

        val imageFile = File(filesDir, OverlayPrefs.IMAGE_FILE)
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeFile(imageFile.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false

        val sampleSize = calculateInSampleSize(
            bounds.outWidth,
            bounds.outHeight,
            requestedWidthPx.coerceAtLeast(1),
            requestedHeightPx.coerceAtLeast(1)
        )
        val options = BitmapFactory.Options().apply {
            inJustDecodeBounds = false
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inDither = true
        }
        val decoded = BitmapFactory.decodeFile(imageFile.absolutePath, options) ?: return false

        // Swap the drawable first, then release the old cached allocation.
        view.setImageBitmap(decoded)
        if (existing != null && existing !== decoded && !existing.isRecycled) {
            existing.recycle()
        }
        cachedBitmap = decoded
        loadedVersion = version
        cachedWidthPx = requestedWidthPx
        cachedHeightPx = requestedHeightPx
        return true
    }

    private fun calculateInSampleSize(
        sourceWidth: Int,
        sourceHeight: Int,
        requestedWidth: Int,
        requestedHeight: Int
    ): Int {
        var sampleSize = 1
        val halfWidth = sourceWidth / 2
        val halfHeight = sourceHeight / 2
        while (halfWidth / sampleSize >= requestedWidth &&
            halfHeight / sampleSize >= requestedHeight
        ) {
            sampleSize *= 2
        }
        return sampleSize.coerceAtLeast(1)
    }

    // ---------- Drag + pinch (only active when touch-through is OFF) ----------

    private val scaleDetector by lazy {
        ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val lp = layoutParams ?: return false
                val view = overlayView ?: return false
                val minPx = dp(OverlayPrefs.MIN_DP).toFloat()
                val maxPx = dp(OverlayPrefs.MAX_DP).toFloat()
                // Scale both sides by the same factor, clamped so neither leaves the range.
                val lo = max(minPx / lp.width, minPx / lp.height)
                val hi = min(maxPx / lp.width, maxPx / lp.height)
                if (lo > hi) return false
                val f = detector.scaleFactor.coerceIn(lo, hi)
                lp.width = (lp.width * f).roundToInt()
                lp.height = (lp.height * f).roundToInt()
                try {
                    windowManager.updateViewLayout(view, lp)
                } catch (_: Exception) {
                }
                return true
            }
        })
    }

    @SuppressLint("ClickableViewAccessibility")
    private val touchListener = View.OnTouchListener { v, event ->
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
            MotionEvent.ACTION_POINTER_DOWN -> {
                dragging = false // second finger = pinch, not drag
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging && event.pointerCount == 1 && !scaleDetector.isInProgress) {
                    lp.x = startX + (event.rawX - touchStartX).toInt()
                    lp.y = startY + (event.rawY - touchStartY).toInt()
                    try {
                        windowManager.updateViewLayout(v, lp)
                    } catch (_: Exception) {
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                saveGeometry()
                v.performClick()
            }
        }
        true
    }

    /** Persists position and size so the app UI and the next start pick them up. */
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
