package com.rajababu.neha

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.speech.SpeechRecognizer
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import java.util.Locale
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/** Dark-glass settings screen. Built in code so there is no layout XML to keep in sync. */
class SettingsActivity : AppCompatActivity() {

    private val accent = 0xFFFF7EB6.toInt()
    private val gold = 0xFFFFC46B.toInt()
    private val green = 0xFF3DDC84.toInt()
    private val red = 0xFFFF5252.toInt()
    private val amber = 0xFFFFC107.toInt()

    private lateinit var s: NehaSettings

    private lateinit var etTime: EditText
    private lateinit var etBattery: EditText
    private lateinit var etUnlock: EditText
    private lateinit var etPin: EditText
    private lateinit var etTorch: EditText
    private lateinit var etTorchResp: EditText
    private lateinit var cbTorch: CheckBox
    private lateinit var etMemory: EditText
    private lateinit var etKey: EditText
    private lateinit var etModel: EditText
    private lateinit var etVoice: EditText
    private lateinit var tvModel: TextView
    private lateinit var swFps: Switch
    private lateinit var btnYaw: Button
    private lateinit var swWake: Switch
    private lateinit var swGoogleStt: Switch
    private lateinit var swOverlay: Switch
    private lateinit var swDirect: Switch
    private lateinit var btnOverlaySize: Button

    private class HealthRow(val dot: View, val status: TextView, val button: Button)

    private val health = LinkedHashMap<String, HealthRow>()

    private val micLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) openAppDetails()
        refreshHealth()
        if (granted) WakeWordService.start(this)
    }

    private val pickModel = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
        }
        readFields(silent = true)
        s.modelUri = uri.toString()
        s.yaw = 0
        Prefs.save(this, s)
        updateModelLabels()
        Toast.makeText(this, "3D मॉडल सेव हो गया", Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        s = Prefs.load(this)
        setContentView(buildContent())
        updateModelLabels()
    }

    override fun onStart() {
        super.onStart()
        NehaCore.activityStarted(this)
    }

    override fun onStop() {
        NehaCore.activityStopped()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshHealth()
    }

    override fun onPause() {
        super.onPause()
        readFields(silent = true)
        Prefs.save(this, s)
    }

    // ------------------------------------------------------------------ UI helpers

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun glass(radiusDp: Int, fill: Int = 0x1FFFFFFF, stroke: Int = 0x33FFFFFF) = GradientDrawable().apply {
        cornerRadius = dp(radiusDp).toFloat()
        setColor(fill)
        setStroke(dp(1), stroke)
    }

    private fun text(t: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        text = t
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun card(parent: LinearLayout, title: String, icon: Int? = null, subtitle: String? = null): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glass(18)
            setPadding(dp(16), dp(14), dp(16), dp(16))
        }
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        if (icon != null) {
            head.addView(
                ImageView(this).apply {
                    setImageResource(icon)
                    setColorFilter(gold)
                },
                LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(10) },
            )
        }
        head.addView(text(title, 17f, Color.WHITE, true))
        c.addView(head)
        if (subtitle != null) {
            c.addView(text(subtitle, 12.5f, 0x99FFFFFF.toInt()).apply { setPadding(0, dp(4), 0, dp(4)) })
        }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(14)
        parent.addView(c, lp)
        return c
    }

    private fun styleEdit(e: EditText, hint: String) {
        e.hint = hint
        e.setTextColor(Color.WHITE)
        e.setHintTextColor(0x66FFFFFF)
        e.textSize = 15f
        e.background = glass(12, 0x22FFFFFF, 0x2EFFFFFF)
        e.setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    /** Row with a coloured icon on the left and an editable field on the right. */
    private fun iconField(parent: LinearLayout, icon: Int, hint: String, value: String, inputType: Int? = null): EditText {
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(
            ImageView(this).apply {
                setImageResource(icon)
                setColorFilter(accent)
                background = glass(12, 0x22FF7EB6, 0x00000000)
                setPadding(dp(8), dp(8), dp(8), dp(8))
            },
            LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(10) },
        )
        val e = EditText(this)
        styleEdit(e, hint)
        e.setText(value)
        if (inputType != null) e.inputType = inputType else e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        row.addView(e, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        parent.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
        return e
    }

    private fun plainField(parent: LinearLayout, hint: String, value: String, inputType: Int): EditText {
        val e = EditText(this)
        styleEdit(e, hint)
        e.setText(value)
        e.inputType = inputType
        parent.addView(e, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
        return e
    }

    private fun glassButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        setTextColor(Color.WHITE)
        background = glass(12, 0x33FF7EB6, 0x66FF7EB6)
        setOnClickListener { onClick() }
    }

    private fun addButton(parent: LinearLayout, b: Button) {
        parent.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply { topMargin = dp(10) })
    }

    // ------------------------------------------------------------------ content

    private fun buildContent(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(32))
        }
        col.addView(text("Neha सेटिंग्स", 26f, Color.WHITE, true))
        col.addView(text("सब कुछ आपके फोन में एन्क्रिप्टेड सेव होता है", 12.5f, 0x99FFFFFF.toInt()))

        // ---- permissions health check
        val hc = card(col, "परमिशन हेल्थ-चेक", subtitle = "हरा = ठीक है, लाल = चालू करना है, पीला = पक्का नहीं पता")
        addHealthRow(hc, "mic", "माइक्रोफोन") { micLauncher.launch(Manifest.permission.RECORD_AUDIO) }
        addHealthRow(hc, "acc", "एक्सेसिबिलिटी सर्विस") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        addHealthRow(hc, "overlay", "Display over other apps") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        addHealthRow(hc, "battery", "बैटरी ऑप्टिमाइज़ेशन छूट") {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
        addHealthRow(hc, "pack", "हुक्म पहचानना (ऑफलाइन हिंदी)") { openSpeechPackSettings() }
        addHealthRow(hc, "tts", "हिंदी आवाज़ (नेहा के बोलने के लिए)") { installTtsVoice() }

        // ---- offline triggers
        val off = card(
            col, "ऑफलाइन ट्रिगर शब्द", R.drawable.ic_mic,
            "इंटरनेट के बिना काम करते हैं। एक से ज़्यादा शब्द कॉमा (,) से अलग करें।",
        )
        etTime = iconField(off, R.drawable.ic_clock, "समय बताने का शब्द (जैसे: टाइम, कितना बजा)", s.timeTrigger)
        etBattery = iconField(off, R.drawable.ic_battery, "बैटरी % बताने का शब्द (जैसे: बैटरी, चार्ज)", s.batteryTrigger)
        etUnlock = iconField(off, R.drawable.ic_lock, "अनलॉक शब्द (जैसे: लॉक खोलो)", s.unlockTrigger)
        etPin = iconField(
            off, R.drawable.ic_lock, "फोन का पिन (4–6 अंक)", s.pin,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
        )
        etPin.filters = arrayOf(InputFilter.LengthFilter(6))
        etTorch = iconField(off, R.drawable.ic_flash, "टॉर्च का शब्द (जैसे: टॉर्च)", s.torchTrigger)
        etTorchResp = plainField(
            off, "(वैकल्पिक) टॉर्च शब्द पर बोलने वाला जवाब", s.torchResponse,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
        )
        cbTorch = CheckBox(this).apply {
            text = "इस शब्द पर टॉर्च ऑन/ऑफ भी करो"
            setTextColor(Color.WHITE)
            isChecked = s.torchToggle
        }
        off.addView(cbTorch)
        swDirect = Switch(this).apply {
            text = "Jarvis जैसा सुनना: माइक की आवाज़ सीधे Gemini को (इंटरनेट + API key हो तब)"
            setTextColor(Color.WHITE)
            isChecked = s.directLive
            setPadding(0, dp(10), 0, 0)
        }
        off.addView(swDirect)
        swGoogleStt = Switch(this).apply {
            text = "Google स्पीच इस्तेमाल करो (सिर्फ़ तब, जब फोन में हिंदी ऑफलाइन पैक हो)"
            setTextColor(Color.WHITE)
            isChecked = s.useGoogleStt
            setPadding(0, dp(10), 0, 0)
            setOnCheckedChangeListener { _, _ -> refreshHealth() }
        }
        off.addView(swGoogleStt)
        off.addView(
            text(
                "बिल्ट-इन ऑफलाइन: आज की तारीख/दिन, जोड़-घटाव-गुणा-भाग, \"7 बजे का अलार्म\", \"5 मिनट का टाइमर\", और नीचे लिखी आपकी निजी जानकारी।",
                12f, 0x99FFFFFF.toInt(),
            ).apply { setPadding(0, dp(8), 0, 0) },
        )

        // ---- memory
        val mem = card(
            col, "मेरा परिचय / Neha's Brain", R.drawable.ic_person,
            "अपना नाम, पिता/अभिभावक का नाम, गाँव/शहर/पता, उम्र, शौक, कुछ भी हिंदी या Hinglish में लिखिए। हर बात नई लाइन में, जैसे \"नाम: राजा बाबू\"।",
        )
        etMemory = plainField(
            mem, "Personal Memory / Neha's Brain", s.memory,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
        )
        etMemory.minLines = 7
        etMemory.gravity = Gravity.TOP

        // ---- online
        val on = card(
            col, "ऑनलाइन (Gemini Live)", R.drawable.ic_cloud,
            "भावनाओं वाली बातचीत और ऐप/कॉल कंट्रोल के लिए। API key aistudio.google.com से मिलती है।",
        )
        etKey = plainField(on, "Gemini API key", s.apiKey, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        etModel = plainField(on, "Live मॉडल का नाम", s.model, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        etVoice = plainField(on, "आवाज़ (Leda, Sulafat, Achernar, Zephyr, Aoede …)", s.voice, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)

        // ---- 3D
        val m3 = card(col, "3D कैरेक्टर", R.drawable.ic_model)
        tvModel = text("", 13f, 0xCCFFFFFF.toInt()).apply { setPadding(0, dp(6), 0, 0) }
        m3.addView(tvModel)
        addButton(m3, glassButton("Select 3D Model (.glb)") { pickModel.launch(arrayOf("*/*")) })
        addButton(m3, glassButton("डिफ़ॉल्ट मॉडल पर लौटें") {
            readFields(silent = true)
            s.modelUri = ""
            s.yaw = Prefs.DEFAULT_MODEL_YAW
            Prefs.save(this, s)
            updateModelLabels()
        })
        btnYaw = glassButton("") {
            readFields(silent = true)
            s.yaw = (s.yaw + 90) % 360
            Prefs.save(this, s)
            updateModelLabels()
        }
        addButton(m3, btnYaw)
        swFps = Switch(this).apply {
            text = "60 FPS (बंद = 30 FPS, फोन कम गर्म होगा)"
            setTextColor(Color.WHITE)
            isChecked = s.fps >= 60
            setPadding(0, dp(12), 0, 0)
        }
        m3.addView(swFps)

        // ---- floating Neha
        val ov = card(
            col, "तैरती Neha (दूसरे ऐप्स के ऊपर)", R.drawable.ic_person,
            "ऐप से बाहर निकलने या YouTube वगैरह खोलने पर छोटी 3D Neha स्क्रीन पर दिखती रहती है। उसे उंगली से खींचकर कहीं भी रखें; एक टैप = बात करना, देर तक दबाना = ऐप खोलना। \"चलो\", \"दौड़ो\", \"कूदो\", \"नाचो\", \"रुको\" बोलकर उसे घुमाइए।",
        )
        swOverlay = Switch(this).apply {
            text = "बाहर भी दिखाओ"
            setTextColor(Color.WHITE)
            isChecked = s.overlayEnabled
            setPadding(0, dp(10), 0, 0)
        }
        ov.addView(swOverlay)
        btnOverlaySize = glassButton("") {
            readFields(silent = true)
            s.overlaySize = when {
                s.overlaySize < 130 -> 150
                s.overlaySize < 170 -> 200
                else -> 110
            }
            Prefs.save(this, s)
            updateModelLabels()
        }
        addButton(ov, btnOverlaySize)

        // ---- wake word
        val wk = card(col, "हैंड्स-फ्री वेक-वर्ड", R.drawable.ic_mic, "फोन से दूर से \"नेहा\" बोलिए, स्क्रीन जागेगी और Neha सुनने लगेगी।")
        swWake = Switch(this).apply {
            text = "\"नेहा\" सुनते रहो (बैकग्राउंड सर्विस)"
            setTextColor(Color.WHITE)
            isChecked = s.wakeEnabled
            setPadding(0, dp(10), 0, 0)
            setOnCheckedChangeListener { _, checked ->
                s.wakeEnabled = checked
                Prefs.save(this@SettingsActivity, s.also { readFields(silent = true); it.wakeEnabled = checked })
                if (checked) {
                    if (ContextCompat.checkSelfPermission(this@SettingsActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        WakeWordService.start(this@SettingsActivity)
                    } else micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                } else WakeWordService.start(this@SettingsActivity) // keeps the floating Neha alive
            }
        }
        wk.addView(swWake)
        addButton(wk, glassButton("Home बटन असिस्टेंट के रूप में Neha चुनें") {
            try {
                startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        })

        // ---- save
        addButton(col, glassButton("सेव करें") {
            readFields(silent = false)
            Prefs.save(this, s)
            Toast.makeText(this, "सेव हो गया ✔", Toast.LENGTH_SHORT).show()
            finish()
        }.apply { background = glass(14, 0x66FF7EB6, 0xAAFF7EB6.toInt()); setTypeface(typeface, Typeface.BOLD) })

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(0xFF05030D.toInt())
            addView(col)
        }
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(0, b.top, 0, b.bottom)
            insets
        }
        return scroll
    }

    private fun addHealthRow(parent: LinearLayout, key: String, title: String, onFix: () -> Unit) {
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val dot = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(amber) }
        }
        row.addView(dot, LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(10) })
        val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(text(title, 14.5f))
        val status = text("…", 12f, 0x99FFFFFF.toInt())
        labels.addView(status)
        row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val b = Button(this).apply {
            text = "चालू करें"
            isAllCaps = false
            textSize = 12f
            setTextColor(Color.WHITE)
            background = glass(10, 0x33FF7EB6, 0x66FF7EB6)
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { onFix() }
        }
        row.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)))
        parent.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
        health[key] = HealthRow(dot, status, b)
    }

    private fun setHealth(key: String, ok: Boolean?, label: String) {
        val r = health[key] ?: return
        val color = when (ok) {
            true -> green
            false -> red
            null -> amber
        }
        (r.dot.background as GradientDrawable).setColor(color)
        r.status.text = label
        r.button.visibility = if (ok == true) View.GONE else View.VISIBLE
    }

    private fun refreshHealth() {
        val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        setHealth("mic", mic, if (mic) "अनुमति मिली हुई है" else "अनुमति नहीं मिली")

        val acc = NehaAccessibilityService.isEnabled(this)
        setHealth("acc", acc, if (acc) "चालू है" else "बंद है, अनलॉक/स्क्रीन कंट्रोल के लिए चालू करें")

        val ov = Settings.canDrawOverlays(this)
        setHealth("overlay", ov, if (ov) "अनुमति मिली हुई है" else "बंद है, बैकग्राउंड से Neha खोलने के लिए चाहिए")

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val bat = pm.isIgnoringBatteryOptimizations(packageName)
        setHealth("battery", bat, if (bat) "छूट मिली हुई है" else "सिस्टम सर्विस को बंद कर सकता है")

        if (swGoogleStt.isChecked) {
            checkSpeechPack()
        } else {
            setHealth("pack", true, "ऐप के अंदर वाला हिंदी मॉडल चल रहा है, कुछ डाउनलोड नहीं करना")
        }
        checkTts()
    }

    private fun checkTts() {
        var engine: TextToSpeech? = null
        engine = TextToSpeech(this) { status ->
            runOnUiThread {
                if (status == TextToSpeech.SUCCESS) {
                    val r = engine?.isLanguageAvailable(Locale("hi", "IN")) ?: TextToSpeech.LANG_NOT_SUPPORTED
                    val ok = r >= TextToSpeech.LANG_AVAILABLE
                    setHealth("tts", ok, if (ok) "हिंदी आवाज़ मौजूद है" else "हिंदी आवाज़ नहीं है; जवाब स्क्रीन पर लिखे दिखेंगे, बटन से आवाज़ जोड़ें")
                } else {
                    setHealth("tts", null, "आवाज़ इंजन चालू नहीं हो पाया")
                }
                engine?.shutdown()
            }
        }
    }

    private fun installTtsVoice() {
        val tries = listOf(
            Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA),
            Intent("com.android.settings.TTS_SETTINGS"),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (i in tries) {
            try {
                startActivity(i)
                return
            } catch (_: Exception) {
            }
        }
    }

    private fun checkSpeechPack() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                val rec = SpeechRecognizer.createSpeechRecognizer(this)
                val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                rec.checkRecognitionSupport(i, mainExecutor, object : RecognitionSupportCallback {
                    override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                        val ok = recognitionSupport.installedOnDeviceLanguages.any { it.startsWith("hi", ignoreCase = true) }
                        setHealth("pack", ok, if (ok) "हिंदी ऑफलाइन पैक इंस्टॉल है" else "इंस्टॉल नहीं है")
                        rec.destroy()
                    }

                    override fun onError(error: Int) {
                        setHealth("pack", null, "पता नहीं चल पाया, Google app में जाँचें")
                        rec.destroy()
                    }
                })
                return
            } catch (_: Exception) {
            }
        }
        setHealth("pack", null, "इस Android वर्ज़न पर जाँच नहीं हो सकती, Google app > Settings > Voice > Offline speech में Hindi डाउनलोड करें")
    }

    private fun openSpeechPackSettings() {
        val tries = listOf(
            Intent().setClassName(
                "com.google.android.googlequicksearchbox",
                "com.google.android.voicesearch.greco3.languagepack.InstallActivity",
            ),
            Intent("android.settings.VOICE_INPUT_SETTINGS"),
            Intent(Settings.ACTION_LOCALE_SETTINGS),
        )
        for (i in tries) {
            try {
                startActivity(i)
                return
            } catch (_: Exception) {
            }
        }
        Toast.makeText(this, "Google app > Settings > Voice > Offline speech recognition > Hindi", Toast.LENGTH_LONG).show()
    }

    private fun openAppDetails() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------------------ state <-> fields

    private fun updateModelLabels() {
        val custom = s.modelUri.isNotBlank()
        tvModel.text = if (custom) "चुना हुआ मॉडल: ${displayName(Uri.parse(s.modelUri))}" else "डिफ़ॉल्ट मॉडल (character.glb)"
        btnYaw.text = "मॉडल का रुख घुमाएँ (अभी ${s.yaw % 360}°)"
        btnOverlaySize.text = "तैरती Neha का आकार बदलें (अभी ${s.overlaySize})"
    }

    private fun displayName(uri: Uri): String = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment ?: "model.glb"
    } catch (e: Exception) {
        uri.lastPathSegment ?: "model.glb"
    }

    private fun readFields(silent: Boolean) {
        s.timeTrigger = etTime.text.toString().ifBlank { Prefs.DEF_TIME }
        s.batteryTrigger = etBattery.text.toString().ifBlank { Prefs.DEF_BATTERY }
        s.unlockTrigger = etUnlock.text.toString().ifBlank { Prefs.DEF_UNLOCK }
        s.torchTrigger = etTorch.text.toString().ifBlank { Prefs.DEF_TORCH }
        s.torchResponse = etTorchResp.text.toString()
        s.torchToggle = cbTorch.isChecked
        s.memory = etMemory.text.toString()
        s.apiKey = etKey.text.toString().trim()
        s.model = etModel.text.toString().trim().ifBlank { Prefs.DEF_MODEL }
        s.voice = etVoice.text.toString().trim().ifBlank { Prefs.DEF_VOICE }
        s.fps = if (swFps.isChecked) 60 else 30
        s.wakeEnabled = swWake.isChecked
        s.useGoogleStt = swGoogleStt.isChecked
        s.directLive = swDirect.isChecked
        s.overlayEnabled = swOverlay.isChecked

        val pin = etPin.text.toString().trim()
        if (pin.isEmpty() || Regex("\\d{4,6}").matches(pin)) {
            s.pin = pin
        } else if (!silent) {
            Toast.makeText(this, "पिन 4 से 6 अंकों का होना चाहिए, पुराना पिन रखा गया", Toast.LENGTH_LONG).show()
        }
    }
}
