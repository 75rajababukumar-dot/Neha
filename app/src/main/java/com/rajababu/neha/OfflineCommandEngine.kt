package com.rajababu.neha

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.BatteryManager
import android.provider.AlarmClock
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor

/**
 * Everything Neha can do with zero internet:
 *  1. the 4 user-defined triggers (time / battery / unlock / torch),
 *  2. personal-memory questions (name, father, address, age, hobbies),
 *  3. built-in utilities (date/day, math, alarm, timer).
 *
 * [handle] returns null when nothing matched, so the caller routes the utterance to Gemini Live.
 */
class OfflineCommandEngine(private val ctx: Context) {

    /** [speech] is spoken with offline Hindi TTS. [unlock] asks the activity to run the PIN-unlock flow. */
    data class Outcome(val speech: String, val unlock: Boolean = false, val action: String? = null)

    private val cameraManager = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val torchId: String? = findTorchCamera()

    @Volatile
    private var torchOn = false

    init {
        try {
            cameraManager.registerTorchCallback(object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                    if (cameraId == torchId) torchOn = enabled
                }
            }, null)
        } catch (_: Exception) {
        }
    }

    fun handle(raw: String): Outcome? {
        val s = Prefs.load(ctx)
        val text = normalize(raw)
        if (text.isBlank()) return null

        // --- explicit utilities first so "टाइमर" never collides with the "टाइम" trigger ---
        tryAlarm(text)?.let { return it }
        tryTimer(text)?.let { return it }

        // --- the 4 user-defined triggers ---
        if (matches(text, s.unlockTrigger)) return handleUnlock(s)
        if (matches(text, s.torchTrigger)) return handleTorch(s)
        if (matches(text, s.batteryTrigger)) return Outcome(batterySpeech())
        if (matches(text, s.timeTrigger)) return Outcome(timeSpeech())

        // --- character movement (walk / run / jump / dance / spin / stop) and floating window ---
        tryMotion(text)?.let { return it }

        // --- personal memory ---
        memoryAnswer(text, s.memory)?.let { return Outcome(it) }

        // --- other offline utilities ---
        tryDate(text)?.let { return Outcome(it) }
        tryMath(text)?.let { return Outcome(it) }

        return null
    }

    // ------------------------------------------------------------------ triggers

    private fun handleUnlock(s: NehaSettings): Outcome {
        if (s.pin.length !in 4..6) {
            return Outcome("पहले सेटिंग्स में अपना चार से छह अंकों का पिन सेव कीजिए।")
        }
        if (!NehaAccessibilityService.isEnabled(ctx)) {
            return Outcome("अनलॉक करने के लिए सेटिंग्स में एक्सेसिबिलिटी सर्विस चालू कीजिए।")
        }
        return Outcome("ठीक है, फोन अनलॉक कर रही हूँ।", unlock = true)
    }

    private fun handleTorch(s: NehaSettings): Outcome {
        var spoken = ""
        if (s.torchToggle) {
            val id = torchId ?: return Outcome("इस फोन में टॉर्च नहीं मिली।")
            val target = !torchOn
            try {
                cameraManager.setTorchMode(id, target)
                torchOn = target
                spoken = if (target) "टॉर्च चालू कर दी।" else "टॉर्च बंद कर दी।"
            } catch (e: CameraAccessException) {
                return Outcome("टॉर्च अभी इस्तेमाल नहीं हो पा रही।")
            } catch (e: Exception) {
                return Outcome("टॉर्च चलाने में दिक्कत आई।")
            }
        }
        if (s.torchResponse.isNotBlank()) spoken = s.torchResponse.trim()
        if (spoken.isBlank()) spoken = "ठीक है।"
        return Outcome(spoken)
    }

    private fun findTorchCamera(): String? = try {
        cameraManager.cameraIdList.firstOrNull { id ->
            val c = cameraManager.getCameraCharacteristics(id)
            c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: cameraManager.cameraIdList.firstOrNull { id ->
            cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
    } catch (e: Exception) {
        null
    }

    private fun batterySpeech(): String {
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        var pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (pct <= 0) {
            val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            if (level >= 0) pct = level * 100 / scale
        }
        val status = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        return "बैटरी $pct प्रतिशत है" + if (charging) " और फोन चार्ज हो रहा है।" else "।"
    }

    private fun timeSpeech(): String {
        val now = Date()
        val h24 = SimpleDateFormat("H", Locale.US).format(now).toInt()
        val min = SimpleDateFormat("m", Locale.US).format(now).toInt()
        val h12 = SimpleDateFormat("h", Locale.US).format(now).toInt()
        val period = when (h24) {
            in 4..11 -> "सुबह"
            in 12..15 -> "दोपहर"
            in 16..19 -> "शाम"
            else -> "रात"
        }
        return if (min == 0) "अभी $period के $h12 बजे हैं।" else "अभी $period के $h12 बजकर $min मिनट हुए हैं।"
    }

    // ------------------------------------------------------------------ character movement

    private class Motion(val action: String, val words: List<String>, val reply: String)

    private val motions = listOf(
        Motion("hide_overlay", listOf("छुप जाओ", "छिप जाओ", "छुप जा", "hide"), "ठीक है, छिप जाती हूँ। बुलाना हो तो ऐप खोल लेना।"),
        Motion("show_overlay", listOf("बाहर आओ", "सामने आओ", "दिखाई दो", "show"), "लो, आ गई!"),
        Motion("go_house", listOf("घर जाओ", "घर चलो", "घर में जाओ", "अपने घर जाओ"), "ठीक है, अपने घर जा रही हूँ।"),
        Motion("sit", listOf("बैठो", "बैठ जाओ", "बैठ जा", "बैठ", "sit"), "ठीक है, बैठ गई।"),
        Motion("stand", listOf("खड़ी हो जाओ", "खड़े हो जाओ", "उठो", "खड़ी हो", "उठ जाओ", "stand"), "लो, खड़ी हो गई।"),
        Motion("come_back", listOf("वापस आओ", "यहाँ आओ", "यहां आओ", "इधर आओ"), "आ गई।"),
        Motion("run", listOf("दौड़ो", "दौड़", "भागो", "भाग", "run"), "देखो, दौड़ रही हूँ!"),
        Motion("jump", listOf("कूदो", "कूद", "उछलो", "jump"), "ये लो, कूद गई!"),
        Motion("dance", listOf("नाचो", "नाच", "डांस", "dance"), "लो, नाच रही हूँ!"),
        Motion("spin", listOf("गोल घूमो", "घूम जाओ", "चक्कर लगाओ", "घूमो", "spin"), "घूम रही हूँ!"),
        Motion("stop", listOf("रुको", "रुक जाओ", "रुक", "ठहरो", "stop"), "रुक गई।"),
        Motion("walk", listOf("चलो", "चल", "टहलो", "टहल", "walk"), "ठीक है, टहल रही हूँ।"),
    )

    /** Only short phrases count ("नेहा चलो"), so "चलो यूट्यूब खोलो" still goes to the app command. */
    private fun tryMotion(t: String): Outcome? {
        if (t.split(' ').size > 3) return null
        val padded = " $t "
        for (m in motions) {
            if (m.words.any { padded.contains(" $it ") }) return Outcome(m.reply, action = m.action)
        }
        return null
    }

    // ------------------------------------------------------------------ date / day

    private val months = arrayOf(
        "जनवरी", "फ़रवरी", "मार्च", "अप्रैल", "मई", "जून",
        "जुलाई", "अगस्त", "सितंबर", "अक्टूबर", "नवंबर", "दिसंबर",
    )
    private val days = arrayOf("रविवार", "सोमवार", "मंगलवार", "बुधवार", "गुरुवार", "शुक्रवार", "शनिवार")

    private fun tryDate(t: String): String? {
        val dateWords = listOf("तारीख", "तारिख", "date", "आज कौन सा दिन", "कौन सा दिन", "कौन सी तारीख", "which day", "what day", "आज का दिन", "दिनांक")
        if (dateWords.none { t.contains(it) }) return null
        val c = Calendar.getInstance()
        val day = days[c.get(Calendar.DAY_OF_WEEK) - 1]
        val d = c.get(Calendar.DAY_OF_MONTH)
        val m = months[c.get(Calendar.MONTH)]
        val y = c.get(Calendar.YEAR)
        return "आज $day है, और तारीख $d $m $y है।"
    }

    // ------------------------------------------------------------------ math

    private val hindiNumbers = mapOf(
        "शून्य" to "0", "ज़ीरो" to "0", "zero" to "0",
        "एक" to "1", "one" to "1", "दो" to "2", "two" to "2", "तीन" to "3", "three" to "3",
        "चार" to "4", "four" to "4", "पांच" to "5", "पाँच" to "5", "five" to "5",
        "छह" to "6", "छः" to "6", "छे" to "6", "six" to "6", "सात" to "7", "seven" to "7",
        "आठ" to "8", "eight" to "8", "नौ" to "9", "nine" to "9", "दस" to "10", "ten" to "10",
        "ग्यारह" to "11", "बारह" to "12", "तेरह" to "13", "चौदह" to "14", "पंद्रह" to "15",
        "सोलह" to "16", "सत्रह" to "17", "अठारह" to "18", "उन्नीस" to "19", "बीस" to "20",
        "तीस" to "30", "चालीस" to "40", "पचास" to "50", "साठ" to "60", "सौ" to "100",
    )

    private fun numberWordsToDigits(t: String): String =
        t.split(' ').joinToString(" ") { hindiNumbers[it] ?: it }

    private fun tryMath(t0: String): String? {
        var t = " " + numberWordsToDigits(t0) + " "
        val ops = listOf(
            Regex("\\s(plus|add)\\s|\\sजमा\\s|\\sप्लस\\s|\\sजोड़\\s|\\sजोड़ो\\s") to " + ",
            Regex("\\s(minus|subtract)\\s|\\sमाइनस\\s|\\sघटा\\s|\\sघटाओ\\s") to " - ",
            Regex("\\s(times|multiplied by|multiply|into|x)\\s|\\sगुणा\\s|\\sइनटू\\s") to " * ",
            Regex("\\s(divided by|divide|by)\\s|\\sभाग\\s|\\sबाई\\s") to " / ",
        )
        for ((re, sym) in ops) t = re.replace(t, sym)
        val m = Regex("\\d+(?:\\.\\d+)?(?:\\s*[+\\-*/]\\s*\\d+(?:\\.\\d+)?)+").find(t) ?: return null
        val tokens = Regex("\\d+(?:\\.\\d+)?|[+\\-*/]").findAll(m.value).map { it.value }.toList()
        val value = try {
            evaluate(tokens)
        } catch (e: ArithmeticException) {
            return "शून्य से भाग नहीं हो सकता।"
        } catch (e: Exception) {
            return null
        }
        return "जवाब ${format(value)} है।"
    }

    private fun evaluate(tokens: List<String>): Double {
        // pass 1: * and /
        val nums = ArrayList<Double>()
        val ops = ArrayList<String>()
        nums.add(tokens[0].toDouble())
        var i = 1
        while (i < tokens.size) {
            val op = tokens[i]
            val n = tokens[i + 1].toDouble()
            when (op) {
                "*" -> nums[nums.size - 1] = nums.last() * n
                "/" -> {
                    if (n == 0.0) throw ArithmeticException("div0")
                    nums[nums.size - 1] = nums.last() / n
                }
                else -> {
                    ops.add(op)
                    nums.add(n)
                }
            }
            i += 2
        }
        // pass 2: + and -
        var result = nums[0]
        for (k in ops.indices) result = if (ops[k] == "+") result + nums[k + 1] else result - nums[k + 1]
        return result
    }

    private fun format(v: Double): String =
        if (v == floor(v) && abs(v) < 1e15) v.toLong().toString()
        else String.format(Locale.US, "%.4f", v).trimEnd('0').trimEnd('.')

    // ------------------------------------------------------------------ alarm / timer

    private fun tryAlarm(t0: String): Outcome? {
        if (!(t0.contains("अलार्म") || t0.contains("alarm") || t0.contains("अलारम"))) return null
        val t = numberWordsToDigits(t0)
        val m = Regex("(\\d{1,2})(?::(\\d{2}))?").find(t)
            ?: return Outcome("किस समय का अलार्म लगाना है? जैसे, सुबह सात बजे का अलार्म।")
        var h = m.groupValues[1].toInt()
        val min = m.groupValues[2].ifEmpty { "0" }.toInt()
        val pm = listOf("शाम", "रात", "दोपहर", "pm", "p m", "evening", "night", "afternoon").any { t.contains(it) }
        val am = listOf("सुबह", "am", "a m", "morning").any { t.contains(it) }
        if (pm && h < 12) h += 12
        if (am && h == 12) h = 0
        if (h > 23 || min > 59) return Outcome("समय ठीक से समझ नहीं आया, दोबारा बताइए।")
        return try {
            ctx.startActivity(
                Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, h)
                    .putExtra(AlarmClock.EXTRA_MINUTES, min)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            Outcome("ठीक है, अलार्म $h बजकर $min मिनट पर लगा दिया।")
        } catch (e: Exception) {
            Outcome("अलार्म ऐप नहीं मिला।")
        }
    }

    private fun tryTimer(t0: String): Outcome? {
        if (!(t0.contains("टाइमर") || t0.contains("timer") || t0.contains("टाईमर"))) return null
        val t = numberWordsToDigits(t0)
        val m = Regex("(\\d+)\\s*(घंटे|घंटा|hour|hours|मिनट|minute|minutes|min|सेकंड|सेकेंड|second|seconds|sec)").find(t)
            ?: return Outcome("कितनी देर का टाइमर लगाऊँ? जैसे, पाँच मिनट का टाइमर।")
        val n = m.groupValues[1].toInt()
        val unit = m.groupValues[2]
        val seconds = when {
            unit.startsWith("घंट") || unit.startsWith("hour") -> n * 3600
            unit.startsWith("मिनट") || unit.startsWith("min") -> n * 60
            else -> n
        }
        return try {
            ctx.startActivity(
                Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            Outcome("ठीक है, $n ${m.groupValues[2]} का टाइमर चालू कर दिया।")
        } catch (e: Exception) {
            Outcome("टाइमर ऐप नहीं मिला।")
        }
    }

    // ------------------------------------------------------------------ personal memory

    private val fatherWords = listOf("पिता", "पापा", "पिताजी", "पिता जी", "बाप", "father", "papa", "dad", "guardian", "अभिभावक", "संरक्षक")
    private val motherWords = listOf("माता", "मम्मी", "मां", "माँ", "mother", "mom", "mummy")
    private val nameQ = listOf("मेरा नाम", "मेरे नाम", "my name", "who am i", "मैं कौन", "मेरा परिचय", "about me", "मेरे बारे")
    private val addrQ = listOf("पता", "address", "कहाँ रहता", "कहां रहता", "कहाँ रहती", "कहां रहती", "कहाँ रहते", "कहां रहते", "गांव", "गाँव", "शहर", "village", "city", "where do i live", "मैं कहाँ", "मैं कहां")
    private val ageQ = listOf("उम्र", "आयु", "age", "कितने साल", "कितने वर्ष", "how old")
    private val hobbyQ = listOf("शौक", "हॉबी", "hobby", "hobbies", "पसंद")

    private fun memoryAnswer(t: String, memory: String): String? {
        val q = " $t "
        val isFather = fatherWords.any { q.contains(it) } && listOf("नाम", "name", "कौन", "who").any { q.contains(it) }
        val isMother = motherWords.any { q.contains(it) } && listOf("नाम", "name", "कौन", "who").any { q.contains(it) }
        val isName = !isFather && !isMother && nameQ.any { q.contains(it) }
        val isAddr = addrQ.any { q.contains(it) } && listOf("मेरा", "मेरे", "my", "मैं", "i ").any { q.contains(it) }
        val isAge = ageQ.any { q.contains(it) } && listOf("मेरी", "मेरा", "my", "मैं", "i ").any { q.contains(it) }
        val isHobby = hobbyQ.any { q.contains(it) } && listOf("मेरे", "मेरा", "my", "मैं", "i ").any { q.contains(it) }
        if (!(isFather || isMother || isName || isAddr || isAge || isHobby)) return null

        if (memory.isBlank()) {
            return "मेरी याददाश्त में अभी आपकी कोई जानकारी नहीं है। सेटिंग्स में नेहा के ब्रेन में लिख दीजिए।"
        }
        val lines = memory.lines().map { it.trim() }.filter { it.isNotEmpty() }

        fun pick(keys: List<String>, exclude: List<String> = emptyList()): String? =
            lines.firstOrNull { line ->
                val l = line.lowercase(Locale.ROOT)
                keys.any { l.contains(it) } && exclude.none { l.contains(it) }
            }

        fun value(line: String): String {
            val idx = line.indexOfFirst { it == ':' || it == '-' || it == '=' || it == '–' }
            return if (idx in 1 until line.length - 1) line.substring(idx + 1).trim() else line
        }

        val missing = "यह जानकारी मुझे आपकी याददाश्त में नहीं मिली। सेटिंग्स में जोड़ दीजिए।"
        return when {
            isFather -> pick(fatherWords)?.let { "आपके पिता का नाम ${value(it)} है।" } ?: missing
            isMother -> pick(motherWords)?.let { "आपकी माता का नाम ${value(it)} है।" } ?: missing
            isName -> pick(listOf("नाम", "name"), fatherWords + motherWords)?.let { "आपका नाम ${value(it)} है।" } ?: missing
            isAddr -> pick(listOf("पता", "address", "गांव", "गाँव", "शहर", "village", "city", "जिला", "district", "निवास", "रहता", "रहती", "रहते"))
                ?.let { "आप ${value(it)} में रहते हैं।" } ?: missing
            isAge -> pick(listOf("उम्र", "आयु", "age", "साल", "years"))?.let { "आपकी उम्र ${value(it)} है।" } ?: missing
            else -> pick(listOf("शौक", "hobby", "hobbies", "पसंद"))?.let { "आपके शौक हैं, ${value(it)}।" } ?: missing
        }
    }

    // ------------------------------------------------------------------ text helpers

    private fun devanagariDigits(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) sb.append(if (c in '०'..'९') ('0' + (c - '०')) else c)
        return sb.toString()
    }

    private fun normalize(raw: String): String {
        var s = raw.replace('×', '*').replace('÷', '/').lowercase(Locale.ROOT)
        s = devanagariDigits(s)
        s = s.replace(Regex("[^\\p{L}\\p{M}\\p{N}+\\-*/:. ]"), " ")
        s = s.replace(Regex("\\s+"), " ").trim()
        // drop the wake word if the recogniser kept it at the start
        s = s.removePrefix("नेहा ").removePrefix("neha ").trim()
        return s
    }

    /** True when any comma/newline separated keyword from [triggers] appears as whole words in [text]. */
    private fun matches(text: String, triggers: String): Boolean {
        val padded = " $text "
        return triggers.split(',', '\n', '|', ';')
            .map { normalize(it) }
            .filter { it.isNotBlank() }
            .any { padded.contains(" $it ") }
    }
}
