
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
import android.graphics.Paint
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

        @Volatile
        var isRunning = false

        @Volatile
        var triggeredBy: String? = null
    }

    private lateinit var windowManager: WindowManager
    private lateinit var prefs: SharedPreferences

    private var overlayView: ImageView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    // Keep the decoded image alive across opacity, position and touch-mode changes.
    private var cachedBitmap: Bitmap? = null
    private var loadedVersion = -1L
    private var loadedWidthPx = 0
    private var loadedHeightPx = 0
    private var loadedOpaqueMode: Boolean? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var applyPosted = false

    private val visualPreferenceKeys = setOf(
        OverlayPrefs.KEY_X,
        OverlayPrefs.KEY_Y,
        OverlayPrefs.KEY_WIDTH_DP,
        OverlayPrefs.KEY_HEIGHT_DP,
        OverlayPrefs.KEY_OPACITY_PERCENT,
        OverlayPrefs.KEY_LOCK_ASPECT,
        OverlayPrefs.KEY_ASPECT,
        OverlayPrefs.KEY_TOUCH_THROUGH,
        OverlayPrefs.KEY_LOCK_POSITION,
        OverlayPrefs.KEY_IMAGE_VERSION
    )

    private val applyPreferencesRunnable = Runnable {
        applyPosted = false
        if (overlayView != null) applyFromPrefs()
    }

    // Drag state
    private var startX = 0
    private var startY = 0
    private var touchStartX = 0f
    private var touchStartY = 0f
    private var dragging = false

    private val prefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key != null && key in visualPreferenceKeys && overlayView != null) {
                // Coalesce bursts of slider/preference writes into one main-thread update.
                if (!applyPosted) {
                    applyPosted = true
                    mainHandler.post(applyPreferencesRunnable)
                }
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

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        // A new accessibility trigger can update the package on an already-running service.
        triggeredBy = intent?.getStringExtra(EXTRA_TRIGGER_PKG)

        // Must happen promptly after startForegroundService().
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

        cachedBitmap?.let { bitmap ->
            if (!bitmap.isRecycled) bitmap.recycle()
        }

        cachedBitmap = null
        loadedVersion = -1L
        loadedWidthPx = 0
        loadedHeightPx = 0
        loadedOpaqueMode = null

        super.onDestroy()
    }

    // -------------------------------------------------------------------------
    // Overlay window
    // -------------------------------------------------------------------------

    private fun windowFlags(touchThrough: Boolean): Int {
        var flags =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        if (touchThrough) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }

        return flags
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()

    /**
     * Reads current settings and updates the existing overlay window in place.
     * Touch-through changes only update LayoutParams flags; the window is not removed
     * and re-added, avoiding SurfaceFlinger/window recreation flicker.
     */
    private fun applyFromPrefs() {
        if (!File(filesDir, OverlayPrefs.IMAGE_FILE).exists()) {
            stopSelf()
            return
        }

        // Automatically triggered overlays must never intercept touches or move.
        val autoTriggered = triggeredBy != null
        val configuredTouchThrough =
            prefs.getBoolean(OverlayPrefs.KEY_TOUCH_THROUGH, true)
        val lockPosition = prefs.getBoolean(
            OverlayPrefs.KEY_LOCK_POSITION,
            OverlayPrefs.DEFAULT_LOCK_POSITION
        )
        val touchThrough = autoTriggered || configuredTouchThrough
        val allowDragging = !autoTriggered && !configuredTouchThrough && !lockPosition

        val widthPx = dp(
            prefs.getInt(
                OverlayPrefs.KEY_WIDTH_DP,
                OverlayPrefs.DEFAULT_WIDTH_DP
            ).coerceIn(OverlayPrefs.MIN_DP, OverlayPrefs.MAX_DP)
        ).coerceAtLeast(1)

        val heightPx = dp(
            prefs.getInt(
                OverlayPrefs.KEY_HEIGHT_DP,
                OverlayPrefs.DEFAULT_HEIGHT_DP
            ).coerceIn(OverlayPrefs.MIN_DP, OverlayPrefs.MAX_DP)
        ).coerceAtLeast(1)

        val opacityPercent = prefs.getInt(
            OverlayPrefs.KEY_OPACITY_PERCENT,
            OverlayPrefs.DEFAULT_OPACITY_PERCENT
        ).coerceIn(10, 100)

        val opacity = opacityPercent / 100f
        val fullyOpaque = opacityPercent >= 99
        val imageVersion = prefs.getLong(OverlayPrefs.KEY_IMAGE_VERSION, 0L)

        val params = layoutParams ?: WindowManager.LayoutParams(
            widthPx,
            heightPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            windowFlags(touchThrough),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }.also {
            layoutParams = it
        }

        params.width = widthPx
        params.height = heightPx
        params.x = prefs.getInt(OverlayPrefs.KEY_X, OverlayPrefs.DEFAULT_X)
        params.y = prefs.getInt(OverlayPrefs.KEY_Y, OverlayPrefs.DEFAULT_Y)
        params.flags = windowFlags(touchThrough)

        // At 100%, explicitly use alpha=1.0 rather than relying on a rounded slider value.
        params.alpha = if (fullyOpaque) 1.0f else opacity

        try {
            val existing = overlayView

            if (existing == null) {
                val view = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.FIT_XY
                    alpha = 1.0f
                }

                if (!loadBitmapInto(view, imageVersion, widthPx, heightPx, fullyOpaque)) {
                    stopSelf()
                    return
                }

                view.alpha = 1.0f
                view.setOnTouchListener(if (allowDragging) touchListener else null)

                params.format = windowPixelFormat(fullyOpaque)
                windowManager.addView(view, params)
                overlayView = view
            } else {
                if (!loadBitmapInto(existing, imageVersion, widthPx, heightPx, fullyOpaque)) {
                    stopSelf()
                    return
                }

                // Keep the child view fully opaque. Overall opacity belongs to the window.
                existing.alpha = 1.0f
                existing.setOnTouchListener(if (allowDragging) touchListener else null)

                val oldFormat = params.format
                val newFormat = windowPixelFormat(fullyOpaque)
                params.format = newFormat

                if (oldFormat != newFormat) {
                    // Pixel format is a window-creation attribute on some Android builds.
                    windowManager.removeView(existing)
                    windowManager.addView(existing, params)
                } else {
                    windowManager.updateViewLayout(existing, params)
                }
            }
        } catch (_: Exception) {
            stopSelf()
        }
    }

    /**
     * Opaque PixelFormat is safe only when the image itself has no alpha channel
     * and the requested window opacity is fully opaque.
     */
    private fun windowPixelFormat(fullyOpaque: Boolean): Int =
        if (fullyOpaque && cachedBitmap?.hasAlpha() == false) {
            PixelFormat.OPAQUE
        } else {
            PixelFormat.TRANSLUCENT
        }

    /**
     * Reuses the in-memory bitmap unless the source version or target dimensions changed.
     * Large images are bounds-decoded first, then downsampled near the displayed dimensions.
     */
    private fun loadBitmapInto(
        view: ImageView,
        version: Long,
        requestedWidthPx: Int,
        requestedHeightPx: Int,
        opaqueMode: Boolean
    ): Boolean {
        val current = cachedBitmap

        if (current != null &&
            !current.isRecycled &&
            loadedVersion == version &&
            loadedWidthPx == requestedWidthPx &&
            loadedHeightPx == requestedHeightPx &&
            loadedOpaqueMode == opaqueMode
        ) {
            if (view.drawable == null) view.setImageBitmap(current)
            return true
        }

        val imageFile = File(filesDir, OverlayPrefs.IMAGE_FILE)
        if (!imageFile.exists()) return false

        val boundsOptions = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }

        BitmapFactory.decodeFile(imageFile.absolutePath, boundsOptions)

        if (boundsOptions.outWidth <= 0 || boundsOptions.outHeight <= 0) {
            return false
        }

        val sampleSize = calculateInSampleSize(
            sourceWidth = boundsOptions.outWidth,
            sourceHeight = boundsOptions.outHeight,
            requestedWidth = requestedWidthPx.coerceAtLeast(1),
            requestedHeight = requestedHeightPx.coerceAtLeast(1)
        )

        val decodeOptions = BitmapFactory.Options().apply {
            inJustDecodeBounds = false
            inSampleSize = sampleSize
            inPreferredConfig = if (opaqueMode) {
                Bitmap.Config.RGB_565
            } else {
                Bitmap.Config.ARGB_8888
            }
            inDither = true
        }

        val sourceBitmap = BitmapFactory.decodeFile(
            imageFile.absolutePath,
            decodeOptions
        ) ?: return false

        // RGB_565 has no alpha channel. Draw over black to explicitly flatten
        // transparent source pixels before the bitmap is attached to an OPAQUE window.
        val decoded = if (opaqueMode && sourceBitmap.config != Bitmap.Config.RGB_565) {
            Bitmap.createBitmap(
                sourceBitmap.width,
                sourceBitmap.height,
                Bitmap.Config.RGB_565
            ).also { flattened ->
                val canvas = Canvas(flattened)
                canvas.drawColor(Color.BLACK)
                canvas.drawBitmap(
                    sourceBitmap,
                    0f,
                    0f,
                    Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
                )
                if (flattened !== sourceBitmap && !sourceBitmap.isRecycled) {
                    sourceBitmap.recycle()
                }
            }
        } else {
            sourceBitmap
        }

        // Attach the replacement before releasing the old cached allocation.
        view.setImageBitmap(decoded)

        if (current != null &&
            current !== decoded &&
            !current.isRecycled
        ) {
            current.recycle()
        }

        cachedBitmap = decoded
        loadedVersion = version
        loadedWidthPx = requestedWidthPx
        loadedHeightPx = requestedHeightPx
        loadedOpaqueMode = opaqueMode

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

        while (
            halfWidth / sampleSize >= requestedWidth &&
            halfHeight / sampleSize >= requestedHeight
        ) {
            sampleSize *= 2
        }

        return sampleSize.coerceAtLeast(1)
    }

    // -------------------------------------------------------------------------
    // Drag and pinch (active only when touch-through mode is OFF)
    // -------------------------------------------------------------------------

    private val scaleDetector by lazy {
        ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val params = layoutParams ?: return false
                    val view = overlayView ?: return false

                    val minPx = dp(OverlayPrefs.MIN_DP).toFloat()
                    val maxPx = dp(OverlayPrefs.MAX_DP).toFloat()

                    val lowerFactor = max(
                        minPx / params.width,
                        minPx / params.height
                    )

                    val upperFactor = min(
                        maxPx / params.width,
                        maxPx / params.height
                    )

                    if (lowerFactor > upperFactor) return false

                    val factor = detector.scaleFactor.coerceIn(
                        lowerFactor,
                        upperFactor
                    )

                    params.width = (params.width * factor).roundToInt()
                    params.height = (params.height * factor).roundToInt()

                    try {
                        windowManager.updateViewLayout(view, params)
                    } catch (_: Exception) {
                    }

                    return true
                }
            }
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private val touchListener = View.OnTouchListener { view, event ->
        scaleDetector.onTouchEvent(event)

        val params = layoutParams ?: return@OnTouchListener false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = params.x
                startY = params.y
                touchStartX = event.rawX
                touchStartY = event.rawY
                dragging = true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                dragging = false
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragging &&
                    event.pointerCount == 1 &&
                    !scaleDetector.isInProgress
                ) {
                    params.x = startX + (event.rawX - touchStartX).toInt()
                    params.y = startY + (event.rawY - touchStartY).toInt()

                    try {
                        windowManager.updateViewLayout(view, params)
                    } catch (_: Exception) {
                    }
                }
            }

            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                saveGeometry()
                view.performClick()
            }
        }

        true
    }

    /** Persists position and size so the settings UI and next start use the same geometry. */
    private fun saveGeometry() {
        val params = layoutParams ?: return
        val density = resources.displayMetrics.density

        prefs.edit()
            .putInt(OverlayPrefs.KEY_X, params.x)
            .putInt(OverlayPrefs.KEY_Y, params.y)
            .putInt(
                OverlayPrefs.KEY_WIDTH_DP,
                (params.width / density)
                    .roundToInt()
                    .coerceIn(OverlayPrefs.MIN_DP, OverlayPrefs.MAX_DP)
            )
            .putInt(
                OverlayPrefs.KEY_HEIGHT_DP,
                (params.height / density)
                    .roundToInt()
                    .coerceIn(OverlayPrefs.MIN_DP, OverlayPrefs.MAX_DP)
            )
            .apply()
    }

    // -------------------------------------------------------------------------
    // Foreground notification
    // -------------------------------------------------------------------------

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Overlay service",
            NotificationManager.IMPORTANCE_LOW
        )

        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
    }

    private fun enterForeground() {
        val notification = buildNotification()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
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
            Icon.createWithResource(
                this,
                android.R.drawable.ic_menu_close_clear_cancel
            ),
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
