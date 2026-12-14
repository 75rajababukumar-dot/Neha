package com.rajababu.neha

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID

/** Thin wrapper around Android TextToSpeech (Hindi). Must be created on the main thread. */
class NehaTts(context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ready = false
    private val callbacks = HashMap<String, (() -> Unit)?>()
    private val pending = ArrayList<Pair<String, (() -> Unit)?>>()

    var hindiAvailable = false
        private set

    var onSpeakStart: (() -> Unit)? = null

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            // Hop through the main looper so `tts` is guaranteed to be assigned.
            main.post { onInit(status) }
        }
    }

    private fun onInit(status: Int) {
        val engine = tts ?: return
        if (status != TextToSpeech.SUCCESS) return
        val r = engine.setLanguage(Locale("hi", "IN"))
        hindiAvailable = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
        if (!hindiAvailable) engine.language = Locale.getDefault()
        engine.setSpeechRate(0.97f)
        engine.setPitch(1.12f)
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                main.post { onSpeakStart?.invoke() }
            }

            override fun onDone(utteranceId: String?) {
                main.post { callbacks.remove(utteranceId)?.invoke() }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                main.post { callbacks.remove(utteranceId)?.invoke() }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                main.post { callbacks.remove(utteranceId) }
            }
        })
        ready = true
        pending.forEach { (t, cb) -> speak(t, cb) }
        pending.clear()
    }

    fun speak(text: String, onDone: (() -> Unit)? = null) {
        if (!ready) {
            pending.add(text to onDone)
            return
        }
        val id = UUID.randomUUID().toString()
        callbacks[id] = onDone
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
    }

    fun stop() {
        pending.clear()
        callbacks.clear()
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
    }

    fun shutdown() {
        stop()
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
    }
}
