package com.rajababu.neha

import android.content.Context
import android.icu.text.Transliterator
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID

/**
 * Thin wrapper around Android TextToSpeech. Must be created on the main thread.
 * If the phone has no Hindi voice, Devanagari text is transliterated to Latin ("samay shaam ke...")
 * so the English voice still says something understandable instead of staying silent.
 */
class NehaTts(context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ready = false
    private val callbacks = HashMap<String, (() -> Unit)?>()
    private val pending = ArrayList<Pair<String, (() -> Unit)?>>()

    var hindiAvailable = false
        private set

    var onSpeakStart: (() -> Unit)? = null

    private val translit: Transliterator? by lazy {
        try {
            Transliterator.getInstance("Devanagari-Latin; NFD; [:Nonspacing Mark:] Remove; NFC")
        } catch (e: Exception) {
            null
        }
    }

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            // Hop through the main looper so `tts` is guaranteed to be assigned.
            main.post { onInit(status) }
        }
    }

    private fun onInit(status: Int) {
        val engine = tts ?: return
        if (status != TextToSpeech.SUCCESS) {
            // Engine failed to start: answer pending callbacks so nothing waits forever.
            pending.forEach { (_, cb) -> cb?.invoke() }
            pending.clear()
            return
        }
        val r = engine.setLanguage(Locale("hi", "IN"))
        hindiAvailable = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
        if (!hindiAvailable) {
            val en = engine.setLanguage(Locale("en", "IN"))
            if (en == TextToSpeech.LANG_MISSING_DATA || en == TextToSpeech.LANG_NOT_SUPPORTED) engine.language = Locale.getDefault()
        }
        try {
            engine.setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
        } catch (_: Exception) {
        }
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

    private fun prepare(text: String): String {
        if (hindiAvailable) return text
        if (text.none { it in 'ऀ'..'ॿ' }) return text
        return try {
            translit?.transliterate(text) ?: text
        } catch (e: Exception) {
            text
        }
    }

    fun speak(text: String, onDone: (() -> Unit)? = null) {
        if (!ready) {
            pending.add(text to onDone)
            return
        }
        val engine = tts
        if (engine == null) {
            onDone?.invoke()
            return
        }
        val id = UUID.randomUUID().toString()
        callbacks[id] = onDone
        val r = engine.speak(prepare(text), TextToSpeech.QUEUE_FLUSH, null, id)
        if (r != TextToSpeech.SUCCESS) {
            callbacks.remove(id)
            main.post { onDone?.invoke() }
        }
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
