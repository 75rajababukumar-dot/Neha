package com.rajababu.neha

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.File
import java.io.FileOutputStream

/**
 * START_STICKY foreground service that keeps an offline Vosk keyword spotter running and
 * launches Neha when she hears "नेहा / Neha". The mic is released whenever the user pauses
 * listening from the notification or while MainActivity has an active conversation.
 */
class WakeWordService : Service() {

    companion object {
        const val ACTION_START = "com.rajababu.neha.action.START"
        const val ACTION_STOP = "com.rajababu.neha.action.STOP"
        const val ACTION_TOGGLE_PAUSE = "com.rajababu.neha.action.TOGGLE_PAUSE"
        const val ACTION_SESSION_START = "com.rajababu.neha.action.SESSION_START"
        const val ACTION_SESSION_END = "com.rajababu.neha.action.SESSION_END"

        private const val CHANNEL_WAKE = "neha_wake"
        private const val CHANNEL_ALERT = "neha_alert"
        private const val NOTIF_ID = 1001
        private const val ALERT_ID = 1002
        private const val MODEL_DIR = "model-hi"
        private const val TAG = "NehaWake"

        @Volatile
        var running = false
            private set

        fun start(ctx: Context) {
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, WakeWordService::class.java).setAction(ACTION_START))
            } catch (e: Exception) {
                Log.w(TAG, "cannot start service now: $e")
            }
        }

        fun stop(ctx: Context) {
            if (running) ctx.startService(Intent(ctx, WakeWordService::class.java).setAction(ACTION_STOP))
        }

        /** Tell the running service that a conversation started/ended so it frees/reclaims the mic. */
        fun notifySession(ctx: Context, active: Boolean) {
            if (!running) return
            ctx.startService(
                Intent(ctx, WakeWordService::class.java)
                    .setAction(if (active) ACTION_SESSION_START else ACTION_SESSION_END),
            )
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var model: Model? = null
    private var speech: SpeechService? = null
    private var loading = false
    private var userPaused = false
    private var sessionActive = false
    private var statusText = ""
    private var lastWake = 0L

    private val watchdog = Runnable {
        // MainActivity never reported back (crash / killed): take the mic back.
        sessionActive = false
        refresh()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_PAUSE -> userPaused = !userPaused
            ACTION_SESSION_START -> {
                sessionActive = true
                main.removeCallbacks(watchdog)
            }
            ACTION_SESSION_END -> {
                sessionActive = false
                main.removeCallbacks(watchdog)
            }
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        if (!promote()) {
            stopSelf()
            return START_NOT_STICKY
        }
        refresh()
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        main.removeCallbacksAndMessages(null)
        stopListening()
        try {
            model?.close()
        } catch (_: Exception) {
        }
        model = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------ listening control

    private fun refresh() {
        val shouldListen = !userPaused && !sessionActive
        statusText = when {
            userPaused -> "रुका हुआ है – फिर शुरू करने के लिए टैप करें"
            sessionActive -> "Neha बात कर रही है"
            else -> "\"नेहा\" बोलिए – मैं सुन रही हूँ"
        }
        if (shouldListen) startListening() else stopListening()
        promote()
    }

    private fun startListening() {
        if (speech != null || loading) return
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            statusText = "माइक्रोफोन की अनुमति चाहिए"
            return
        }
        loading = true
        Thread({
            val m = try {
                model ?: Model(prepareModel().absolutePath).also { model = it }
            } catch (e: Throwable) {
                Log.e(TAG, "model load failed", e)
                null
            }
            main.post {
                loading = false
                if (m == null) {
                    statusText = "वेक-वर्ड मॉडल नहीं मिला (scripts/fetch-assets.sh चलाएँ)"
                    promote()
                    return@post
                }
                if (userPaused || sessionActive || speech != null) return@post
                try {
                    val rec = Recognizer(m, 16000.0f, "[\"नेहा\", \"neha\", \"[unk]\"]")
                    val ss = SpeechService(rec, 16000.0f)
                    ss.startListening(listener)
                    speech = ss
                } catch (e: Throwable) {
                    Log.e(TAG, "speech start failed", e)
                    statusText = "माइक शुरू नहीं हो पाया"
                    promote()
                }
            }
        }, "neha-vosk-load").start()
    }

    private fun stopListening() {
        try {
            speech?.shutdown()
        } catch (_: Exception) {
        }
        speech = null
    }

    private val listener = object : RecognitionListener {
        override fun onPartialResult(hypothesis: String?) = check(hypothesis, "partial")
        override fun onResult(hypothesis: String?) = check(hypothesis, "text")
        override fun onFinalResult(hypothesis: String?) = check(hypothesis, "text")
        override fun onError(exception: Exception?) {
            Log.w(TAG, "vosk error: $exception")
            stopListening()
            main.postDelayed({ refresh() }, 2000)
        }

        override fun onTimeout() {}

        private fun check(json: String?, key: String) {
            if (json.isNullOrBlank()) return
            val text = try {
                JSONObject(json).optString(key)
            } catch (e: Exception) {
                return
            }
            if (text.contains("नेहा") || text.contains("निहा") || text.contains("neha", ignoreCase = true)) onWake()
        }
    }

    // ------------------------------------------------------------------ wake

    private fun onWake() {
        val now = System.currentTimeMillis()
        if (now - lastWake < 3000 || sessionActive) return
        lastWake = now
        sessionActive = true
        stopListening()
        statusText = "Neha जाग गई"
        promote()

        @Suppress("DEPRECATION")
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "neha:wake",
            ).acquire(8_000)
        } catch (_: Exception) {
        }

        val launch = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_AUTO_LISTEN, true)
        }
        try {
            startActivity(launch) // works in background when "Display over other apps" is granted
        } catch (_: Exception) {
        }
        postAlertFallback(launch)
        main.removeCallbacks(watchdog)
        main.postDelayed(watchdog, 120_000)
    }

    /** Full-screen-intent notification: the fallback path when the OS blocks a background activity start. */
    private fun postAlertFallback(launch: Intent) {
        val pi = PendingIntent.getActivity(this, 7, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(this, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Neha")
            .setContentText("जी, बोलिए…")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setFullScreenIntent(pi, true)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setTimeoutAfter(6_000)
            .build()
        try {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(ALERT_ID, n)
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------ model assets

    /** Copies the bundled Vosk model out of the APK once; Vosk needs a real directory. */
    private fun prepareModel(): File {
        val dest = File(filesDir, MODEL_DIR)
        val marker = File(dest, ".copied_v1")
        if (marker.exists()) return dest
        if (assets.list(MODEL_DIR).isNullOrEmpty()) throw IllegalStateException("model-hi missing from assets")
        dest.deleteRecursively()
        copyAssetDir(MODEL_DIR, dest)
        marker.writeText("ok")
        return dest
    }

    private fun copyAssetDir(assetPath: String, target: File) {
        val children = assets.list(assetPath) ?: emptyArray()
        if (children.isEmpty()) {
            target.parentFile?.mkdirs()
            assets.open(assetPath).use { input -> FileOutputStream(target).use { input.copyTo(it) } }
        } else {
            target.mkdirs()
            for (c in children) copyAssetDir("$assetPath/$c", File(target, c))
        }
    }

    // ------------------------------------------------------------------ notification

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_WAKE, getString(R.string.notif_channel_wake), NotificationManager.IMPORTANCE_LOW),
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERT, getString(R.string.notif_channel_alert), NotificationManager.IMPORTANCE_HIGH),
        )
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val toggle = PendingIntent.getService(
            this, 2, Intent(this, WakeWordService::class.java).setAction(ACTION_TOGGLE_PAUSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_WAKE)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Neha")
            .setContentText(statusText.ifEmpty { "शुरू हो रही है…" })
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, if (userPaused) "▶ सुनना शुरू करें" else "⏸ सुनना रोकें", toggle)
            .build()
    }

    /** Returns false if Android refused to let us run as a microphone foreground service. */
    private fun promote(): Boolean = try {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, n)
        }
        true
    } catch (e: Exception) {
        Log.e(TAG, "startForeground refused: $e")
        false
    }
}
