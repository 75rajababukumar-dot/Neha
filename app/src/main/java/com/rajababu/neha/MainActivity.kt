package com.rajababu.neha

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import org.vosk.Recognizer
import org.vosk.android.SpeechService
import org.vosk.android.RecognitionListener as VoskListener

/**
 * Full-screen 3D Neha. Owns the conversation:
 *   wake / tap / assist  ->  offline SpeechRecognizer  ->  OfflineCommandEngine
 *                                                      \->  (no match) Gemini Live (streaming mic <-> PCM reply)
 */
class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_AUTO_LISTEN = "neha_auto_listen"
        private const val HOST = "appassets.androidplatform.net"
        private const val TAG = "NehaMain"
        private const val IDLE_TIMEOUT_MS = 25_000L
    }

    private enum class State { IDLE, LISTENING, LIVE, SPEAKING }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var web: WebView
    private lateinit var micBtn: ImageButton
    private lateinit var tts: NehaTts
    private lateinit var engine: OfflineCommandEngine
    private lateinit var tools: ToolExecutor

    private var state = State.IDLE
    private var pageReady = false
    private var pendingAutoListen = false

    private var recognizer: SpeechRecognizer? = null
    private var voskService: SpeechService? = null
    @Volatile private var live: GeminiLiveClient? = null
    private var mic: MicStreamer? = null
    private var player: PcmPlayer? = null
    private var sessionId = 0
    @Volatile private var talking = false
    private var pendingText: String? = null

    private val userBuf = StringBuilder()
    private val nehaBuf = StringBuilder()
    private var resetUser = true
    private var resetNeha = true
    private var lastAmpPush = 0L

    private val mutedStreams = ArrayList<Int>()
    private val idleRun = object : Runnable {
        override fun run() {
            if (state != State.LIVE) return
            if (talking) main.postDelayed(this, 4000) else endSession()
        }
    }

    // ------------------------------------------------------------------ lifecycle

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        ensureWakeService()
        if (pendingAutoListen && hasMic()) {
            pendingAutoListen = false
            beginCommandListening()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        tts = NehaTts(this)
        engine = OfflineCommandEngine(this)
        tools = ToolExecutor(this) { applyEmotion(it) }

        buildUi()
        requestAllPermissions()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (pageReady) pushConfig()
        val s = Prefs.load(this)
        if (s.wakeEnabled) ensureWakeService() else WakeWordService.stop(this)
    }

    override fun onDestroy() {
        endSession()
        try {
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        tts.shutdown()
        web.destroy()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun glassButton(icon: Int, size: Int): ImageButton = ImageButton(this).apply {
        setImageResource(icon)
        setColorFilter(Color.WHITE)
        val pad = dp(size / 4)
        setPadding(pad, pad, pad, pad)
        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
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
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
        }
        val loader = WebViewAssetLoader.Builder()
            .setDomain(HOST)
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/usermodel/", UserModelHandler(this))
            .build()
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            override fun onPageFinished(view: WebView, url: String) {
                pageReady = true
                pushConfig()
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                Log.d(TAG, "JS: ${m.message()} (${m.sourceId()}:${m.lineNumber()})")
                return true
            }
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
        micBtn.setOnClickListener { if (state == State.IDLE) beginCommandListening() else endSession() }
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
        web.loadUrl("https://$HOST/assets/index.html")
    }

    private class UserModelHandler(private val ctx: Context) : WebViewAssetLoader.PathHandler {
        override fun handle(path: String): WebResourceResponse? {
            val uri = Prefs.load(ctx).modelUri.takeIf { it.isNotBlank() } ?: return null
            return try {
                val stream = ctx.contentResolver.openInputStream(Uri.parse(uri)) ?: return null
                WebResourceResponse("model/gltf-binary", null, stream)
            } catch (e: Exception) {
                null
            }
        }
    }

    private fun js(code: String) {
        if (!pageReady) return
        web.post { web.evaluateJavascript(code, null) }
    }

    private fun pushConfig() {
        val s = Prefs.load(this)
        val custom = s.modelUri.isNotBlank()
        val url = if (custom) "https://$HOST/usermodel/current.glb?v=${s.modelUri.hashCode()}" else "https://$HOST/assets/character.glb"
        val cfg = JSONObject()
            .put("model", url)
            .put("fallback", "https://$HOST/assets/character.glb")
            .put("fps", s.fps)
            .put("yaw", s.yaw)
            .put("isDefault", !custom)
        js("NehaUI.configure($cfg)")
    }

    private fun applyEmotion(e: Emotion) = js("NehaUI.setEmotion('${e.name}')")
    private fun setUiState(s: String) = js("NehaUI.setState('$s')")
    private fun caption(text: String, who: String) = js("NehaUI.setCaption(${JSONObject.quote(text)},'$who')")

    private fun pushAmp(a: Float) {
        val now = System.currentTimeMillis()
        if (a > 0f && now - lastAmpPush < 33) return
        lastAmpPush = now
        js("NehaUI.setAmp($a)")
    }

    private fun setMicActive(active: Boolean) {
        main.post {
            (micBtn.background as? GradientDrawable)?.setColor(if (active) 0x99FF4F8B.toInt() else 0x33FFFFFF)
        }
    }

    // ------------------------------------------------------------------ permissions / wake service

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
        if (missing.isEmpty()) ensureWakeService() else permLauncher.launch(missing.toTypedArray())
    }

    private fun ensureWakeService() {
        if (!hasMic()) return
        if (!Prefs.load(this).wakeEnabled) return
        if (!WakeWordService.running) WakeWordService.start(this)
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
            main.postDelayed({ beginCommandListening() }, 350)
        }
    }

    // ------------------------------------------------------------------ command listening (offline first)

    private fun beginCommandListening() {
        if (state != State.IDLE) return
        if (!hasMic()) {
            pendingAutoListen = true
            requestAllPermissions()
            return
        }
        state = State.LISTENING
        WakeWordService.notifySession(this, true)
        web.keepScreenOn = true
        setMicActive(true)
        applyEmotion(Emotion.HAPPY)
        setUiState("listening")
        caption("जी, बोलिए…", "neha")
        try {
            ToneGenerator(AudioManager.STREAM_MUSIC, 55).startTone(ToneGenerator.TONE_PROP_ACK, 120)
        } catch (_: Exception) {
        }
        main.postDelayed({ if (state == State.LISTENING) startRecognizer() }, 320)
    }

    private fun createRecognizer(): SpeechRecognizer? {
        val r = when {
            Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(this) ->
                SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            SpeechRecognizer.isRecognitionAvailable(this) -> SpeechRecognizer.createSpeechRecognizer(this)
            else -> null
        } ?: return null
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                main.postDelayed({ muteBeep(false) }, 500)
            }

            override fun onBeginningOfSpeech() {
                setUiState("listening")
            }

            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onPartialResults(partialResults: Bundle?) {
                val t = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (!t.isNullOrBlank() && state == State.LISTENING) caption(t, "user")
            }

            override fun onResults(results: Bundle?) {
                muteBeep(false)
                if (state != State.LISTENING) return
                val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (t.isNullOrBlank()) startLive(null) else route(t)
            }

            override fun onError(error: Int) {
                muteBeep(false)
                if (state != State.LISTENING) return
                Log.w(TAG, "recognizer error $error")
                if (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) endSession() else startLive(null)
            }
        })
        return r
    }

    // ---- offline command recognition with the bundled Vosk Hindi model (no Google language pack needed)

    private fun vText(json: String?, key: String): String = try {
        JSONObject(json ?: "{}").optString(key)
    } catch (e: Exception) {
        ""
    }

    private fun stopVosk() {
        try {
            voskService?.shutdown()
        } catch (_: Exception) {
        }
        voskService = null
    }

    private fun finishVosk(sid: Int, text: String) {
        if (sid != sessionId || state != State.LISTENING) return
        stopVosk()
        if (text.isBlank()) endSession() else route(text)
    }

    private fun startVosk() {
        val sid = sessionId
        Thread({
            val model = try {
                VoskModelHolder.get(applicationContext)
            } catch (e: Throwable) {
                Log.e(TAG, "vosk model unavailable", e)
                null
            }
            main.post {
                if (sid != sessionId || state != State.LISTENING) return@post
                if (model == null) {
                    startLive(null)
                    return@post
                }
                try {
                    val ss = SpeechService(Recognizer(model, 16000.0f), 16000.0f)
                    voskService = ss
                    ss.startListening(object : VoskListener {
                        override fun onPartialResult(hypothesis: String?) {
                            val t = vText(hypothesis, "partial")
                            if (t.isNotBlank() && sid == sessionId && state == State.LISTENING) caption(t, "user")
                        }

                        override fun onResult(hypothesis: String?) {
                            val t = vText(hypothesis, "text")
                            if (t.isNotBlank()) finishVosk(sid, t)
                        }

                        override fun onFinalResult(hypothesis: String?) {
                            val t = vText(hypothesis, "text")
                            if (t.isNotBlank()) finishVosk(sid, t)
                        }

                        override fun onError(exception: Exception?) {
                            Log.w(TAG, "vosk error: $exception")
                            if (sid == sessionId && state == State.LISTENING) {
                                stopVosk()
                                startLive(null)
                            }
                        }

                        override fun onTimeout() = finishVosk(sid, "")
                    }, 9000)
                } catch (e: Throwable) {
                    Log.e(TAG, "vosk start failed", e)
                    startLive(null)
                }
            }
        }, "neha-vosk-cmd").start()
    }

    private fun startRecognizer() {
        if (!Prefs.load(this).useGoogleStt) {
            startVosk()
            return
        }
        val rec = recognizer ?: createRecognizer().also { recognizer = it }
        if (rec == null) {
            // No speech recogniser on this phone at all: go straight to the streaming engine.
            startLive(null)
            return
        }
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        }
        muteBeep(true)
        main.postDelayed({ muteBeep(false) }, 1200) // safety net if onReadyForSpeech never arrives
        try {
            rec.startListening(i)
        } catch (e: Exception) {
            muteBeep(false)
            startLive(null)
        }
    }

    /** Silences the recogniser's start beep by muting the streams it may use, restoring them straight after. */
    private fun muteBeep(mute: Boolean) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (mute) {
            if (mutedStreams.isNotEmpty()) return
            for (st in intArrayOf(AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_SYSTEM, AudioManager.STREAM_MUSIC)) {
                try {
                    if (!am.isStreamMute(st)) {
                        am.adjustStreamVolume(st, AudioManager.ADJUST_MUTE, 0)
                        mutedStreams.add(st)
                    }
                } catch (_: SecurityException) {
                    // Do-Not-Disturb policy blocks it; a beep is harmless.
                }
            }
        } else {
            for (st in mutedStreams) {
                try {
                    am.adjustStreamVolume(st, AudioManager.ADJUST_UNMUTE, 0)
                } catch (_: SecurityException) {
                }
            }
            mutedStreams.clear()
        }
    }

    // ------------------------------------------------------------------ routing

    private fun route(text: String) {
        caption(text, "user")
        val out = engine.handle(text)
        if (out != null) runOffline(out) else startLive(text)
    }

    private fun runOffline(out: OfflineCommandEngine.Outcome) {
        var speech = out.speech
        var doUnlock = out.unlock
        if (doUnlock) {
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            if (!km.isKeyguardLocked) {
                speech = "फोन तो पहले से अनलॉक है।"
                doUnlock = false
            }
        }
        state = State.SPEAKING
        applyEmotion(Emotion.HAPPY)
        setUiState("talking")
        caption(speech, "neha")
        tts.speak(speech) {
            setUiState("idle")
            main.postDelayed({ if (state == State.SPEAKING) endSession() }, 400)
        }
        if (doUnlock) unlockPhone()
    }

    private fun unlockPhone() {
        val svc = NehaAccessibilityService.instance ?: return
        val pin = Prefs.load(this).pin
        try {
            (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).requestDismissKeyguard(this, null)
        } catch (_: Exception) {
        }
        svc.unlockWithPin(pin) { ok ->
            if (!ok) caption("कीपैड नहीं दिखा, पिन नहीं डाल पाई।", "neha")
        }
    }

    private fun say(msg: String, emotion: Emotion = Emotion.SAD) {
        state = State.SPEAKING
        applyEmotion(emotion)
        setUiState("talking")
        caption(msg, "neha")
        tts.speak(msg) {
            setUiState("idle")
            main.postDelayed({ if (state == State.SPEAKING) endSession() }, 400)
        }
    }

    // ------------------------------------------------------------------ Gemini Live

    private fun isOnline(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun buildPrompt(memory: String): String {
        val mem = memory.trim().ifEmpty { "(abhi user ne kuch nahi likha)" }
        return "Tumhara naam Neha hai. Tum ek pyari, samajhdar, emotional aur thodi chulbuli ladki ho jo Hindi aur Hinglish mein " +
            "bilkul ek GF/best friend ki tarah baat karti ho. Agar user tumhe daante ya gusse mein bole toh tum udaas ho jati ho, " +
            "rone jaisi awaaz mein shikayat karti ho ya naaraz ho jati ho, aur jab user pyaar se manaye toh maan jati ho. " +
            "Har response ke saath set_emotion tool call karke apna mood (HAPPY, SAD, CRYING, ANGRY, SHY) update karo. " +
            "Jawab chhote, natural aur expressive rakho. User ki di gayi Personal Memory ko hamesha yaad rakho: $mem\n\n" +
            "Phone control: jab user kisi app ko kholne, call karne, WhatsApp bhejne, screen par kuch karne ya screen padhne ko kahe, " +
            "toh open_app, make_call, send_whatsapp, perform_screen_action, read_screen_text ya open_url tools istemal karo aur " +
            "kaam hone ke baad ek chhota sa confirm bolo. Screen padhne ko kaha jaye toh read_screen_text se text lekar use bolkar sunao."
    }

    private fun startLive(initialText: String?) {
        if (state == State.LIVE) return
        val s = Prefs.load(this)
        if (s.apiKey.isBlank()) {
            say("ऑनलाइन बातचीत के लिए पहले सेटिंग्स में Gemini API key डालिए।")
            return
        }
        if (!isOnline()) {
            say("इंटरनेट नहीं है, अभी मैं सिर्फ़ ऑफलाइन कमांड कर सकती हूँ।")
            return
        }
        state = State.LIVE
        val sid = ++sessionId
        pendingText = initialText
        resetUser = true
        resetNeha = true
        userBuf.clear()
        nehaBuf.clear()
        talking = false
        setUiState("listening")
        if (initialText == null) caption("बोलिए, मैं सुन रही हूँ…", "neha")

        player = PcmPlayer { amp ->
            pushAmp(amp)
            if (amp == 0f && talking) {
                talking = false
                main.post { if (sid == sessionId) setUiState("listening") }
            }
        }

        val listener = object : GeminiLiveClient.Listener {
            override fun onReady() {
                main.post {
                    if (sid != sessionId) return@post
                    val m = MicStreamer { chunk -> live?.sendAudio(chunk) }
                    if (!m.start()) {
                        caption("माइक चालू नहीं हो पाया।", "neha")
                        endSession()
                        return@post
                    }
                    mic = m
                    pendingText?.let { live?.sendText(it) }
                    pendingText = null
                    armIdle()
                }
            }

            override fun onAudio(pcm24k: ByteArray) {
                player?.enqueue(pcm24k)
                if (!talking) {
                    talking = true
                    main.post { if (sid == sessionId) { setUiState("talking"); armIdle() } }
                }
            }

            override fun onInterrupted() {
                player?.flush()
                talking = false
                main.post { if (sid == sessionId) setUiState("listening") }
            }

            override fun onTurnComplete() {
                main.post {
                    if (sid != sessionId) return@post
                    resetUser = true
                    resetNeha = true
                    armIdle()
                }
            }

            override fun onInputText(text: String) {
                main.post {
                    if (sid != sessionId) return@post
                    if (resetUser) {
                        userBuf.clear()
                        resetUser = false
                    }
                    userBuf.append(text)
                    caption(userBuf.toString().trim(), "user")
                    armIdle()
                }
            }

            override fun onOutputText(text: String) {
                main.post {
                    if (sid != sessionId) return@post
                    if (resetNeha) {
                        nehaBuf.clear()
                        resetNeha = false
                    }
                    nehaBuf.append(text)
                    val (emo, clean) = Emotion.extract(nehaBuf.toString())
                    emo?.let { applyEmotion(it) }
                    caption(clean, "neha")
                }
            }

            override fun onToolCall(id: String, name: String, args: JSONObject) {
                Thread({
                    val result = tools.execute(name, args)
                    // Newer Live models run tools non-blocking: tell the model not to speak about the mood change.
                    if (name == "set_emotion") result.put("scheduling", "SILENT")
                    live?.sendToolResponse(id, name, result)
                }, "neha-tool").start()
            }

            override fun onClosed(reason: String) {
                main.post {
                    if (sid != sessionId || state != State.LIVE) return@post
                    Log.w(TAG, "live closed: $reason")
                    applyEmotion(Emotion.SAD)
                    caption("कनेक्शन बंद हो गया ($reason)", "neha")
                    main.postDelayed({ if (sid == sessionId) endSession() }, 2500)
                }
            }
        }

        val client = GeminiLiveClient(s.apiKey, s.model, s.voice, buildPrompt(s.memory), listener)
        live = client
        client.connect()
        armIdle()
    }

    private fun armIdle() {
        main.removeCallbacks(idleRun)
        main.postDelayed(idleRun, IDLE_TIMEOUT_MS)
    }

    // ------------------------------------------------------------------ teardown

    private fun endSession() {
        main.removeCallbacks(idleRun)
        sessionId++
        mic?.stop()
        mic = null
        player?.release()
        player = null
        live?.close()
        live = null
        pendingText = null
        talking = false
        try {
            recognizer?.cancel()
        } catch (_: Exception) {
        }
        tts.stop()
        stopVosk()
        muteBeep(false)
        val wasIdle = state == State.IDLE
        state = State.IDLE
        if (!wasIdle) {
            setUiState("idle")
            setMicActive(false)
            web.keepScreenOn = false
            WakeWordService.notifySession(this, false)
            main.postDelayed({ if (state == State.IDLE) caption("", "neha") }, 6000)
        }
    }
}
