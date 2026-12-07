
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
 * TYPE_VIEW_SCROLLED is intentionally ignored so scrolling does not hide the overlay.
 * Screens that expose no useful accessibility nodes cannot be classified reliably.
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
    private var trailingScan: Runnable? = null
    private var resumeFollowUpScan: Runnable? = null

    private var activeTargetPackage: String? = null
    private var overlayShownAt = 0L

    private var lastScanAt = 0L
    private var lastInteractionAt = 0L
    private var lastContentMatchAt = 0L
    private var lastObservedRootPackage: String? = null

    private var homePackage: String? = null
    private var inputMethodPackages: Set<String> = emptySet()

    private fun autoTriggerEnabled(): Boolean =
        prefs.getBoolean(OverlayPrefs.KEY_AUTO_TRIGGER, false)

    private fun triggerText(): String =
        prefs.getString(
            OverlayPrefs.KEY_TRIGGER_BUTTON_TEXT,
            OverlayPrefs.DEFAULT_TRIGGER_BUTTON_TEXT
        )?.trim().orEmpty()

    private fun targetFilter(): String =
        prefs.getString(OverlayPrefs.KEY_TARGET_PACKAGE_FILTER, "")?.trim().orEmpty()

    private fun hideOnNavigation(): Boolean =
        prefs.getBoolean(
            OverlayPrefs.KEY_AUTO_HIDE_NAV_CHANGE,
            OverlayPrefs.DEFAULT_AUTO_HIDE_NAV_CHANGE
        )

    private fun hideOnAppExit(): Boolean =
        prefs.getBoolean(
            OverlayPrefs.KEY_AUTO_HIDE_APP_EXIT,
            OverlayPrefs.DEFAULT_AUTO_HIDE_APP_EXIT
        )

    private fun debugEnabled(): Boolean =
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

        inputMethodPackages = runCatching {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.enabledInputMethodList.map { it.packageName }.toSet()
        }.getOrDefault(emptySet())

        log { "SERVICE connected home=$homePackage" }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        cancelPendingShow()
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return

        val pkg = event.packageName?.toString()

        // Ignore our own overlay before checking the root window. It must never
        // be mistaken for the app that the user has exited.
        if (pkg == packageName) return

        // Keyboard windows are also excluded from exit detection.
        if (pkg != null && isKeyboardPackage(pkg)) return

        // Exit detection deliberately runs before SystemUI/home exclusions.
        // Home and Recents are the events that must stop an active triggered overlay.
        handleExitSignals(event, pkg)

        if (pkg == null || isIgnoredNonExitPackage(pkg)) return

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

        // A scheduled SHOW has priority over the WebView event stream. In particular,
        // content-change/focus storms must not keep doing accessibility tree work.
        if (pendingPackage != null && (
                event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED
            )
        ) {
            return
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                handleClick(event, pkg, needle)
            }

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
                scanActiveWindowThrottled(pkg, needle)
            }

            // Scrolling is never treated as a navigation event.
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> Unit
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK &&
            event.action == KeyEvent.ACTION_UP &&
            trackedTargetPackage() != null &&
            hideOnAppExit()
        ) {
            log { "HIDE reason=BACK pkg=${trackedTargetPackage()}" }
            stopTriggeredOverlay("BACK")
        }
        return false
    }

    /**
     * The currently active target is authoritative for show/hide state.
     * OverlayService.triggeredBy is used only as a recovery hint for app-exit
     * detection if the accessibility service has been recreated.
     */
    private fun trackedTargetPackage(): String? =
        activeTargetPackage
            ?: OverlayService.triggeredBy?.takeIf { OverlayService.isRunning }

    private fun ownerPackage(): String? =
        pendingPackage ?: activeTargetPackage

    private fun pastHideGrace(): Boolean =
        overlayShownAt == 0L ||
            SystemClock.uptimeMillis() - overlayShownAt > HIDE_GRACE_MS

    private fun isKeyboardPackage(pkg: String): Boolean {
        if (pkg in inputMethodPackages) return true

        // Covers an IME change before the cached package list is refreshed.
        return runCatching {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.enabledInputMethodList.any { it.packageName == pkg }
        }.getOrDefault(false)
    }

    private fun isIgnoredNonExitPackage(pkg: String): Boolean =
        pkg == SYSTEM_UI ||
            pkg == ANDROID ||
            pkg == homePackage ||
            pkg == packageName

    private fun matchesTargetFilter(pkg: String): Boolean {
        val filter = targetFilter()
        return filter.isBlank() ||
            pkg.contains(filter, ignoreCase = true) ||
            pkg.startsWith(filter, ignoreCase = true)
    }

    /**
     * Handles app exits before SystemUI and launcher packages are filtered out.
     * This intentionally does not apply the 1-second navigation grace period:
     * leaving the app is an immediate hide condition.
     */
    private fun handleExitSignals(event: AccessibilityEvent, eventPackage: String?) {
        val target = trackedTargetPackage() ?: return
        if (!hideOnAppExit()) return

        val isWindowEvent =
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (eventPackage == homePackage && homePackage != null) {
                log { "HIDE reason=HOME_EXIT from=$target" }
                stopTriggeredOverlay("HOME_EXIT")
                return
            }

            if (eventPackage == SYSTEM_UI && isRecentsWindow(event)) {
                log { "HIDE reason=RECENTS_EXIT class=${event.className}" }
                stopTriggeredOverlay("RECENTS_EXIT")
                return
            }

            // A different real application becoming the foreground window means
            // the target app has been exited or replaced.
            if (eventPackage != null &&
                eventPackage != target &&
                eventPackage != packageName &&
                eventPackage != SYSTEM_UI &&
                eventPackage != ANDROID &&
                eventPackage != homePackage &&
                !isKeyboardPackage(eventPackage)
            ) {
                log {
                    "HIDE reason=APP_EXIT from=$target to=$eventPackage " +
                        "class=${event.className}"
                }
                stopTriggeredOverlay("APP_EXIT")
                return
            }
        }

        if (!isWindowEvent) return

        val root = rootInActiveWindow ?: return
        val rootPackage: String?
        val rootClass: String
        try {
            rootPackage = root.packageName?.toString()
            rootClass = root.className?.toString().orEmpty()
        } finally {
            root.recycle()
        }

        if (rootPackage.isNullOrBlank() ||
            rootPackage == target ||
            rootPackage == packageName ||
            rootPackage == ANDROID ||
            isKeyboardPackage(rootPackage)
        ) {
            return
        }

        if (rootPackage == homePackage && homePackage != null) {
            log { "HIDE reason=HOME_EXIT root=$rootPackage" }
            stopTriggeredOverlay("HOME_EXIT")
            return
        }

        if (rootPackage == SYSTEM_UI) {
            if (isRecentsWindow(event) || isRecentsClass(rootClass)) {
                log {
                    "HIDE reason=RECENTS_EXIT root=$rootPackage " +
                        "class=${event.className} rootClass=$rootClass"
                }
                stopTriggeredOverlay("RECENTS_EXIT")
            }
            // Do not mistake the notification shade, volume UI or transient
            // SystemUI surfaces for leaving the target application.
            return
        }

        log { "HIDE reason=ROOT_PKG_EXIT from=$target to=$rootPackage" }
        stopTriggeredOverlay("ROOT_PKG_EXIT")
    }

    private fun isRecentsWindow(event: AccessibilityEvent): Boolean {
        val eventClass = event.className?.toString().orEmpty()
        val lower = eventClass.lowercase(Locale.ROOT)

        if (lower.contains("notificationshade") ||
            lower.contains("notification_shade") ||
            lower.contains("volume") ||
            lower.contains("toast")
        ) {
            return false
        }

        return event.isFullScreen || isRecentsClass(eventClass)
    }

    private fun isRecentsClass(className: String): Boolean {
        val lower = className.lowercase(Locale.ROOT)
        return lower.contains("recents") ||
            lower.contains("launcher") ||
            lower.contains("overview") ||
            lower.contains("taskstack")
    }

    private fun handleClick(
        event: AccessibilityEvent,
        pkg: String,
        needle: String
    ) {
        lastInteractionAt = SystemClock.uptimeMillis()

        val labels = collectEventLabels(event)
        val isTrigger = labels.any { labelMatches(it, needle) }
        log { "CLICK pkg=$pkg labels=$labels trigger=$isTrigger" }

        val owner = ownerPackage()
        if (isTrigger) {
            if (owner == null || (activeTargetPackage == null && OverlayService.isRunning)) {
                scheduleShow(pkg)
            } else if (owner == pkg) {
                lastContentMatchAt = SystemClock.uptimeMillis()
                log { "CONTENT_MATCH source=CLICK pkg=$pkg" }
            }
            return
        }

        if (owner == pkg &&
            hideOnNavigation() &&
            pastHideGrace() &&
            isBoundedInteractiveClick(event)
        ) {
            stopTriggeredOverlay("NON_TRIGGER_CLICK")
        }
    }

    private fun handleSelection(
        event: AccessibilityEvent,
        pkg: String,
        needle: String
    ) {
        val labels = collectEventLabels(event)
        val trigger = labels.any { labelMatches(it, needle) }

        val source = event.source
        val selected = try {
            source != null &&
                (source.isSelected || source.isChecked || source.isFocused)
        } finally {
            source?.recycle()
        }

        log {
            "SELECTED pkg=$pkg labels=$labels " +
                "selected=$selected trigger=$trigger"
        }

        // TYPE_VIEW_SELECTED itself is explicit evidence of selection. WebViews can
        // emit it before the source node's selected property is updated.
        if (trigger) {
            lastContentMatchAt = SystemClock.uptimeMillis()
            if (ownerPackage() == null ||
                (activeTargetPackage == null && OverlayService.isRunning)
            ) {
                scheduleShow(pkg)
            } else if (ownerPackage() == pkg) {
                log { "CONTENT_MATCH source=SELECTED pkg=$pkg" }
            }
        } else if (ownerPackage() == pkg &&
            selected &&
            hideOnNavigation() &&
            pastHideGrace()
        ) {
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
        val metrics = resources.displayMetrics
        val screenWidth = metrics.widthPixels.coerceAtLeast(1)
        val screenHeight = metrics.heightPixels.coerceAtLeast(1)

        var node = event.source ?: return false
        var depth = 0

        try {
            while (depth <= 2) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)

                val bounded = !bounds.isEmpty &&
                    bounds.width() < screenWidth * 0.90f &&
                    bounds.height() < screenHeight * 0.90f

                val className =
                    node.className?.toString()?.lowercase(Locale.ROOT).orEmpty()

                val interactive =
                    node.isClickable ||
                        node.isCheckable ||
                        node.isSelected ||
                        node.isFocusable ||
                        className.contains("button") ||
                        className.contains("tab") ||
                        className.contains("spinner") ||
                        className.contains("menu")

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
        // Obtain the root first so an app transition resets the throttle. This makes
        // the first selection in a newly opened app eligible for an immediate scan.
        val root = rootInActiveWindow ?: return
        val rootPackage = try {
            root.packageName?.toString()
        } catch (_: Exception) {
            null
        }

        if (rootPackage == pkg && lastObservedRootPackage != pkg) {
            // Entering/resuming the target app is itself fresh evidence that its
            // currently visible tab should be evaluated, even without a new tap.
            lastInteractionAt = SystemClock.uptimeMillis()
            lastScanAt = 0L
            scheduleResumeFollowUpScan(pkg, needle)
            log { "SCAN root-entered pkg=$pkg; interaction and throttle reset" }
        }
        lastObservedRootPackage = rootPackage

        val now = SystemClock.uptimeMillis()
        if (now - lastScanAt < SCAN_INTERVAL_MS) {
            root.recycle()
            scheduleTrailingScan(pkg, needle)
            return
        }

        lastScanAt = now

        val state = try {
            if (rootPackage == pkg) {
                scanWindow(root, needle)
            } else {
                WindowState()
            }
        } finally {
            root.recycle()
        }

        if (state.nodeCount == 0) return

        val owner = ownerPackage()
        if (owner == null) {
            val recentInteraction =
                now - lastInteractionAt <= RECENT_INTERACTION_MS

            val showMatch =
                state.triggerSelected ||
                    state.triggerHeading ||
                    (
                        recentInteraction &&
                            state.triggerPresent &&
                            !state.otherSelected &&
                            !state.otherHeading
                        )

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

        // Unknown/empty trees are not treated as navigation. Only positive evidence
        // of a different selected tab or page heading hides the overlay.
        if (state.triggerSelected || state.triggerHeading) return

        if (state.otherSelected) {
            stopTriggeredOverlay("WEB_OTHER_TAB_SELECTED")
        } else if (state.otherHeading) {
            stopTriggeredOverlay("WEB_HEADING_CHANGED")
        }
    }

    private fun scheduleTrailingScan(pkg: String, needle: String) {
        if (pendingPackage != null || trailingScan != null) return

        val job = Runnable {
            trailingScan = null
            if (pendingPackage == null &&
                autoTriggerEnabled() &&
                matchesTargetFilter(pkg)
            ) {
                scanActiveWindowThrottled(pkg, needle)
            }
        }

        trailingScan = job
        handler.postDelayed(job, TRAILING_SCAN_DELAY_MS)
    }

    /**
     * One delayed second look for WebViews that publish selected/heading metadata
     * shortly after the foreground window transition. It does not change the
     * normal scanner cadence or tree-walk limits.
     */
    private fun scheduleResumeFollowUpScan(pkg: String, needle: String) {
        if (resumeFollowUpScan != null) return

        val job = Runnable {
            resumeFollowUpScan = null
            if (pendingPackage == null &&
                autoTriggerEnabled() &&
                matchesTargetFilter(pkg)
            ) {
                scanActiveWindowThrottled(pkg, needle)
            }
        }

        resumeFollowUpScan = job
        handler.postDelayed(job, 200L)
    }

    private fun scanWindow(
        root: AccessibilityNodeInfo,
        needle: String
    ): WindowState {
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

        val topProminent =
            !bounds.isEmpty &&
                bounds.top >= 0 &&
                bounds.top < screenHeight * 0.30f &&
                bounds.height() < screenHeight * 0.22f

        val className = node.className?.toString().orEmpty()
        val textNode =
            className.contains("TextView", ignoreCase = true) ||
                className.contains("text", ignoreCase = true) ||
                (Build.VERSION.SDK_INT >= 28 && node.isHeading)

        if (topProminent && textNode && !insideNav) {
            if (triggerLabel) {
                out.triggerHeading = true
            } else if (labels.any { it.length in 2..100 }) {
                out.otherHeading = true
            }
        }

        // During a show scan, the target heading/selected tab is sufficient.
        // Stop descending immediately instead of traversing the rest of a WebView tree.
        if (earlyExit &&
            (out.triggerHeading || out.triggerSelected) &&
            !out.otherSelected &&
            !out.otherHeading
        ) {
            return
        }

        val childInsideNav = insideNav || isNavigationContainer(node)

        for (i in 0 until minOf(node.childCount, 100)) {
            if (budget[0] <= 0 ||
                SystemClock.uptimeMillis() - scanStartMs > MAX_SCAN_WALL_TIME_MS
            ) {
                break
            }

            if (earlyExit &&
                (out.triggerHeading || out.triggerSelected) &&
                !out.otherSelected &&
                !out.otherHeading
            ) {
                break
            }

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

    /**
     * Navigation ancestry is propagated from parent to child. No node.parent
     * IPC calls are made while walking the tree.
     */
    private fun isNavigationContainer(node: AccessibilityNodeInfo): Boolean {
        val className =
            node.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
        val viewId =
            node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()

        return className.contains("navigation") ||
            className.contains("tablayout") ||
            className.contains("tabbar") ||
            className.contains("bottomnavigation") ||
            className.contains("segmented") ||
            viewId.contains("navigation") ||
            viewId.contains("tabbar") ||
            viewId.contains("bottom_nav")
    }

    private fun scheduleShow(pkg: String) {
        if (activeTargetPackage == pkg || pendingPackage == pkg) return

        // A running OverlayService with no active accessibility owner is stale/manual
        // state, not a reason to discard a fresh explicit target selection.
        if (OverlayService.isRunning && activeTargetPackage != null) return

        cancelPendingShow()

        val delay = prefs.getInt(
            OverlayPrefs.KEY_APPEAR_DELAY_MS,
            OverlayPrefs.DEFAULT_APPEAR_DELAY_MS
        ).coerceIn(0, OverlayPrefs.MAX_APPEAR_DELAY_MS)

        log { "SHOW scheduled pkg=$pkg delay=${delay}ms" }

        if (delay <= 20) {
            // Do not enqueue a near-immediate show behind a busy main-looper queue.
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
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
        resumeFollowUpScan?.let(handler::removeCallbacks)

        pendingShow = null
        pendingPackage = null
        trailingScan = null
        resumeFollowUpScan = null
    }

    private fun stopTriggeredOverlay(reason: String) {
        cancelPendingShow()

        activeTargetPackage = null
        overlayShownAt = 0L
        OverlayService.triggeredBy = null
        lastObservedRootPackage = null
        lastScanAt = 0L
        lastInteractionAt = 0L

        log { "HIDE reason=$reason" }
        stopService(Intent(this, OverlayService::class.java))
    }
}
