package com.rajababu.neha

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Full-screen 3D Neha. All conversation logic lives in [NehaCore]; this screen only shows the
 * character (as a [UiSink]) and handles permissions. When the app leaves the screen the
 * floating [OverlayManager] window takes over.
 */
class MainActivity : AppCompatActivity(), UiSink {

    companion object {
        const val EXTRA_AUTO_LISTEN = "neha_auto_listen"
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var web: WebView
    private lateinit var micBtn: ImageButton
    private var pageReady = false
    private var pendingAutoListen = false

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        ensureService()
        if (pendingAutoListen && hasMic()) {
            pendingAutoListen = false
            NehaCore.begin()
        }
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        NehaCore.init(this)
        buildUi()
        requestAllPermissions()
        handleIntent(intent)
        main.postDelayed({ showLastCrash(); askOverlayPermissionOnce() }, 1200)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        NehaCore.activityStarted(this)
        NehaCore.addSink(this)
        web.onResume()
        if (pageReady) NehaCore.onPageReady(this)
    }

    override fun onResume() {
        super.onResume()
        ensureService()
        if (pageReady) NehaCore.pushConfig()
    }

    override fun onStop() {
        NehaCore.removeSink(this)
        web.onPause()
        NehaCore.activityStopped()
        super.onStop()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        NehaCore.removeSink(this)
        web.destroy()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ UiSink

    override fun js(code: String) {
        if (!pageReady) return
        web.post { try { web.evaluateJavascript(code, null) } catch (_: Throwable) {} }
    }

    override fun keepScreenOn(on: Boolean) {
        runOnUiThread { web.keepScreenOn = on }
    }

    override fun micActive(on: Boolean) {
        runOnUiThread { (micBtn.background as? GradientDrawable)?.setColor(if (on) 0xFFFF2D55.toInt() else 0x33FFFFFF)
            micBtn.setColorFilter(Color.WHITE)
            if (on) micBtn.animate().scaleX(1.18f).scaleY(1.18f).setDuration(200).start()
            else micBtn.animate().scaleX(1f).scaleY(1f).setDuration(200).start()
        }
    }

    // ------------------------------------------------------------------ UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun glassButton(icon: Int, size: Int): ImageButton = ImageButton(this).apply {
        setImageResource(icon)
        setColorFilter(Color.WHITE)
        val pad = dp(size / 4)
        setPadding(pad, pad, pad, pad)
        scaleType = ImageView.ScaleType.FIT_CENTER
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x33FFFFFF)
            setStroke(dp(1), 0x66FFFFFF)
        }
        elevation = dp(6).toFloat()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildUi() {
        val root = FrameLayout(this)
        root.setBackgroundColor(0xFF05030D.toInt())

        web = WebView(this)
        web.setBackgroundColor(0xFF05030D.toInt())
        WebAssets.setup(web, this) {
            pageReady = true
            NehaCore.onPageReady(this)
        }
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val settingsBtn = glassButton(R.drawable.ic_settings, 48)
        settingsBtn.contentDescription = "Settings"
        settingsBtn.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        val sLp = FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END)
        sLp.marginEnd = dp(16)
        root.addView(settingsBtn, sLp)

        micBtn = glassButton(R.drawable.ic_mic, 68)
        micBtn.contentDescription = "Talk to Neha"
        micBtn.setOnClickListener { NehaCore.toggle() }
        val mLp = FrameLayout.LayoutParams(dp(68), dp(68), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        root.addView(micBtn, mLp)

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            sLp.topMargin = bars.top + dp(12)
            mLp.bottomMargin = bars.bottom + dp(20)
            settingsBtn.layoutParams = sLp
            micBtn.layoutParams = mLp
            insets
        }

        setContentView(root)
        web.loadUrl(WebAssets.pageUrl(false))
    }

    // ------------------------------------------------------------------ permissions

    private fun has(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
    private fun hasMic() = has(Manifest.permission.RECORD_AUDIO)

    private fun requestAllPermissions() {
        val wanted = ArrayList<String>()
        wanted += Manifest.permission.RECORD_AUDIO
        wanted += Manifest.permission.CAMERA
        wanted += Manifest.permission.CALL_PHONE
        wanted += Manifest.permission.READ_CONTACTS
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        val missing = wanted.filter { !has(it) }
        if (missing.isEmpty()) ensureService() else permLauncher.launch(missing.toTypedArray())
    }

    /** The service keeps the process (and the floating Neha) alive; it needs the mic permission first. */
    private fun ensureService() {
        if (hasMic() && !WakeWordService.running) WakeWordService.start(this)
    }

    private fun showLastCrash() {
        val f = java.io.File(filesDir, "last_crash.txt")
        if (!f.exists() || isFinishing) return
        val txt = try { f.readText().take(3500) } catch (_: Exception) { return }
        f.delete()
        val tv = android.widget.TextView(this).apply { text = txt; textSize = 10f; setTextIsSelectable(true); setPadding(32, 16, 32, 16) }
        AlertDialog.Builder(this)
            .setTitle("पिछली बार ऐप क्रैश हुआ था")
            .setView(android.widget.ScrollView(this).apply { addView(tv) })
            .setPositiveButton("कॉपी करें") { _, _ ->
                (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                    .setPrimaryClip(android.content.ClipData.newPlainText("crash", txt))
            }
            .setNegativeButton("बंद", null)
            .show()
    }

    private fun askOverlayPermissionOnce() {
        if (isFinishing || Settings.canDrawOverlays(this)) return
        val sp = getSharedPreferences("neha_ui", MODE_PRIVATE)
        if (sp.getBoolean("asked_overlay", false)) return
        sp.edit().putBoolean("asked_overlay", true).apply()
        AlertDialog.Builder(this)
            .setTitle("Neha को बाहर भी दिखाएँ?")
            .setMessage("ऐप बंद करने या दूसरे ऐप (जैसे YouTube) में जाने पर भी छोटी Neha स्क्रीन पर दिखती रहे, इसके लिए \"Display over other apps\" की अनुमति चाहिए।")
            .setPositiveButton("अनुमति दें") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                } catch (_: Exception) {
                }
            }
            .setNegativeButton("अभी नहीं", null)
            .show()
    }

    private fun handleIntent(i: Intent?) {
        val auto = i?.getBooleanExtra(EXTRA_AUTO_LISTEN, false) == true ||
            i?.action == Intent.ACTION_ASSIST ||
            i?.action == "android.intent.action.VOICE_COMMAND"
        // Only sit on top of the lock screen when we were woken by voice / assistant.
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(auto)
            setTurnScreenOn(auto)
        }
        if (!auto) return
        if (!hasMic()) {
            pendingAutoListen = true
            requestAllPermissions()
        } else {
            main.postDelayed({ NehaCore.begin() }, 350)
        }
    }
}
