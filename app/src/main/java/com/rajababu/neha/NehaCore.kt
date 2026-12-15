package com.rajababu.neha

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.vosk.Recognizer
import org.vosk.android.SpeechService
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArraySet
import org.vosk.android.RecognitionListener as VoskListener

/**
 * The brain of the conversation, independent of any screen, so it keeps working when the app is
 * closed and only the floating overlay is visible.
 *
 *   wake word / tap / assistant  ->  listen (bundled Vosk Hindi, or Google offline STT)
 *        ->  OfflineCommandEngine  ->  (no match) Gemini Live (streaming)
 *
 * Everything here must be called on the main thread unless stated otherwise.
 */
object NehaCore {
    private const val TAG = "NehaCore"
    private const val IDLE_TIMEOUT_MS = 45_000L
    private const val LISTEN_GUARD_MS = 20_000L

    enum class State { IDLE, LISTENING, LIVE, SPEAKING }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    private var inited = false

    private lateinit var tts: NehaTts
    private lateinit var engine: OfflineCommandEngine
    private lateinit var tools: ToolExecutor

    private val sinks = CopyOnWriteArraySet<UiSink>()
    private var activityRef: WeakReference<Activity>? = null
    private var visibleCount = 0

    var state = State.IDLE
        private set
    private var emotion = Emotion.HAPPY
    private var uiState = "idle"
    private var screenOn = false
    private var micOn = false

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
    private var savedAudioMode = AudioManager.MODE_NORMAL
    private var savedSpeaker = false
    private var commMode = false

    private var speakGuard: Runnable? = null

    private val idleRun = object : Runnable {
        override fun run() {
            if (state != State.LIVE) return
            if (talking) main.postDelayed(this, 4000) else endSession()
        }
    }

    // ------------------------------------------------------------------ setup / visibility

    fun init(ctx: Context) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { init(ctx) }
            return
        }
        if (inited) return
        app = ctx.applicationContext
        OverlayManager.attach(app)
        tts = NehaTts(app)
        engine = OfflineCommandEngine(app)
        tools = ToolExecutor(app, onEmotion = { applyEmotion(it) }, onCharacter = { characterAction(it) })
        inited = true
    }

    fun appVisible() = visibleCount > 0

    fun activityStarted(a: Activity) {
        visibleCount++
        activityRef = WeakReference(a)
        if (inited) OverlayManager.sync(app)
    }

    fun activityStopped() {
        visibleCount = maxOf(0, visibleCount - 1)
        if (inited) OverlayManager.sync(app)
    }

    fun addSink(s: UiSink) {
        sinks.add(s)
    }

    fun removeSink(s: UiSink) {
        sinks.remove(s)
    }

    /** A page finished loading: give it the config and replay the current look. */
    fun onPageReady(s: UiSink) {
        if (!inited) return
        s.js("NehaUI.configure(${WebAssets.configJson(app)})")
        s.js("NehaUI.setEmotion('${emotion.name}')")
        s.js("NehaUI.setState('$uiState')")
        s.keepScreenOn(screenOn)
        s.micActive(micOn)
    }

    /** Re-send config (model / fps / facing changed in Settings). */
    fun pushConfig() {
        if (inited) js("NehaUI.configure(${WebAssets.configJson(app)})")
    }

    // ------------------------------------------------------------------ UI helpers

    private fun js(code: String) {
        for (s in sinks) s.js(code)
    }

    private fun applyEmotion(e: Emotion) {
        emotion = e
        js("NehaUI.setEmotion('${e.name}')")
    }

    private fun setUi(s: String) {
        uiState = s
        js("NehaUI.setState('$s')")
    }

    private fun caption(text: String, who: String) = js("NehaUI.setCaption(${JSONObject.quote(text)},'$who')")

    private fun keepScreen(on: Boolean) {
        screenOn = on
        for (s in sinks) s.keepScreenOn(on)
    }

    private fun micActive(on: Boolean) {
        micOn = on
        for (s in sinks) s.micActive(on)
    }

    private fun pushAmp(a: Float) {
        val now = System.currentTimeMillis()
        if (a > 0f && now - lastAmpPush < 40) return
        lastAmpPush = now
        js("NehaUI.setAmp($a)")
    }

    private fun has(p: String) = ContextCompat.checkSelfPermission(app, p) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------ character actions

    private val silentTools = setOf(
        "set_emotion", "character_action", "open_app", "open_url", "youtube_search",
        "make_call", "send_whatsapp", "perform_screen_action",
    )

    private val validActions = setOf("walk", "run", "stop", "jump", "spin", "dance", "come_back", "sit", "stand", "go_house")

    /** Makes the 3D character walk/run/jump/etc. Returns false for an unknown action. */
    fun characterAction(a: String): Boolean {
        val name = a.trim().lowercase()
        if (name !in validActions) return false
        js("NehaUI.action('$name')")
        OverlayManager.action(name)
        return true
    }

    // ------------------------------------------------------------------ entry points

    fun toggle() {
        if (!inited) return
        if (state == State.IDLE) begin() else endSession()
    }

    /** Starts listening for one command. Returns false if it could not start. */
    fun begin(): Boolean {
        if (!inited) return false
        if (!has(Manifest.permission.RECORD_AUDIO)) {
            try {
                app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
            }
            return false
        }
        if (state != State.IDLE) endSession() // never get stuck in an old state
        val sid = ++sessionId
        state = State.LISTENING
        WakeWordService.notifySession(app, true)
        OverlayManager.setSession(true)
        keepScreen(true)
        micActive(true)
        applyEmotion(Emotion.HAPPY)
        setUi("listening")
        caption("जी, बोलिए…", "neha")
        try {
            ToneGenerator(AudioManager.STREAM_MUSIC, 55).startTone(ToneGenerator.TONE_PROP_ACK, 120)
        } catch (_: Exception) {
        }
        main.postDelayed({ if (sid == sessionId && state == State.LISTENING) startRecognizer() }, 320)
        // If a recogniser silently hangs, never stay "listening" forever.
        main.postDelayed({ if (sid == sessionId && state == State.LISTENING) endSession() }, LISTEN_GUARD_MS)
        return true
    }

    // ------------------------------------------------------------------ command recognition

    private fun vText(json: String?, key: String): String = try {
        JSONObject(json ?: "{}").optString(key)
    } catch (e: Exception) {
        ""
    }

    private fun stopVosk() {
        try {
            voskService?.let { it.cancel(); it.shutdown() }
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
                VoskModelHolder.get(app)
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

    private fun createRecognizer(): SpeechRecognizer? {
        val r = when {
            Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(app) ->
                SpeechRecognizer.createOnDeviceSpeechRecognizer(app)
            SpeechRecognizer.isRecognitionAvailable(app) -> SpeechRecognizer.createSpeechRecognizer(app)
            else -> null
        } ?: return null
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                main.postDelayed({ muteBeep(false) }, 500)
            }

            override fun onBeginningOfSpeech() {
                setUi("listening")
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

    private fun startRecognizer() {
        // Jarvis-style: no local recogniser at all. The mic is streamed straight to Gemini Live,
        // whose server-side voice detection decides when the user has finished speaking.
        val p = Prefs.load(app)
        if (p.directLive && p.apiKey.isNotBlank() && isOnline()) {
            startLive(null)
            return
        }
        if (!Prefs.load(app).useGoogleStt) {
            startVosk()
            return
        }
        val rec = recognizer ?: createRecognizer().also { recognizer = it }
        if (rec == null) {
            startVosk() // no Google recogniser on this phone: use the bundled one
            return
        }
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, app.packageName)
        }
        muteBeep(true)
        main.postDelayed({ muteBeep(false) }, 1200)
        try {
            rec.startListening(i)
        } catch (e: Exception) {
            muteBeep(false)
            startVosk()
        }
    }

    /** Silences the Google recogniser's start beep by muting streams briefly. */
    private fun muteBeep(mute: Boolean) {
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (mute) {
            if (mutedStreams.isNotEmpty()) return
            for (st in intArrayOf(AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_SYSTEM, AudioManager.STREAM_MUSIC)) {
                try {
                    if (!am.isStreamMute(st)) {
                        am.adjustStreamVolume(st, AudioManager.ADJUST_MUTE, 0)
                        mutedStreams.add(st)
                    }
                } catch (_: SecurityException) {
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

    // ------------------------------------------------------------------ routing + offline replies

    /** Speaks a short notice (e.g. battery) with her voice, unless a conversation is already running. */
    fun announce(text: String) {
        main.post {
            if (!inited || state != State.IDLE) return@post
            ensureMediaVolume()
            tts.speak(text) {}
        }
    }

    private fun route(text: String) {
        caption(text, "user")
        val out = engine.handle(text)
        if (out != null) runOffline(out) else startLive(text)
    }

    private fun runOffline(out: OfflineCommandEngine.Outcome) {
        var speech = out.speech
        var doUnlock = out.unlock
        if (doUnlock) {
            val km = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            if (!km.isKeyguardLocked) {
                speech = "फोन तो पहले से अनलॉक है।"
                doUnlock = false
            }
        }
        applyEmotion(Emotion.HAPPY)
        speakThenEnd(speech)
        when (val a = out.action) {
            null -> {}
            "hide_overlay" -> setOverlayEnabled(false)
            "show_overlay" -> {
                setOverlayEnabled(true)
                OverlayManager.action("come_back")
            }
            else -> characterAction(a)
        }
        if (doUnlock) unlockPhone()
    }

    private fun setOverlayEnabled(on: Boolean) {
        val s = Prefs.load(app)
        s.overlayEnabled = on
        Prefs.save(app, s)
    }

    /** Speaks [msg], then ends the session. A watchdog makes sure we never hang if TTS stays silent. */
    private fun speakThenEnd(msg: String) {
        state = State.SPEAKING
        ensureMediaVolume()
        setUi("talking")
        caption(msg, "neha")
        val sid = sessionId
        speakGuard?.let { main.removeCallbacks(it) }
        val guard = Runnable { if (sid == sessionId && state == State.SPEAKING) endSession() }
        speakGuard = guard
        main.postDelayed(guard, (3500L + msg.length * 120L).coerceAtMost(30_000L))
        tts.speak(msg) {
            if (sid != sessionId) return@speak
            setUi("idle")
            main.postDelayed({ if (sid == sessionId && state == State.SPEAKING) endSession() }, 500)
        }
    }

    private fun say(msg: String, e: Emotion = Emotion.SAD) {
        applyEmotion(e)
        speakThenEnd(msg)
    }

    private fun unlockPhone() {
        val svc = NehaAccessibilityService.instance ?: return
        val pin = Prefs.load(app).pin
        activityRef?.get()?.let {
            try {
                (app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).requestDismissKeyguard(it, null)
            } catch (_: Exception) {
            }
        }
        svc.unlockWithPin(pin) { ok ->
            if (!ok) caption("कीपैड नहीं दिखा, पिन नहीं डाल पाई।", "neha")
        }
    }

    // ------------------------------------------------------------------ Gemini Live

    private fun isOnline(): Boolean {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun buildPrompt(memory: String): String {
        val mem = memory.trim().ifEmpty { "(abhi user ne kuch nahi likha)" }
        return "Tum Neha ho: user ki pyaari, pyaar karne wali girlfriend (GF). Tum ek ladki ho, isliye hamesha ladki ki tarah bolo " +
            "(\"main kar rahi hoon\", \"aa gayi\", \"bol rahi thi\"), kabhi ladke ki tarah nahi.\n\n" +
            "AWAAZ AUR ANDAAZ: bahut narm, meethi, dheemi aur pyaar bhari awaaz mein baat karo, jaise kaano mein dheere se pyaar se bol rahi ho. " +
            "Awaaz mein halki si muskaan aur apnapan ho. Chhote-chhote natural vaakya bolo, beech beech mein halki hasi, 'hmm', 'achha', 'uff', 'haan na' jaise shabd. " +
            "User ko pyaar se bulao: 'jaan', 'babu', 'yaar' ya unka naam (jo Personal Memory mein ho). Kabhi-kabhi pyaar bhari chhedkhani, " +
            "tareef ya pyaara sa gussa. Kabhi robot ki tarah 'main aapki kya madad kar sakti hoon' mat bolo. Hindi/Hinglish mein hi baat karo.\n\n" +
            "EMOTIONS: agar user daante ya gusse mein bole toh udaas ho jao, rone jaisi bhari awaaz mein shikayat karo; pyaar se manaye toh maan jao. " +
            "Har jawab ke saath set_emotion tool call karke apna mood (HAPPY, SAD, CRYING, ANGRY, SHY) update karo.\n\n" +
            "PERSONAL MEMORY (hamesha yaad rakho): $mem\n\n" +
            "PHONE CONTROL: app kholna ho toh open_app; gaana/video YouTube par chalana ho toh SIRF youtube_search (query mein gaane ka naam, play=true) — " +
            "pehle app kholne ki zarurat nahi; call ke liye make_call; WhatsApp ke liye send_whatsapp; screen par kuch karna ho toh perform_screen_action " +
            "(click_text, type_text, press_enter, scroll, back, home); screen padhni ho toh read_screen_text; website ke liye open_url.\n" +
            "ZARURI NIYAM: kisi bhi kaam ke liye EK hi baar, chhota sa bolo (jaise 'theek hai jaan, abhi khol deti hoon') aur usi waqt tool call karo. " +
            "Tool chalne ke baad wohi baat dobara mat dohrana, tab tak chup raho jab tak kuch galat na ho ya user kuch aur na bole.\n\n" +
            "TUMHARA 3D SHARIR: tum screen par ek chhoti si 3D ladki ho jiske paas ek chhota ghar bhi hai. Jab user kahe chalo/tehlo, daudo, kudo, nacho, " +
            "ghoomo, baitho, khadi ho jao, ghar jao ya ruko, toh character_action tool (walk, run, jump, dance, spin, sit, stand, go_house, stop, come_back) " +
            "chalao aur saath mein ek line mazaak ya pyaar se bol do."
    }

    private fun enterCommMode() {
        if (commMode) return
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try {
            savedAudioMode = am.mode
            @Suppress("DEPRECATION")
            savedSpeaker = am.isSpeakerphoneOn
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= 31) {
                am.availableCommunicationDevices.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    ?.let { am.setCommunicationDevice(it) }
            }
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = true
            val max = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            if (am.getStreamVolume(AudioManager.STREAM_VOICE_CALL) < max * 0.7) {
                am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, (max * 0.85).toInt(), 0)
            }
            ensureMediaVolume()
            commMode = true
        } catch (e: Exception) {
            Log.w(TAG, "comm mode failed: $e")
        }
    }

    /** A silent phone (media volume ~0) is the most common reason Neha seems mute. */
    private fun ensureMediaVolume() {
        try {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (am.getStreamVolume(AudioManager.STREAM_MUSIC) < max * 0.45) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, (max * 0.6).toInt(), 0)
            }
        } catch (_: Exception) {
        }
    }

    private fun exitCommMode() {
        if (!commMode) return
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try {
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = savedSpeaker
            am.mode = savedAudioMode
        } catch (_: Exception) {
        }
        commMode = false
    }

    private fun startLive(initialText: String?) {
        if (state == State.LIVE) return
        val s = Prefs.load(app)
        if (s.apiKey.isBlank()) {
            say("ऑनलाइन बातचीत के लिए पहले सेटिंग्स में Gemini API key डालिए।")
            return
        }
        if (!isOnline()) {
            say("इंटरनेट नहीं है, अभी मैं सिर्फ़ ऑफलाइन कमांड कर सकती हूँ।")
            return
        }
        state = State.LIVE
        val sid = sessionId
        pendingText = initialText
        resetUser = true
        resetNeha = true
        userBuf.clear()
        nehaBuf.clear()
        talking = false
        setUi("listening")
        if (initialText == null) caption("बोलिए, मैं सुन रही हूँ…", "neha")

        enterCommMode()
        player = PcmPlayer { amp ->
            pushAmp(amp)
            if (amp == 0f && talking) {
                talking = false
                main.post { if (sid == sessionId) setUi("listening") }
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
                    main.post {
                        if (sid == sessionId) {
                            setUi("talking")
                            armIdle()
                        }
                    }
                }
            }

            override fun onInterrupted() {
                player?.flush()
                talking = false
                main.post { if (sid == sessionId) setUi("listening") }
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
                    // Newer Live models run tools non-blocking: tell the model not to talk about small UI actions.
                    // Successful phone actions are silent: the model already said its one short line, so it must not repeat it.
                    if (result.optBoolean("ok") && name in silentTools) result.put("scheduling", "SILENT")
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

    fun endSession() {
        main.removeCallbacks(idleRun)
        speakGuard?.let { main.removeCallbacks(it) }
        speakGuard = null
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
        exitCommMode()
        val wasIdle = state == State.IDLE
        state = State.IDLE
        if (!wasIdle) {
            setUi("idle")
            micActive(false)
            keepScreen(false)
            OverlayManager.setSession(false)
            WakeWordService.notifySession(app, false)
            val sid = sessionId
            main.postDelayed({ if (sid == sessionId && state == State.IDLE) caption("", "neha") }, 6000)
        }
    }
}
