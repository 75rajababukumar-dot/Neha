package com.rajababu.neha

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.graphics.drawable.GradientDrawable
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * A small always-on-top window with the 3D Neha that stays visible over other apps.
 *  - drag to move, tap to talk, long-press to open the full app
 *  - "walk / run / jump" literally move the window around the screen
 * It is shown whenever the full app is not on screen (and "Display over other apps" is granted).
 */
object OverlayManager : UiSink {
    private val main = Handler(Looper.getMainLooper())

    private var app: Context? = null
    private var wm: WindowManager? = null
    private var root: TouchLayout? = null
    private var web: WebView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var pageReady = false
    private var shown = false
    private var sessionActive = false

    private var posX = -1
    private var posY = -1

    private var micOn = false
    private var micDot: TextView? = null
    private var menu: View? = null
    private val menuHider = Runnable { hideMenu() }

    private var walking = false
    private var walkAnim: ValueAnimator? = null
    private var hopAnim: ValueAnimator? = null

    // ------------------------------------------------------------------ visibility

    fun attach(ctx: Context) {
        if (app == null) app = ctx.applicationContext
    }

    fun setSession(active: Boolean) {
        sessionActive = active
        sync()
    }

    fun sync(ctx: Context? = null) {
        if (ctx != null && app == null) app = ctx.applicationContext
        main.post {
            val c = app ?: return@post
            val wanted = !NehaCore.appVisible() &&
                Settings.canDrawOverlays(c) &&
                (Prefs.load(c).overlayEnabled || sessionActive)
            if (wanted) show(c) else hide()
        }
    }

    private fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()

    private fun show(c: Context) {
        if (shown) return
        try {
            val manager = c.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm = manager
            val dm = c.resources.displayMetrics
            val w = dp(c, Prefs.load(c).overlaySize.coerceIn(90, 260))
            val h = (w * 1.45f).toInt()

            val webView = WebView(c)
            webView.setBackgroundColor(Color.TRANSPARENT)
            webView.isVerticalScrollBarEnabled = false
            webView.isHorizontalScrollBarEnabled = false
            WebAssets.setup(webView, c) {
                pageReady = true
                NehaCore.onPageReady(this)
            }

            val layout = TouchLayout(c)
            layout.addView(webView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

            val params = WindowManager.LayoutParams(
                w, h,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT,
            )
            params.gravity = Gravity.TOP or Gravity.START
            params.x = if (posX >= 0) posX else dm.widthPixels - w - dp(c, 6)
            params.y = if (posY >= 0) posY else (dm.heightPixels * 0.52f).toInt()

            layout.onTap = { toggleMenu() }
            layout.onLong = {
                try {
                    c.startActivity(
                        Intent(c, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    )
                } catch (_: Exception) {
                }
            }
            layout.onDragStart = { stopWalk(); hideMenu() }
            layout.onDrag = { dx, dy ->
                val p = lp
                if (p != null) {
                    p.x = (p.x + dx).coerceIn(0, max(0, dm.widthPixels - p.width))
                    p.y = (p.y + dy).coerceIn(0, max(0, dm.heightPixels - p.height))
                    posX = p.x
                    posY = p.y
                    push()
                }
            }

            val dot = TextView(c).apply {
                text = "🎤 सुन रही हूँ"
                setTextColor(Color.WHITE)
                textSize = 11f
                setPadding(dp(c, 8), dp(c, 3), dp(c, 8), dp(c, 3))
                background = GradientDrawable().apply { cornerRadius = dp(c, 12).toFloat(); setColor(0xEEFF2D55.toInt()) }
                visibility = if (micOn) View.VISIBLE else View.GONE
            }
            layout.addView(dot, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
            micDot = dot

            layout.alpha = 0f
            layout.scaleX = 0.3f
            layout.scaleY = 0.3f
            manager.addView(layout, params)
            layout.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(380).setInterpolator(OvershootInterpolator(1.2f)).start()

            root = layout
            web = webView
            lp = params
            shown = true
            pageReady = false
            NehaCore.addSink(this)
            scheduleAuto()
            webView.loadUrl(WebAssets.pageUrl(true))
        } catch (e: Exception) {
            android.util.Log.e("NehaOverlay", "show failed", e)
            hide()
        }
    }

    private fun hide() {
        if (!shown && root == null) return
        main.removeCallbacks(autoRun)
        stopWalk()
        hideMenu()
        micDot = null
        hopAnim?.cancel()
        NehaCore.removeSink(this)
        try {
            root?.let { wm?.removeView(it) }
        } catch (_: Exception) {
        }
        try {
            web?.destroy()
        } catch (_: Exception) {
        }
        root = null
        web = null
        lp = null
        shown = false
        pageReady = false
    }

    private fun push() {
        val r = root ?: return
        val p = lp ?: return
        try {
            wm?.updateViewLayout(r, p)
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------ UiSink

    override fun js(code: String) {
        val w = web ?: return
        if (!pageReady) return
        w.post { try { w.evaluateJavascript(code, null) } catch (_: Throwable) {} }
    }

    override fun micActive(on: Boolean) {
        micOn = on
        main.post {
            micDot?.visibility = if (on) View.VISIBLE else View.GONE
            if (menu != null) hideMenu()
        }
    }

    // ------------------------------------------------------------------ tap menu

    private fun toggleMenu() {
        if (menu != null) hideMenu() else showMenu()
    }

    private fun showMenu() {
        val c = app ?: return
        val p = lp ?: return
        val manager = wm ?: return
        hideMenu()
        stopWalk()
        val box = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(c, 8), dp(c, 8), dp(c, 8), dp(c, 8))
            background = GradientDrawable().apply { cornerRadius = dp(c, 16).toFloat(); setColor(0xF2201436.toInt()); setStroke(dp(c, 1), 0x55FFFFFF) }
        }
        fun btn(label: String, color: Int, onClick: () -> Unit) {
            val t = TextView(c).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 15f
                gravity = Gravity.CENTER
                setPadding(dp(c, 12), dp(c, 11), dp(c, 12), dp(c, 11))
                background = GradientDrawable().apply { cornerRadius = dp(c, 12).toFloat(); setColor(color) }
                setOnClickListener {
                    hideMenu()
                    try { onClick() } catch (e: Throwable) { android.util.Log.e("NehaOverlay", "menu action", e) }
                }
            }
            val lpb = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lpb.topMargin = dp(c, 4)
            box.addView(t, lpb)
        }
        if (micOn) btn("⏹ सुनना रोको", 0xFFFF2D55.toInt()) { NehaCore.endSession() }
        else btn("🎤 बोलिए", 0xFF2F7BFF.toInt()) { NehaCore.begin() }
        btn("✖ बंद करो", 0xFF5A2A3A.toInt()) {
            val st = Prefs.load(c)
            st.overlayEnabled = false
            Prefs.save(c, st)
            NehaCore.endSession()
            hide()
        }
        btn("रद्द", 0xFF3A3552.toInt()) { }

        val dm = c.resources.displayMetrics
        val mw = dp(c, 170)
        val mh = dp(c, 4 * 46 + 16)
        val mp = WindowManager.LayoutParams(
            mw, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        )
        mp.gravity = Gravity.TOP or Gravity.START
        mp.x = (p.x + p.width / 2 - mw / 2).coerceIn(0, max(0, dm.widthPixels - mw))
        val below = p.y + p.height + dp(c, 4)
        mp.y = if (below + mh <= dm.heightPixels) below else max(0, p.y - mh - dp(c, 4))
        try {
            manager.addView(box, mp)
            menu = box
            main.postDelayed(menuHider, 7000)
        } catch (e: Exception) {
            android.util.Log.e("NehaOverlay", "menu failed", e)
        }
    }

    private fun hideMenu() {
        main.removeCallbacks(menuHider)
        val m = menu ?: return
        menu = null
        try { wm?.removeView(m) } catch (_: Exception) {}
    }

    // ------------------------------------------------------------------ movement

    fun action(a: String) {
        main.post {
            if (!shown) return@post
            when (a) {
                "walk" -> startWalk(false)
                "run" -> startWalk(true)
                "stop" -> stopWalk()
                "come_back" -> goHome()
                "jump" -> hop()
                "sit" -> { stopWalk(); js("NehaUI.action('sit')") }
                "stand" -> js("NehaUI.action('stand')")
                "go_house" -> perch(left = true, bottom = true)
            }
        }
    }

    private fun screenW(): Int = app?.resources?.displayMetrics?.widthPixels ?: 0
    private fun screenH(): Int = app?.resources?.displayMetrics?.heightPixels ?: 0

    private fun startWalk(run: Boolean, legs: Int = 5) {
        stopWalk()
        hideMenu()
        walking = true
        nextLeg(run, legs)
    }

    private fun nextLeg(run: Boolean, left: Int) {
        val p = lp
        val c = app
        if (!walking || left <= 0 || p == null || c == null || !shown) {
            finishWalk()
            return
        }
        val maxX = max(0, screenW() - p.width)
        val maxY = max(0, screenH() - p.height)
        val tx = Random.nextInt(0, maxX + 1)
        val ty = Random.nextInt((maxY * 0.12f).toInt(), maxY + 1)
        val sx = p.x
        val sy = p.y
        val dist = hypot((tx - sx).toDouble(), (ty - sy).toDouble()).toFloat()
        val speed = dp(c, if (run) 430 else 190).toFloat() // px per second
        val dur = (dist / speed * 1000f).toLong().coerceIn(600L, 7000L)
        val dir = if (tx >= sx) 1 else -1
        js("NehaUI.setWalk($dir, ${if (run) 1.8 else 1.0})")
        val anim = ValueAnimator.ofFloat(0f, 1f)
        anim.duration = dur
        anim.interpolator = LinearInterpolator()
        anim.addUpdateListener {
            val f = it.animatedFraction
            p.x = (sx + (tx - sx) * f).toInt()
            p.y = (sy + (ty - sy) * f).toInt()
            posX = p.x
            posY = p.y
            push()
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(animation: Animator) {
                cancelled = true
            }

            override fun onAnimationEnd(animation: Animator) {
                if (!cancelled && walking) nextLeg(run, left - 1) else if (!walking) finishWalk()
            }
        })
        walkAnim = anim
        anim.start()
    }

    private fun finishWalk() {
        walking = false
        walkAnim = null
        js("NehaUI.setWalk(0, 0)")
    }

    private fun stopWalk() {
        walking = false
        walkAnim?.cancel()
        walkAnim = null
        js("NehaUI.setWalk(0, 0)")
    }

    // ------------------------------------------------------------------ her own mind

    private val autoRun = Runnable { autoStep() }
    private var standRun: Runnable? = null

    private fun scheduleAuto() {
        main.removeCallbacks(autoRun)
        main.postDelayed(autoRun, 6000L + Random.nextLong(8000L))
    }

    /** Every few seconds, when nobody is talking to her, she decides by herself what to do. */
    private fun autoStep() {
        if (!shown) return
        val c = app
        val busy = c == null || sessionActive || walking || menu != null || (hopAnim?.isRunning == true) || root?.isTouched() == true
        if (!busy) {
            standRun?.let { main.removeCallbacks(it) }
            standRun = null
            js("NehaUI.action('stand')")
            val r = Random.nextFloat()
            when {
                r < 0.38f -> startWalk(false, 1)
                r < 0.62f -> perch(left = Random.nextBoolean(), bottom = Random.nextFloat() < 0.7f)
                r < 0.74f -> hop()
                r < 0.84f -> js("NehaUI.action('dance')")
                r < 0.90f -> js("NehaUI.action('spin')")
                else -> {}
            }
        }
        scheduleAuto()
    }

    /** Walks to a screen edge (bottom = on top of the navigation bar, else the top edge) and sits there for a while. */
    private fun perch(left: Boolean, bottom: Boolean) {
        val p = lp ?: return
        val maxX = max(0, screenW() - p.width)
        val maxY = max(0, screenH() - p.height)
        val tx = if (left) (maxX * 0.02f).toInt() else (maxX * 0.98f).toInt()
        val ty = if (bottom) (maxY * 0.985f).toInt() else (maxY * 0.04f).toInt()
        walkTo(tx, ty, false) {
            js("NehaUI.action('sit')")
            val r = Runnable { js("NehaUI.action('stand')") }
            standRun = r
            main.postDelayed(r, 9000L + Random.nextLong(9000L))
        }
    }

    private fun walkTo(tx: Int, ty: Int, run: Boolean, after: (() -> Unit)?) {
        val p = lp ?: return
        val c = app ?: return
        stopWalk()
        hideMenu()
        walking = true
        val sx = p.x
        val sy = p.y
        val dist = hypot((tx - sx).toDouble(), (ty - sy).toDouble()).toFloat()
        val speed = dp(c, if (run) 430 else 170).toFloat()
        val dur = (dist / speed * 1000f).toLong().coerceIn(700L, 9000L)
        js("NehaUI.setWalk(${if (tx >= sx) 1 else -1}, ${if (run) 1.8 else 1.0})")
        val anim = ValueAnimator.ofFloat(0f, 1f)
        anim.duration = dur
        anim.interpolator = LinearInterpolator()
        anim.addUpdateListener {
            val f = it.animatedFraction
            p.x = (sx + (tx - sx) * f).toInt()
            p.y = (sy + (ty - sy) * f).toInt()
            posX = p.x
            posY = p.y
            push()
        }
        anim.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(animation: Animator) {
                cancelled = true
            }

            override fun onAnimationEnd(animation: Animator) {
                if (cancelled) return
                walking = false
                walkAnim = null
                js("NehaUI.setWalk(0, 0)")
                after?.invoke()
            }
        })
        walkAnim = anim
        anim.start()
    }

    private fun goHome() {
        val p = lp ?: return
        val c = app ?: return
        stopWalk()
        val tx = screenW() - p.width - dp(c, 6)
        val ty = (screenH() * 0.52f).toInt()
        val sx = p.x
        val sy = p.y
        js("NehaUI.setWalk(${if (tx >= sx) 1 else -1}, 1.4)")
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1100
            addUpdateListener {
                val f = it.animatedFraction
                p.x = (sx + (tx - sx) * f).toInt()
                p.y = (sy + (ty - sy) * f).toInt()
                posX = p.x
                posY = p.y
                push()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    js("NehaUI.setWalk(0, 0)")
                }
            })
            start()
        }
    }

    private fun hop() {
        val p = lp ?: return
        val c = app ?: return
        hopAnim?.cancel()
        val baseY = p.y
        val height = dp(c, 70)
        hopAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1200
            addUpdateListener {
                // two hops
                val f = it.animatedFraction
                val h = abs(kotlin.math.sin(f * Math.PI * 2)).toFloat() * height
                p.y = max(0, baseY - h.toInt())
                push()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    p.y = baseY
                    push()
                }
            })
            start()
        }
    }

    // ------------------------------------------------------------------ touch handling

    private class TouchLayout(c: Context) : FrameLayout(c) {
        var onTap: () -> Unit = {}
        var onLong: () -> Unit = {}
        var onDragStart: () -> Unit = {}
        var onDrag: (Int, Int) -> Unit = { _, _ -> }

        private val slop = ViewConfiguration.get(c).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private var downT = 0L
        private var dragging = false
        private var touching = false

        fun isTouched() = touching

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = true

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    lastX = e.rawX
                    lastY = e.rawY
                    downT = e.eventTime
                    dragging = false
                    touching = true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging && hypot(e.rawX - downX, e.rawY - downY) > slop * 1.5f) {
                        dragging = true
                        onDragStart()
                    }
                    if (dragging) {
                        onDrag((e.rawX - lastX).toInt(), (e.rawY - lastY).toInt())
                        lastX = e.rawX
                        lastY = e.rawY
                    }
                }
                MotionEvent.ACTION_CANCEL -> touching = false
                MotionEvent.ACTION_UP -> {
                    touching = false
                    if (!dragging) {
                        if (e.eventTime - downT > 650) onLong() else onTap()
                        performClick()
                    }
                }
            }
            return true
        }

        override fun performClick(): Boolean = super.performClick()
    }
}
