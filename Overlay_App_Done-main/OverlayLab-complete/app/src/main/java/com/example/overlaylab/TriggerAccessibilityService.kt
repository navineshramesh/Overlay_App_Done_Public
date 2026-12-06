
package com.example.overlaylab

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Accessibility state machine for native views and WebView/virtual-DOM screens.
 *
 * It never consumes key events. TYPE_VIEW_SCROLLED is intentionally ignored.
 * Accessibility-tree scanning is necessarily best-effort: custom canvases that expose no
 * meaningful nodes cannot be classified by an AccessibilityService.
 */
class TriggerAccessibilityService : AccessibilityService() {

    companion object {
        private const val SYSTEM_UI = "com.android.systemui"
        private const val ANDROID = "android"
        private const val SCAN_INTERVAL_MS = 120L
        private const val TRAILING_SCAN_DELAY_MS = 140L
        private const val MAX_SCAN_WALL_TIME_MS = 25L
        private const val HIDE_GRACE_MS = 1_000L
        private const val RECENT_INTERACTION_MS = 1_500L
        private const val MAX_SCAN_NODES = 220
        private const val MAX_SCAN_DEPTH = 22
        private const val MAX_LOG_LINES = 400

        private val logLines = ArrayList<String>()
        private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

        @Synchronized
        fun dumpDebugLog(): String = logLines.joinToString("\n")

        @Synchronized
        fun clearDebugLog() {
            logLines.clear()
        }

        @Synchronized
        private fun appendLog(line: String) {
            if (logLines.size >= MAX_LOG_LINES) logLines.removeAt(0)
            logLines.add(clock.format(Date()) + " " + line)
        }
    }

    private data class WindowState(
        var triggerPresent: Boolean = false,
        var triggerSelected: Boolean = false,
        var otherSelected: Boolean = false,
        var triggerHeading: Boolean = false,
        var otherHeading: Boolean = false,
        var focusedTrigger: Boolean = false,
        var nodeCount: Int = 0
    )

    private val handler = Handler(Looper.getMainLooper())
    private val prefs: SharedPreferences by lazy { OverlayPrefs.of(this) }

    private var pendingShow: Runnable? = null
    private var pendingPackage: String? = null
    private var activeTargetPackage: String? = null
    private var overlayShownAt = 0L
    private var lastScanAt = 0L
    private var lastInteractionAt = 0L
    private var lastContentMatchAt = 0L
    private var trailingScan: Runnable? = null

    private var homePackage: String? = null

    private fun autoTriggerEnabled() =
        prefs.getBoolean(OverlayPrefs.KEY_AUTO_TRIGGER, false)

    private fun triggerText() =
        prefs.getString(
            OverlayPrefs.KEY_TRIGGER_BUTTON_TEXT,
            OverlayPrefs.DEFAULT_TRIGGER_BUTTON_TEXT
        )?.trim().orEmpty()

    private fun targetFilter() =
        prefs.getString(OverlayPrefs.KEY_TARGET_PACKAGE_FILTER, "")?.trim().orEmpty()

    private fun hideOnNavigation() =
        prefs.getBoolean(
            OverlayPrefs.KEY_AUTO_HIDE_NAV_CHANGE,
            OverlayPrefs.DEFAULT_AUTO_HIDE_NAV_CHANGE
        )

    private fun hideOnAppExit() =
        prefs.getBoolean(
            OverlayPrefs.KEY_AUTO_HIDE_APP_EXIT,
            OverlayPrefs.DEFAULT_AUTO_HIDE_APP_EXIT
        )

    private fun debugEnabled() =
        prefs.getBoolean(OverlayPrefs.KEY_DEBUG_LOG, false)

    private inline fun log(message: () -> String) {
        if (debugEnabled()) appendLog(message())
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        homePackage = runCatching {
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            packageManager.resolveActivity(home, 0)?.activityInfo?.packageName
        }.getOrNull()
        log { "SERVICE connected" }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        cancelPendingShow()
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val pkg = event.packageName?.toString() ?: return

        // These exclusions must precede all app-exit/show/hide handling.
        if (isIgnoredPackage(pkg)) return

        // Once SHOW is queued, do not let subsequent WebView event storms compete with it.
        if (pendingPackage != null && (
                event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED
            )
        ) return

        if (!autoTriggerEnabled()) {
            cancelPendingShow()
            return
        }

        val needle = triggerText()
        if (needle.isBlank()) {
            cancelPendingShow()
            return
        }
        if (!matchesTargetFilter(pkg)) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> handleClick(event, pkg, needle)
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED -> {
                lastInteractionAt = SystemClock.uptimeMillis()
                scanActiveWindowThrottled(pkg, needle)
            }
            AccessibilityEvent.TYPE_VIEW_SELECTED -> {
                lastInteractionAt = SystemClock.uptimeMillis()
                handleSelection(event, pkg, needle)
                scanActiveWindowThrottled(pkg, needle)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                    handleWindowStateChange(event, pkg)
                    if (activeTargetPackage != null && pkg != activeTargetPackage) return
                }
                scanActiveWindowThrottled(pkg, needle)
            }
            // Scrolling is not a navigation signal.
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> Unit
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK &&
            event.action == KeyEvent.ACTION_UP &&
            activeTargetPackage != null &&
            pastHideGrace()
        ) {
            log { "HIDE reason=BACK pkg=$activeTargetPackage" }
            stopTriggeredOverlay("BACK")
        }
        return false
    }

    private fun isIgnoredPackage(pkg: String): Boolean {
        if (pkg == packageName || pkg == SYSTEM_UI || pkg == ANDROID) return true
        if (pkg == homePackage) return true
        return runCatching {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.enabledInputMethodList.any { it.packageName == pkg }
        }.getOrDefault(false)
    }

    private fun matchesTargetFilter(pkg: String): Boolean {
        val filter = targetFilter()
        return filter.isBlank() ||
            pkg.contains(filter, ignoreCase = true) ||
            pkg.startsWith(filter, ignoreCase = true)
    }

    private fun ownerPackage(): String? =
        pendingPackage ?: activeTargetPackage ?: OverlayService.triggeredBy

    private fun pastHideGrace(): Boolean =
        overlayShownAt == 0L || SystemClock.uptimeMillis() - overlayShownAt > HIDE_GRACE_MS

    private fun handleWindowStateChange(event: AccessibilityEvent, pkg: String) {
        val owner = ownerPackage() ?: return
        if (pkg == owner) return
        if (!hideOnAppExit() || !pastHideGrace()) return
        // isIgnoredPackage() above already filtered SystemUI, keyboards and launcher packages.
        log { "HIDE reason=APP_EXIT from=$owner to=$pkg class=${event.className}" }
        stopTriggeredOverlay("APP_EXIT")
    }

    private fun handleClick(event: AccessibilityEvent, pkg: String, needle: String) {
        lastInteractionAt = SystemClock.uptimeMillis()
        val labels = collectEventLabels(event)
        val isTrigger = labels.any { labelMatches(it, needle) }
        log { "CLICK pkg=$pkg labels=$labels trigger=$isTrigger" }

        val owner = ownerPackage()
        if (isTrigger) {
            if (owner == null) scheduleShow(pkg)
            else if (owner == pkg) {
                lastContentMatchAt = SystemClock.uptimeMillis()
                log { "CONTENT_MATCH source=CLICK pkg=$pkg" }
            }
            return
        }

        if (owner == pkg && hideOnNavigation() && pastHideGrace() &&
            isBoundedInteractiveClick(event)
        ) {
            stopTriggeredOverlay("NON_TRIGGER_CLICK")
        }
    }

    private fun handleSelection(event: AccessibilityEvent, pkg: String, needle: String) {
        val labels = collectEventLabels(event)
        val trigger = labels.any { labelMatches(it, needle) }
        val source = event.source
        val selected = try {
            source != null && (source.isSelected || source.isChecked || source.isFocused)
        } finally {
            source?.recycle()
        }
        log { "SELECTED pkg=$pkg labels=$labels selected=$selected trigger=$trigger" }

        if (trigger && selected) {
            lastContentMatchAt = SystemClock.uptimeMillis()
            if (ownerPackage() == null) scheduleShow(pkg)
        } else if (ownerPackage() == pkg && selected && hideOnNavigation() && pastHideGrace()) {
            stopTriggeredOverlay("OTHER_SELECTION")
        }
    }

    private fun collectEventLabels(event: AccessibilityEvent): Set<String> {
        val labels = LinkedHashSet<String>()
        event.text?.forEach { addLabel(labels, it) }
        addLabel(labels, event.contentDescription)
        val source = event.source ?: return labels
        try {
            addLabel(labels, source.text)
            addLabel(labels, source.contentDescription)
            for (i in 0 until minOf(source.childCount, 8)) {
                val child = source.getChild(i) ?: continue
                try {
                    addLabel(labels, child.text)
                    addLabel(labels, child.contentDescription)
                } finally {
                    child.recycle()
                }
            }
        } finally {
            source.recycle()
        }
        return labels
    }

    private fun addLabel(into: MutableSet<String>, value: CharSequence?) {
        value?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let(into::add)
    }

    private fun labelMatches(label: String, needle: String): Boolean =
        label.contains(needle, ignoreCase = true) &&
            label.length <= (needle.length + 48).coerceAtLeast(64)

    private fun isBoundedInteractiveClick(event: AccessibilityEvent): Boolean {
        val dm = resources.displayMetrics
        val screenWidth = dm.widthPixels.coerceAtLeast(1)
        val screenHeight = dm.heightPixels.coerceAtLeast(1)
        var node = event.source ?: return false
        var depth = 0
        try {
            while (depth <= 2) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val bounded = !bounds.isEmpty &&
                    bounds.width() < screenWidth * 0.90f &&
                    bounds.height() < screenHeight * 0.90f
                val cls = node.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
                val interactive = node.isClickable || node.isCheckable ||
                    node.isSelected || node.isFocusable ||
                    cls.contains("button") || cls.contains("tab") ||
                    cls.contains("spinner") || cls.contains("menu")
                if (bounded && interactive) return true
                val parent = node.parent
                node.recycle()
                node = parent ?: return false
                depth++
            }
        } finally {
            runCatching { node.recycle() }
        }
        return false
    }

    private fun scanActiveWindowThrottled(pkg: String, needle: String) {
        val now = SystemClock.uptimeMillis()
        if (now - lastScanAt < SCAN_INTERVAL_MS) {
            scheduleTrailingScan(pkg, needle)
            return
        }
        lastScanAt = now
        trailingScan?.let(handler::removeCallbacks)
        trailingScan = null

        val root = rootInActiveWindow ?: return
        val state = try {
            if (root.packageName?.toString() == pkg) scanWindow(root, needle)
            else WindowState()
        } finally {
            root.recycle()
        }

        if (state.nodeCount == 0) return
        val owner = ownerPackage()
        if (owner == null) {
            val recentInteraction = now - lastInteractionAt <= RECENT_INTERACTION_MS
            val showMatch = state.triggerSelected || state.triggerHeading ||
                (recentInteraction && state.triggerPresent &&
                    !state.otherSelected && !state.otherHeading)

            if (showMatch) {
                log {
                    "CONTENT_MATCH pkg=$pkg selected=${state.triggerSelected} " +
                        "heading=${state.triggerHeading} recent=$recentInteraction"
                }
                lastContentMatchAt = now
                scheduleShow(pkg)
            }
            return
        }

        if (owner != pkg || !hideOnNavigation() || !pastHideGrace()) return

        // Positive evidence of another selected tab or a different primary page heading wins.
        // Unknown/empty trees are deliberately not interpreted as navigation.
        if (state.triggerSelected || state.triggerHeading) return
        if (state.otherSelected) {
            stopTriggeredOverlay("WEB_OTHER_TAB_SELECTED")
        } else if (state.otherHeading) {
            stopTriggeredOverlay("WEB_HEADING_CHANGED")
        }
    }

    private fun scanWindow(root: AccessibilityNodeInfo, needle: String): WindowState {
        val result = WindowState()
        val screenHeight = resources.displayMetrics.heightPixels.coerceAtLeast(1)
        val scanStartMs = SystemClock.uptimeMillis()
        val earlyExit = activeTargetPackage == null
        walkNode(
            node = root,
            needle = needle,
            depth = 0,
            budget = intArrayOf(MAX_SCAN_NODES),
            screenHeight = screenHeight,
            out = result,
            insideNav = false,
            earlyExit = earlyExit,
            scanStartMs = scanStartMs
        )
        return result
    }

    private fun walkNode(
        node: AccessibilityNodeInfo,
        needle: String,
        depth: Int,
        budget: IntArray,
        screenHeight: Int,
        out: WindowState,
        insideNav: Boolean,
        earlyExit: Boolean,
        scanStartMs: Long
    ) {
        if (depth > MAX_SCAN_DEPTH || budget[0] <= 0) return
        if (SystemClock.uptimeMillis() - scanStartMs > MAX_SCAN_WALL_TIME_MS) return

        budget[0]--
        out.nodeCount++

        val text = node.text?.toString()?.trim().orEmpty()
        val description = node.contentDescription?.toString()?.trim().orEmpty()
        val labels = listOf(text, description).filter { it.isNotBlank() }
        val triggerLabel = labels.any { labelMatches(it, needle) }
        val selected = node.isSelected || node.isChecked
        val focused = node.isFocused || node.isAccessibilityFocused

        if (triggerLabel) {
            out.triggerPresent = true
            if (selected) out.triggerSelected = true
            if (focused) out.focusedTrigger = true
        } else if (selected && labels.any { it.length <= 100 }) {
            out.otherSelected = true
        }

        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val topProminent = !bounds.isEmpty && bounds.top >= 0 &&
            bounds.top < screenHeight * 0.30f &&
            bounds.height() < screenHeight * 0.22f
        val className = node.className?.toString().orEmpty()
        val textNode = className.contains("TextView", true) ||
            className.contains("text", true) ||
            (Build.VERSION.SDK_INT >= 28 && node.isHeading)

        if (topProminent && textNode && !insideNav) {
            if (triggerLabel) out.triggerHeading = true
            else if (labels.any { it.length in 2..100 }) out.otherHeading = true
        }

        if (earlyExit && (out.triggerHeading || out.triggerSelected) &&
            !out.otherSelected && !out.otherHeading
        ) return

        val childInsideNav = insideNav || isNavigationContainer(node)
        for (i in 0 until minOf(node.childCount, 100)) {
            if (budget[0] <= 0 ||
                SystemClock.uptimeMillis() - scanStartMs > MAX_SCAN_WALL_TIME_MS
            ) break
            if (earlyExit && (out.triggerHeading || out.triggerSelected) &&
                !out.otherSelected && !out.otherHeading
            ) break

            val child = node.getChild(i) ?: continue
            try {
                walkNode(
                    node = child,
                    needle = needle,
                    depth = depth + 1,
                    budget = budget,
                    screenHeight = screenHeight,
                    out = out,
                    insideNav = childInsideNav,
                    earlyExit = earlyExit,
                    scanStartMs = scanStartMs
                )
            } finally {
                child.recycle()
            }
        }
    }

    /** Propagate navigation-container state down the tree; no parent-node IPC calls. */
    private fun isNavigationContainer(node: AccessibilityNodeInfo): Boolean {
        val cls = node.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
        val id = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
        return cls.contains("navigation") ||
            cls.contains("tablayout") ||
            cls.contains("tabbar") ||
            cls.contains("bottomnavigation") ||
            cls.contains("segmented") ||
            id.contains("navigation") ||
            id.contains("tabbar") ||
            id.contains("bottom_nav")
    }

    private fun scheduleTrailingScan(pkg: String, needle: String) {
        if (pendingPackage != null || trailingScan != null) return
        val job = Runnable {
            trailingScan = null
            if (pendingPackage == null && autoTriggerEnabled() && matchesTargetFilter(pkg)) {
                scanActiveWindowThrottled(pkg, needle)
            }
        }
        trailingScan = job
        handler.postDelayed(job, TRAILING_SCAN_DELAY_MS)
    }

    private fun scheduleShow(pkg: String) {
        if (ownerPackage() == pkg || OverlayService.isRunning) return
        cancelPendingShow()
        val delay = prefs.getInt(
            OverlayPrefs.KEY_APPEAR_DELAY_MS,
            OverlayPrefs.DEFAULT_APPEAR_DELAY_MS
        ).coerceIn(0, OverlayPrefs.MAX_APPEAR_DELAY_MS)

        log { "SHOW scheduled pkg=$pkg delay=${delay}ms" }
        if (delay <= 20) {
            // Bypass a potentially backlogged main-looper queue for near-zero delays.
            pendingShow = null
            pendingPackage = null
            startTriggeredOverlay(pkg)
            return
        }

        pendingPackage = pkg
        val job = Runnable {
            pendingShow = null
            pendingPackage = null
            startTriggeredOverlay(pkg)
        }
        pendingShow = job
        handler.postDelayed(job, delay.toLong())
    }

    private fun startTriggeredOverlay(pkg: String) {
        if (!autoTriggerEnabled() || !matchesTargetFilter(pkg)) return
        if (!Settings.canDrawOverlays(this)) {
            log { "SHOW skipped: overlay permission missing" }
            return
        }
        if (!File(filesDir, OverlayPrefs.IMAGE_FILE).exists()) {
            log { "SHOW skipped: no image selected" }
            return
        }

        activeTargetPackage = pkg
        overlayShownAt = SystemClock.uptimeMillis()
        val intent = Intent(this, OverlayService::class.java)
            .setAction(OverlayService.ACTION_START)
            .putExtra(OverlayService.EXTRA_TRIGGER_PKG, pkg)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
            else startService(intent)
            log { "SHOW pkg=$pkg" }
        } catch (e: Exception) {
            activeTargetPackage = null
            overlayShownAt = 0L
            log { "SHOW failed: $e" }
        }
    }

    private fun cancelPendingShow() {
        trailingScan?.let(handler::removeCallbacks)
        pendingShow?.let(handler::removeCallbacks)
        pendingShow = null
        pendingPackage = null
        trailingScan = null
    }

    private fun stopTriggeredOverlay(reason: String) {
        cancelPendingShow()
        activeTargetPackage = null
        overlayShownAt = 0L
        log { "HIDE reason=$reason" }
        stopService(Intent(this, OverlayService::class.java))
    }
}
