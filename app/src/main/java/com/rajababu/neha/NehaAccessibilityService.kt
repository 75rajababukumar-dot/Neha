package com.rajababu.neha

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Neha's hands: global actions (back/home/recents), tapping & scrolling, reading the screen,
 * and typing the saved PIN on the lock screen keypad.
 */
class NehaAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: NehaAccessibilityService? = null
            private set

        fun isEnabled(ctx: Context): Boolean {
            val expected = ComponentName(ctx, NehaAccessibilityService::class.java).flattenToString()
            val enabled = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                ?: return false
            return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
        }
    }

    private val main = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // We only act on demand, nothing to do per event.
    }

    override fun onInterrupt() {}

    // ------------------------------------------------------------------ global actions

    fun back() = performGlobalAction(GLOBAL_ACTION_BACK)
    fun home() = performGlobalAction(GLOBAL_ACTION_HOME)
    fun recents() = performGlobalAction(GLOBAL_ACTION_RECENTS)
    fun notifications() = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    fun quickSettings() = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)

    // ------------------------------------------------------------------ gestures

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 300, done: ((Boolean) -> Unit)? = null) {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs)).build()
        val ok = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                done?.invoke(true)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                done?.invoke(false)
            }
        }, null)
        if (!ok) done?.invoke(false)
    }

    fun swipeUp() {
        val dm = resources.displayMetrics
        swipe(dm.widthPixels / 2f, dm.heightPixels * 0.85f, dm.widthPixels / 2f, dm.heightPixels * 0.25f, 350)
    }

    private fun tap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 60)).build()
        dispatchGesture(g, null, null)
    }

    fun scroll(forward: Boolean): Boolean {
        val root = rootInActiveWindow
        val target = root?.let { findScrollable(it) }
        if (target != null) {
            val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            if (target.performAction(action)) return true
        }
        // Fallback: raw swipe. "forward" = reveal content further down = finger moves up.
        val dm = resources.displayMetrics
        val x = dm.widthPixels / 2f
        if (forward) swipe(x, dm.heightPixels * 0.72f, x, dm.heightPixels * 0.28f, 300)
        else swipe(x, dm.heightPixels * 0.28f, x, dm.heightPixels * 0.72f, 300)
        return true
    }

    private fun findScrollable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            findScrollable(c)?.let { return it }
        }
        return null
    }

    // ------------------------------------------------------------------ tree helpers

    private fun allRoots(): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        try {
            windows?.forEach { w -> w.root?.let { roots.add(it) } }
        } catch (_: Exception) {
        }
        if (roots.isEmpty()) rootInActiveWindow?.let { roots.add(it) }
        return roots
    }

    /** DFS; stop as soon as [visit] returns true. */
    private fun walk(node: AccessibilityNodeInfo, visit: (AccessibilityNodeInfo) -> Boolean): Boolean {
        if (visit(node)) return true
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            if (walk(c, visit)) return true
        }
        return false
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        while (n != null) {
            if (n.isClickable && n.isEnabled && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            n = n.parent
        }
        // Not clickable through the tree: tap its centre.
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() > 0 && r.height() > 0) {
            tap(r.exactCenterX(), r.exactCenterY())
            return true
        }
        return false
    }

    /** Taps the first visible element whose text or content-description contains any of [labels]. */
    fun clickByText(vararg labels: String): Boolean {
        for (root in allRoots()) {
            for (label in labels) {
                if (label.isBlank()) continue
                val hits = root.findAccessibilityNodeInfosByText(label)
                val node = hits?.firstOrNull { it.isVisibleToUser } ?: hits?.firstOrNull()
                if (node != null && clickNode(node)) return true
            }
        }
        return false
    }

    /** Types [text] into the focused editable field (or the first editable one on screen). */
    fun typeText(text: String): Boolean {
        for (root in allRoots()) {
            var target: AccessibilityNodeInfo? = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (target == null || !target.isEditable) {
                var found: AccessibilityNodeInfo? = null
                walk(root) { n ->
                    if (n.isEditable && n.isVisibleToUser) {
                        found = n
                        true
                    } else false
                }
                target = found
            }
            if (target != null) {
                target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                val args = android.os.Bundle()
                args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return true
            }
        }
        return false
    }

    /** Presses the keyboard's Search/Enter key in the focused field, or taps a visible Search button. */
    fun pressEnter(): Boolean {
        for (root in allRoots()) {
            val f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (f != null && android.os.Build.VERSION.SDK_INT >= 30 &&
                f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            ) return true
        }
        return clickByText("Search", "खोजें", "सर्च")
    }

    fun tapFraction(fx: Float, fy: Float) {
        val dm = resources.displayMetrics
        tap(dm.widthPixels * fx, dm.heightPixels * fy)
    }

    fun readScreenText(maxChars: Int = 3500): String {
        val sb = StringBuilder()
        val root = rootInActiveWindow ?: return ""
        walk(root) { n ->
            if (n.isVisibleToUser) {
                val t = n.text?.toString()?.trim().orEmpty()
                val d = n.contentDescription?.toString()?.trim().orEmpty()
                val piece = if (t.isNotEmpty()) t else d
                if (piece.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append(". ")
                    sb.append(piece)
                }
            }
            sb.length >= maxChars
        }
        return if (sb.length > maxChars) sb.substring(0, maxChars) else sb.toString()
    }

    // ------------------------------------------------------------------ unlock

    /**
     * Wake the screen, swipe the keyguard up, then press the PIN digits on the on-screen keypad.
     * [done] is called on the main thread with true if the digits were entered.
     */
    @Suppress("DEPRECATION")
    fun unlockWithPin(pin: String, done: (Boolean) -> Unit) {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        try {
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "neha:unlock",
            )
            wl.acquire(15_000)
        } catch (_: Exception) {
        }
        swipeUp()
        main.postDelayed({ attemptPin(pin, 0, done) }, 900)
    }

    private fun attemptPin(pin: String, attempt: Int, done: (Boolean) -> Unit) {
        val first = findDigit(pin[0])
        if (first == null) {
            if (attempt >= 9) {
                done(false)
                return
            }
            if (attempt == 3 || attempt == 6) swipeUp()
            main.postDelayed({ attemptPin(pin, attempt + 1, done) }, 500)
            return
        }
        typeDigits(pin, 0, done)
    }

    private fun typeDigits(pin: String, index: Int, done: (Boolean) -> Unit) {
        if (index >= pin.length) {
            // Most keypads accept the PIN by themselves; press Enter for the ones that don't.
            main.postDelayed({
                clickByText("Enter", "ENTER", "OK", "एंटर")
                done(true)
            }, 250)
            return
        }
        val node = findDigit(pin[index])
        if (node == null || !clickNode(node)) {
            done(false)
            return
        }
        main.postDelayed({ typeDigits(pin, index + 1, done) }, 230)
    }

    private fun findDigit(d: Char): AccessibilityNodeInfo? {
        val want = d.toString()
        var found: AccessibilityNodeInfo? = null
        for (root in allRoots()) {
            walk(root) { n ->
                val t = n.text?.toString()?.trim()?.lines()?.firstOrNull()?.trim()
                val c = n.contentDescription?.toString()?.trim()?.lines()?.firstOrNull()?.trim()
                if (t == want || c == want) {
                    found = n
                    true
                } else false
            }
            if (found != null) break
        }
        return found
    }
}
