package com.rajababu.neha

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** Snapshot of everything the user can configure. */
data class NehaSettings(
    var timeTrigger: String = Prefs.DEF_TIME,
    var batteryTrigger: String = Prefs.DEF_BATTERY,
    var unlockTrigger: String = Prefs.DEF_UNLOCK,
    var pin: String = "",
    var torchTrigger: String = Prefs.DEF_TORCH,
    var torchResponse: String = "",
    var torchToggle: Boolean = true,
    var memory: String = "",
    var apiKey: String = "",
    var model: String = Prefs.DEF_MODEL,
    var voice: String = Prefs.DEF_VOICE,
    var modelUri: String = "",
    var fps: Int = 30,
    /** Model facing rotation in degrees. 270 (= -90) is what the bundled character.glb needs. */
    var yaw: Int = Prefs.DEFAULT_MODEL_YAW,
    var wakeEnabled: Boolean = true,
    /** false = understand commands with the bundled Vosk Hindi model (no Google pack needed). */
    var useGoogleStt: Boolean = false,
    var directLive: Boolean = true,
    var callName: String = "",
    var updateUrl: String = UpdateChecker.DEFAULT_URL,
    var autoUpdate: Boolean = true,
    var instagram: String = "",
    var youtube: String = "",
    var siteUrl: String = "",
    var batLow: Boolean = true,
    var bat50: Boolean = true,
    var bat100: Boolean = true,
    /** Show the floating Neha over other apps. */
    var overlayEnabled: Boolean = true,
    /** Width of the floating Neha window in dp. */
    var overlaySize: Int = 150,
)

/** All settings live in EncryptedSharedPreferences (AES-256), falling back to plain prefs only if the Keystore fails. */
object Prefs {
    const val DEF_TIME = "टाइम, कितना बजा, समय क्या हुआ, time"
    const val DEF_BATTERY = "बैटरी, चार्ज, battery"
    const val DEF_UNLOCK = "लॉक खोलो, अनलॉक, unlock"
    const val DEF_TORCH = "टॉर्च, torch, flashlight"
    const val DEF_MODEL = "gemini-4-live"

    /** Retired / superseded Live model ids: a saved value matching one of these is upgraded to DEF_MODEL. */
    private val OLD_MODELS = setOf(
        "gemini-2.5-flash-native-audio-preview",
        "gemini-2.5-flash-native-audio-preview-09-2025",
        "gemini-2.5-flash-native-audio-preview-12-2025",
        "gemini-3.1-flash-live-preview",
        "gemini-3.8-live",
    )
    const val DEF_VOICE = "Leda"
    private val OLD_VOICES = setOf("Aoede", "Kore")
    const val DEFAULT_MODEL_YAW = 270

    private const val FILE = "neha_secure_prefs"

    @Volatile
    private var cached: SharedPreferences? = null

    private fun sp(ctx: Context): SharedPreferences {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val app = ctx.applicationContext
            val created = try {
                val key = MasterKey.Builder(app).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
                EncryptedSharedPreferences.create(
                    app, FILE, key,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                )
            } catch (e: Exception) {
                app.getSharedPreferences(FILE + "_fallback", Context.MODE_PRIVATE)
            }
            cached = created
            return created
        }
    }

    fun load(ctx: Context): NehaSettings {
        val p = sp(ctx)
        return NehaSettings(
            timeTrigger = p.getString("time_trigger", DEF_TIME) ?: DEF_TIME,
            batteryTrigger = p.getString("battery_trigger", DEF_BATTERY) ?: DEF_BATTERY,
            unlockTrigger = p.getString("unlock_trigger", DEF_UNLOCK) ?: DEF_UNLOCK,
            pin = p.getString("pin", "") ?: "",
            torchTrigger = p.getString("torch_trigger", DEF_TORCH) ?: DEF_TORCH,
            torchResponse = p.getString("torch_response", "") ?: "",
            torchToggle = p.getBoolean("torch_toggle", true),
            memory = p.getString("memory", "") ?: "",
            apiKey = p.getString("api_key", "") ?: "",
            model = (p.getString("model", DEF_MODEL) ?: DEF_MODEL).trim().removePrefix("models/")
                .let { if (it.isBlank() || it in OLD_MODELS) DEF_MODEL else it },
            voice = (p.getString("voice", DEF_VOICE) ?: DEF_VOICE).let { if (it.isBlank() || it in OLD_VOICES) DEF_VOICE else it },
            modelUri = p.getString("model_uri", "") ?: "",
            fps = p.getInt("fps", 30),
            yaw = p.getInt("yaw", DEFAULT_MODEL_YAW),
            wakeEnabled = p.getBoolean("wake_enabled", true),
            useGoogleStt = p.getBoolean("use_google_stt", false),
            directLive = p.getBoolean("direct_live", true),
            callName = p.getString("call_name", "") ?: "",
            updateUrl = p.getString("update_url", UpdateChecker.DEFAULT_URL) ?: UpdateChecker.DEFAULT_URL,
            autoUpdate = p.getBoolean("auto_update", true),
            instagram = p.getString("instagram", "") ?: "",
            youtube = p.getString("youtube", "") ?: "",
            siteUrl = p.getString("site_url", "") ?: "",
            batLow = p.getBoolean("bat_low", true),
            bat50 = p.getBoolean("bat_50", true),
            bat100 = p.getBoolean("bat_100", true),
            overlayEnabled = p.getBoolean("overlay_enabled", true),
            overlaySize = p.getInt("overlay_size", 150),
        )
    }

    fun save(ctx: Context, s: NehaSettings) {
        sp(ctx).edit()
            .putString("time_trigger", s.timeTrigger)
            .putString("battery_trigger", s.batteryTrigger)
            .putString("unlock_trigger", s.unlockTrigger)
            .putString("pin", s.pin)
            .putString("torch_trigger", s.torchTrigger)
            .putString("torch_response", s.torchResponse)
            .putBoolean("torch_toggle", s.torchToggle)
            .putString("memory", s.memory)
            .putString("api_key", s.apiKey)
            .putString("model", s.model)
            .putString("voice", s.voice)
            .putString("model_uri", s.modelUri)
            .putInt("fps", s.fps)
            .putInt("yaw", s.yaw)
            .putBoolean("wake_enabled", s.wakeEnabled)
            .putBoolean("use_google_stt", s.useGoogleStt)
            .putBoolean("direct_live", s.directLive)
            .putString("call_name", s.callName)
            .putString("update_url", s.updateUrl)
            .putBoolean("auto_update", s.autoUpdate)
            .putString("instagram", s.instagram)
            .putString("youtube", s.youtube)
            .putString("site_url", s.siteUrl)
            .putBoolean("bat_low", s.batLow)
            .putBoolean("bat_50", s.bat50)
            .putBoolean("bat_100", s.bat100)
            .putBoolean("overlay_enabled", s.overlayEnabled)
            .putInt("overlay_size", s.overlaySize)
            .apply()
    }
}
