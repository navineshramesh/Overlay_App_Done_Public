
package com.example.overlaylab

import android.content.Context
import android.content.SharedPreferences

/** Single place for every SharedPreferences key and default used by the app. */
object OverlayPrefs {
    const val FILE = "overlay_prefs"
    const val IMAGE_FILE = "overlay_image.png"

    // Overlay appearance and position
    const val KEY_X = "x"
    const val KEY_Y = "y"
    const val KEY_WIDTH_DP = "width_dp"
    const val KEY_HEIGHT_DP = "height_dp"
    const val KEY_OPACITY_PERCENT = "opacity_pct"
    const val KEY_LOCK_ASPECT = "lock_aspect"
    const val KEY_ASPECT = "aspect"
    const val KEY_TOUCH_THROUGH = "touch_through"
    const val KEY_LOCK_POSITION = "lock_position"
    const val KEY_IMAGE_VERSION = "image_version"

    // Auto-trigger
    const val KEY_AUTO_TRIGGER = "auto_trigger"
    const val KEY_TRIGGER_BUTTON_TEXT = "trigger_text"
    const val KEY_TARGET_PACKAGE_FILTER = "target_pkg"
    const val KEY_APPEAR_DELAY_MS = "appear_delay_ms"
    const val KEY_AUTO_HIDE_APP_EXIT = "auto_hide_app_exit"
    const val KEY_AUTO_HIDE_NAV_CHANGE = "auto_hide_nav_change"
    const val KEY_DEBUG_LOG = "debug_log"

    const val DEFAULT_X = 200
    const val DEFAULT_Y = 600
    const val DEFAULT_WIDTH_DP = 200
    const val DEFAULT_HEIGHT_DP = 200
    const val DEFAULT_OPACITY_PERCENT = 100
    const val DEFAULT_LOCK_POSITION = true
    const val DEFAULT_TRIGGER_BUTTON_TEXT = "Sides"
    const val DEFAULT_APPEAR_DELAY_MS = 250
    const val DEFAULT_AUTO_HIDE_APP_EXIT = true
    const val DEFAULT_AUTO_HIDE_NAV_CHANGE = true

    const val MIN_DP = 20
    const val MAX_DP = 600
    const val MAX_APPEAR_DELAY_MS = 5000

    fun of(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(
            FILE,
            Context.MODE_PRIVATE
        )
}
