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
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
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
    private lateinit var micBtn: ImageButton
    private lateinit var status: TextView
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
    }

    override fun onResume() {
        super.onResume()
        ensureService()
        status.text = defaultStatus()
    }

    override fun onStop() {
        NehaCore.removeSink(this)
        NehaCore.activityStopped()
        super.onStop()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        NehaCore.removeSink(this)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ UiSink (the doll lives only in the floating window)

    override fun js(code: String) {}

    override fun micActive(on: Boolean) {
        runOnUiThread {
            (micBtn.background as? GradientDrawable)?.setColor(if (on) 0xFFFF2D55.toInt() else 0x33FFFFFF)
            micBtn.setColorFilter(Color.WHITE)
            micBtn.animate().scaleX(if (on) 1.18f else 1f).scaleY(if (on) 1.18f else 1f).setDuration(200).start()
            status.text = if (on) "सुन रही हूँ…" else defaultStatus()
        }
    }

    // ------------------------------------------------------------------ UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun defaultStatus(): String =
        if (Settings.canDrawOverlays(this)) "ऐप से बाहर जाइए, Neha होम स्क्रीन पर और दूसरे ऐप्स के ऊपर दिखेगी।"
        else "Neha को दूसरे ऐप्स के ऊपर दिखाने के लिए नीचे की अनुमति दीजिए।"

    private fun pill(label: String, color: Int, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 16f
        gravity = Gravity.CENTER
        setPadding(dp(18), dp(14), dp(18), dp(14))
        background = GradientDrawable().apply { cornerRadius = dp(28).toFloat(); setColor(color) }
        setOnClickListener { onClick() }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(0xFF0B0620.toInt())
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val logo = ImageView(this).apply { setImageResource(R.mipmap.ic_launcher) }
        root.addView(logo, LinearLayout.LayoutParams(dp(110), dp(110)).apply { topMargin = dp(40) })
        root.addView(TextView(this).apply {
            text = "Neha"
            setTextColor(Color.WHITE)
            textSize = 30f
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(12) })
        status = TextView(this).apply {
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            text = defaultStatus()
        }
        root.addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        micBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_mic)
            setColorFilter(Color.WHITE)
            val pad = dp(20)
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x33FFFFFF); setStroke(dp(1), 0x66FFFFFF) }
            contentDescription = "Talk to Neha"
            setOnClickListener {
                if (NehaCore.state != NehaCore.State.IDLE) NehaCore.endSession()
                else {
                    // Go to the home screen so the doll appears there, then listen.
                    if (Settings.canDrawOverlays(this@MainActivity)) {
                        moveTaskToBack(true)
                        main.postDelayed({ NehaCore.begin() }, 500)
                    } else NehaCore.begin()
                }
            }
        }
        root.addView(micBtn, LinearLayout.LayoutParams(dp(96), dp(96)).apply { topMargin = dp(36) })

        root.addView(pill("दूसरे ऐप्स के ऊपर दिखाने की अनुमति", 0xFF2F7BFF.toInt()) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(40) })
        root.addView(pill("Neha को बाहर बुलाओ / छुपाओ", 0xFF8A3D9E.toInt()) {
            val st = Prefs.load(this)
            st.overlayEnabled = !st.overlayEnabled
            Prefs.save(this, st)
            Toast.makeText(this, if (st.overlayEnabled) "ऐप से बाहर जाने पर Neha दिखेगी" else "Neha छुपी रहेगी", Toast.LENGTH_SHORT).show()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        root.addView(pill("सेटिंग्स", 0xFF3A3552.toInt()) {
            startActivity(Intent(this, SettingsActivity::class.java))
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        setContentView(root)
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
