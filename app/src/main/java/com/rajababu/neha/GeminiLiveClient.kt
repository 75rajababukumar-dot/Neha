package com.rajababu.neha

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Gemini Multimodal Live API client (BidiGenerateContent over WebSocket).
 *
 * All [Listener] callbacks arrive on OkHttp's reader thread, so the caller must hop to the main
 * thread before touching UI.
 */
class GeminiLiveClient(
    private val apiKey: String,
    model: String,
    private val voice: String,
    private val systemPrompt: String,
    private val listener: Listener,
) {
    interface Listener {
        fun onReady()
        fun onAudio(pcm24k: ByteArray)
        fun onInterrupted()
        fun onTurnComplete()
        fun onInputText(text: String)
        fun onOutputText(text: String)
        fun onToolCall(id: String, name: String, args: JSONObject)
        fun onClosed(reason: String)
    }

    private val modelName = if (model.startsWith("models/")) model else "models/$model"

    private val http = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var socket: WebSocket? = null

    @Volatile
    var ready = false
        private set

    @Volatile
    private var closedNotified = false

    fun connect() {
        val url = "wss://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        socket = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(buildSetup().toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) = handle(text)

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(bytes.utf8())

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                notifyClosed(if (reason.isBlank()) "closed ($code)" else reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                notifyClosed(
                    when (code) {
                        400, 401, 403 -> "API key / model error ($code)"
                        else -> t.message ?: "connection failed"
                    },
                )
            }
        })
    }

    private fun notifyClosed(reason: String) {
        ready = false
        if (!closedNotified) {
            closedNotified = true
            listener.onClosed(reason)
        }
    }

    // ------------------------------------------------------------------ outgoing

    private fun buildSetup(): JSONObject {
        val setup = JSONObject()
            .put("model", modelName)
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put(
                        "speechConfig",
                        JSONObject().put(
                            "voiceConfig",
                            JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice)),
                        ),
                    ),
            )
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", functionDeclarations())))
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
        return JSONObject().put("setup", setup)
    }

    fun sendAudio(pcm16k: ByteArray) {
        if (!ready) return
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("data", Base64.encodeToString(pcm16k, Base64.NO_WRAP))
                    .put("mimeType", "audio/pcm;rate=16000"),
            ),
        )
        socket?.send(msg.toString())
    }

    fun sendText(text: String) {
        val msg = JSONObject().put(
            "clientContent",
            JSONObject()
                .put(
                    "turns",
                    JSONArray().put(
                        JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", text))),
                    ),
                )
                .put("turnComplete", true),
        )
        socket?.send(msg.toString())
    }

    fun sendToolResponse(id: String, name: String, result: JSONObject) {
        val msg = JSONObject().put(
            "toolResponse",
            JSONObject().put(
                "functionResponses",
                JSONArray().put(JSONObject().put("id", id).put("name", name).put("response", result)),
            ),
        )
        socket?.send(msg.toString())
    }

    fun close() {
        ready = false
        closedNotified = true // we closed it ourselves, nobody needs to hear about it
        try {
            socket?.close(1000, "bye")
        } catch (_: Exception) {
        }
        socket = null
        http.dispatcher.executorService.shutdown()
    }

    // ------------------------------------------------------------------ incoming

    private fun handle(raw: String) {
        val json = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return
        }

        if (json.has("setupComplete")) {
            ready = true
            listener.onReady()
        }

        json.optJSONObject("serverContent")?.let { sc ->
            if (sc.optBoolean("interrupted", false)) listener.onInterrupted()

            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inline = part.optJSONObject("inlineData")
                    if (inline != null) {
                        val data = inline.optString("data")
                        if (data.isNotEmpty()) listener.onAudio(Base64.decode(data, Base64.DEFAULT))
                    }
                }
            }
            sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }
                ?.let { listener.onInputText(it) }
            sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }
                ?.let { listener.onOutputText(it) }
            if (sc.optBoolean("turnComplete", false)) listener.onTurnComplete()
        }

        json.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            for (i in 0 until calls.length()) {
                val c = calls.optJSONObject(i) ?: continue
                listener.onToolCall(c.optString("id"), c.optString("name"), c.optJSONObject("args") ?: JSONObject())
            }
        }

        if (json.has("goAway")) notifyClosed("session ended by server")
    }

    // ------------------------------------------------------------------ tool schema

    private fun prop(type: String, desc: String): JSONObject =
        JSONObject().put("type", type).put("description", desc)

    private fun fn(name: String, desc: String, props: JSONObject? = null, required: List<String> = emptyList()): JSONObject {
        val o = JSONObject().put("name", name).put("description", desc)
        if (props != null) {
            val params = JSONObject().put("type", "OBJECT").put("properties", props)
            if (required.isNotEmpty()) params.put("required", JSONArray(required))
            o.put("parameters", params)
        }
        return o
    }

    private fun functionDeclarations(): JSONArray = JSONArray()
        .put(
            fn(
                "set_emotion",
                "Update Neha's current mood so her 3D face and body animate to match. Call this with every reply.",
                JSONObject().put(
                    "mood",
                    prop("STRING", "One of HAPPY, SAD, CRYING, ANGRY, SHY").put("enum", JSONArray(listOf("HAPPY", "SAD", "CRYING", "ANGRY", "SHY"))),
                ),
                listOf("mood"),
            ),
        )
        .put(
            fn(
                "open_app",
                "Open an installed app by its name, e.g. YouTube, WhatsApp, PhonePe, Free Fire, Camera, Chrome.",
                JSONObject().put("app_name", prop("STRING", "App name as spoken by the user")),
                listOf("app_name"),
            ),
        )
        .put(
            fn(
                "make_call",
                "Place a phone call to a saved contact (by name) or to a phone number.",
                JSONObject()
                    .put("contact_name", prop("STRING", "Contact name as saved in the phone"))
                    .put("phone_number", prop("STRING", "Phone number, if the user dictated one")),
            ),
        )
        .put(
            fn(
                "send_whatsapp",
                "Open WhatsApp chat with a contact or number with the message typed and press send.",
                JSONObject()
                    .put("contact_name", prop("STRING", "Contact name"))
                    .put("phone_number", prop("STRING", "Phone number, if known"))
                    .put("message", prop("STRING", "Message text to send")),
                listOf("message"),
            ),
        )
        .put(
            fn(
                "perform_screen_action",
                "Control the phone screen: go back/home/recents, open notifications or quick settings, scroll, or tap a visible text.",
                JSONObject()
                    .put(
                        "action",
                        prop("STRING", "back, home, recents, notifications, quick_settings, scroll_up, scroll_down, swipe_up, click_text, type_text, press_enter")
                            .put(
                                "enum",
                                JSONArray(listOf("back", "home", "recents", "notifications", "quick_settings", "scroll_up", "scroll_down", "swipe_up", "click_text", "type_text", "press_enter")),
                            ),
                    )
                    .put("text", prop("STRING", "Visible text/label to tap (click_text) or the words to type (type_text)")),
                listOf("action"),
            ),
        )
        .put(
            fn(
                "character_action",
                "Make your own 3D body move: walk around, run, jump, dance, spin, sit down, stand up, go to your little house, stop, or come back to the usual spot.",
                JSONObject().put(
                    "action",
                    prop("STRING", "walk, run, jump, dance, spin, stop, come_back, sit, stand or go_house")
                        .put("enum", JSONArray(listOf("walk", "run", "jump", "dance", "spin", "stop", "come_back", "sit", "stand", "go_house"))),
                ),
                listOf("action"),
            ),
        )
        .put(
            fn(
                "youtube_search",
                "Search YouTube and (by default) start playing the first result. Use this whenever the user wants to watch/listen to a song, video or anything on YouTube. Works even if YouTube is not open yet.",
                JSONObject()
                    .put("query", prop("STRING", "What to search for, e.g. the song name and artist"))
                    .put("play", prop("BOOLEAN", "true = also play the first video (default)")),
                listOf("query"),
            ),
        )
        .put(fn("read_screen_text", "Read all the text currently visible on the phone screen so you can read it aloud to the user."))
        .put(
            fn(
                "open_url",
                "Open a web address in the browser.",
                JSONObject().put("url", prop("STRING", "Full URL, e.g. https://www.youtube.com")),
                listOf("url"),
            ),
        )
}

/** Captures 16 kHz / 16-bit mono PCM from the mic with no system beep or UI. */
class MicStreamer(private val onChunk: (ByteArray) -> Unit) {
    @Volatile
    private var running = false

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        val minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return false
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBuf, 6400),
            )
        } catch (e: Exception) {
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return false
        }
        // Echo cancellation lets the user interrupt (barge-in) while Neha is speaking through the speaker.
        val effects = ArrayList<android.media.audiofx.AudioEffect>()
        try {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.also { it.enabled = true; effects.add(it) }
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.also { it.enabled = true; effects.add(it) }
            if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(rec.audioSessionId)?.also { it.enabled = true; effects.add(it) }
        } catch (_: Exception) {
        }
        running = true
        rec.startRecording()
        Thread({
            val buf = ByteArray(1280) // 40 ms
            try {
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) onChunk(buf.copyOf(n)) else if (n < 0) break
                }
            } finally {
                try {
                    rec.stop()
                } catch (_: Exception) {
                }
                effects.forEach { try { it.release() } catch (_: Exception) {} }
                rec.release()
            }
        }, "neha-mic").start()
        return true
    }

    fun stop() {
        running = false
    }
}

/** Plays Gemini's 24 kHz PCM reply and reports per-slice loudness (0..1) for lip-sync. */
class PcmPlayer(private val onAmplitude: (Float) -> Unit) {
    private val queue = LinkedBlockingQueue<ByteArray>()
    private val track: AudioTrack
    private val thread: Thread

    @Volatile
    private var running = true

    @Volatile
    private var speaking = false

    init {
        val minBuf = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(24000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(max(minBuf, 4800 * 2))
            .build()
        track.play()
        thread = Thread({
            while (running) {
                val chunk = try {
                    queue.poll(150, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    break
                }
                if (chunk == null) {
                    if (speaking) {
                        speaking = false
                        onAmplitude(0f)
                    }
                    continue
                }
                speaking = true
                var off = 0
                while (off < chunk.size && running) {
                    val len = min(960, chunk.size - off) // 20 ms slices
                    onAmplitude(rms(chunk, off, len))
                    track.write(chunk, off, len)
                    off += len
                }
            }
        }, "neha-pcm-out")
        thread.start()
    }

    private fun rms(b: ByteArray, off: Int, len: Int): Float {
        var sum = 0.0
        var i = off
        val end = off + len - 1
        var n = 0
        while (i < end) {
            val s = ((b[i + 1].toInt() shl 8) or (b[i].toInt() and 0xFF)).toShort().toInt()
            sum += s.toDouble() * s
            n++
            i += 2
        }
        if (n == 0) return 0f
        val r = sqrt(sum / n) / 32768.0
        return min(1f, (r * 5.0).toFloat())
    }

    fun enqueue(pcm: ByteArray) {
        if (running) queue.offer(pcm)
    }

    /** Barge-in: drop everything that has not been played yet. */
    fun flush() {
        queue.clear()
        try {
            track.pause()
            track.flush()
            track.play()
        } catch (_: Exception) {
        }
        speaking = false
        onAmplitude(0f)
    }

    fun release() {
        running = false
        queue.clear()
        thread.interrupt()
        try {
            track.pause()
            track.flush()
        } catch (_: Exception) {
        }
        Thread {
            try {
                thread.join(400)
            } catch (_: Exception) {
            }
            try {
                track.release()
            } catch (_: Exception) {
            }
        }.start()
    }
}
