package com.rajababu.neha

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.Locale

/** Runs the Gemini function calls on the phone and returns a JSON result for the model. */
class ToolExecutor(
    private val ctx: Context,
    private val onEmotion: (Emotion) -> Unit,
    private val onCharacter: (String) -> Boolean = { false },
) {
    private val main = Handler(Looper.getMainLooper())

    fun execute(name: String, args: JSONObject): JSONObject = try {
        when (name) {
            "set_emotion" -> setEmotion(args)
            "open_app" -> openApp(args.optString("app_name"))
            "make_call" -> makeCall(args.optString("contact_name"), args.optString("phone_number"))
            "send_whatsapp" -> sendWhatsapp(args.optString("contact_name"), args.optString("phone_number"), args.optString("message"))
            "perform_screen_action" -> screenAction(args.optString("action"), args.optString("text"))
            "read_screen_text" -> readScreen()
            "open_url" -> openUrl(args.optString("url"))
            "youtube_search" -> youtubeSearch(args.optString("query"), args.optBoolean("play", true))
            "character_action" -> characterAction(args.optString("action"))
            else -> err("unknown tool $name")
        }
    } catch (e: Exception) {
        err(e.message ?: "tool failed")
    }

    private fun ok(vararg kv: Pair<String, Any>): JSONObject {
        val o = JSONObject().put("ok", true)
        kv.forEach { o.put(it.first, it.second) }
        return o
    }

    private fun err(msg: String) = JSONObject().put("ok", false).put("error", msg)

    private fun launch(i: Intent) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
    }

    // ------------------------------------------------------------------ set_emotion

    private fun setEmotion(a: JSONObject): JSONObject {
        val e = Emotion.from(a.optString("mood")) ?: return err("mood must be HAPPY, SAD, CRYING, ANGRY or SHY")
        main.post { onEmotion(e) }
        return ok("mood" to e.name)
    }

    // ------------------------------------------------------------------ character_action

    private fun characterAction(action: String): JSONObject {
        var done = false
        val latch = java.util.concurrent.CountDownLatch(1)
        main.post {
            done = onCharacter(action)
            latch.countDown()
        }
        latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
        return if (done) ok("action" to action) else err("action must be walk, run, jump, dance, spin, stop, come_back, sit, stand or go_house")
    }

    // ------------------------------------------------------------------ open_app

    private val aliases = mapOf(
        "यूट्यूब" to "youtube", "यू ट्यूब" to "youtube",
        "व्हाट्सएप" to "whatsapp", "वॉट्सएप" to "whatsapp", "व्हाट्सऐप" to "whatsapp", "वाट्सएप" to "whatsapp", "whats app" to "whatsapp",
        "फोनपे" to "phonepe", "फोन पे" to "phonepe", "phone pe" to "phonepe",
        "फ्री फायर" to "free fire", "फ्री फ़ायर" to "free fire", "freefire" to "free fire",
        "कैमरा" to "camera", "गैलरी" to "gallery", "सेटिंग" to "settings", "सेटिंग्स" to "settings",
        "क्रोम" to "chrome", "गूगल" to "google", "जीमेल" to "gmail", "इंस्टाग्राम" to "instagram", "फेसबुक" to "facebook",
        "टेलीग्राम" to "telegram", "स्नैपचैट" to "snapchat", "गूगल पे" to "google pay", "पेटीएम" to "paytm", "मैप्स" to "maps",
        "कैलकुलेटर" to "calculator", "घड़ी" to "clock", "म्यूजिक" to "music", "स्पॉटिफाई" to "spotify", "नेटफ्लिक्स" to "netflix",
        "फोन" to "phone", "मैसेज" to "messages", "कॉन्टैक्ट" to "contacts",
    )

    private fun openApp(spoken: String): JSONObject {
        if (spoken.isBlank()) return err("app_name missing")
        var q = spoken.lowercase(Locale.ROOT).trim()
        aliases[q]?.let { q = it }
        for ((k, v) in aliases) if (q.contains(k)) q = q.replace(k, v)

        val pm = ctx.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, 0)
        var best: Pair<Int, String>? = null // score, package
        var bestLabel = ""
        for (ri in apps) {
            val label = ri.loadLabel(pm).toString().lowercase(Locale.ROOT)
            val pkg = ri.activityInfo.packageName
            val score = when {
                label == q -> 100
                label.startsWith(q) -> 80
                label.contains(q) -> 60
                q.contains(label) && label.length >= 3 -> 50
                pkg.contains(q.replace(" ", "")) -> 40
                else -> 0
            }
            if (score > 0 && (best == null || score > best.first)) {
                best = score to pkg
                bestLabel = ri.loadLabel(pm).toString()
            }
        }
        val pkg = best?.second ?: return err("'$spoken' naam ka app nahi mila")
        val intent = pm.getLaunchIntentForPackage(pkg) ?: return err("app launch nahi ho paya")
        launch(intent)
        return ok("opened" to bestLabel)
    }

    // ------------------------------------------------------------------ calls / contacts

    private fun has(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED

    private fun lookupNumber(name: String): String? {
        if (!has(Manifest.permission.READ_CONTACTS)) return null
        val cursor = ctx.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
            arrayOf("%$name%"),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC",
        ) ?: return null
        cursor.use {
            // prefer an exact (case-insensitive) match, otherwise the first partial match
            var first: String? = null
            while (it.moveToNext()) {
                val num = it.getString(0) ?: continue
                val disp = it.getString(1) ?: ""
                if (disp.equals(name, ignoreCase = true)) return num
                if (first == null) first = num
            }
            return first
        }
    }

    private fun makeCall(contact: String, number: String): JSONObject {
        if (!has(Manifest.permission.CALL_PHONE)) return err("CALL_PHONE permission nahi hai")
        val target = when {
            number.isNotBlank() -> number
            contact.isNotBlank() -> lookupNumber(contact) ?: return err("contact '$contact' nahi mila (READ_CONTACTS permission check karo)")
            else -> return err("contact_name ya phone_number do")
        }
        launch(Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(target))))
        return ok("calling" to (if (contact.isNotBlank()) contact else target))
    }

    private fun sendWhatsapp(contact: String, number: String, message: String): JSONObject {
        var target = number
        if (target.isBlank() && contact.isNotBlank()) target = lookupNumber(contact) ?: ""
        if (target.isBlank()) return err("number ya contact nahi mila")
        var digits = target.filter { it.isDigit() }
        if (digits.length == 10) digits = "91$digits"
        if (digits.startsWith("0") && digits.length == 11) digits = "91" + digits.substring(1)

        val uri = Uri.parse("https://wa.me/$digits?text=" + Uri.encode(message))
        val pm = ctx.packageManager
        val pkg = listOf("com.whatsapp", "com.whatsapp.w4b").firstOrNull {
            try {
                pm.getPackageInfo(it, 0)
                true
            } catch (e: Exception) {
                false
            }
        } ?: return err("WhatsApp installed nahi hai")
        launch(Intent(Intent.ACTION_VIEW, uri).setPackage(pkg))

        // Give WhatsApp time to open the chat, then press the Send button through accessibility.
        val svc = NehaAccessibilityService.instance
        if (svc != null) {
            main.postDelayed({ svc.clickByText("Send", "भेजें", "Send message") }, 3200)
            main.postDelayed({ svc.clickByText("Send", "भेजें", "Send message") }, 5000)
        }
        return ok("to" to digits, "auto_send" to (svc != null))
    }

    // ------------------------------------------------------------------ screen control

    private fun screenAction(action: String, text: String): JSONObject {
        val svc = NehaAccessibilityService.instance ?: return err("Accessibility service chalu nahi hai")
        val done = when (action) {
            "back" -> svc.back()
            "home" -> svc.home()
            "recents" -> svc.recents()
            "notifications" -> svc.notifications()
            "quick_settings" -> svc.quickSettings()
            "scroll_down" -> svc.scroll(true)
            "scroll_up" -> svc.scroll(false)
            "swipe_up" -> {
                svc.swipeUp()
                true
            }
            "click_text" -> svc.clickByText(text)
            "type_text" -> svc.typeText(text)
            "press_enter" -> svc.pressEnter()
            else -> return err("unknown action $action")
        }
        return if (done) ok("action" to action) else err("'$action' ho nahi paya")
    }

    private fun readScreen(): JSONObject {
        val svc = NehaAccessibilityService.instance ?: return err("Accessibility service chalu nahi hai")
        val t = svc.readScreenText()
        return if (t.isBlank()) err("screen par koi text nahi mila") else ok("text" to t)
    }

    /** Opens YouTube straight on the search results (no screen-tapping needed), then optionally plays the first video. */
    private fun youtubeSearch(query: String, play: Boolean): JSONObject {
        val q = query.trim()
        if (q.isEmpty()) return err("query missing")
        val pm = ctx.packageManager
        val hasApp = try {
            pm.getPackageInfo("com.google.android.youtube", 0)
            true
        } catch (e: Exception) {
            false
        }
        try {
            if (hasApp) {
                launch(Intent(Intent.ACTION_SEARCH).setPackage("com.google.android.youtube").putExtra("query", q))
            } else {
                launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(q))))
            }
        } catch (e: Exception) {
            launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(q))))
        }
        val svc = NehaAccessibilityService.instance
        if (play && svc != null) {
            val labels = arrayOf("play video", "वीडियो चलाएं", "वीडियो चलाएँ")
            var tries = 0
            val attempt = object : Runnable {
                override fun run() {
                    tries++
                    val done = svc.clickByText(*labels)
                    if (!done && tries < 4) main.postDelayed(this, 1800)
                    else if (!done) svc.tapFraction(0.5f, 0.34f) // last resort: first result thumbnail
                }
            }
            main.postDelayed(attempt, 3200)
        }
        return ok("searching" to q, "autoplay" to (play && svc != null))
    }

    private fun openUrl(url: String): JSONObject {
        if (url.isBlank()) return err("url missing")
        val fixed = if (url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"
        launch(Intent(Intent.ACTION_VIEW, Uri.parse(fixed)))
        return ok("opened" to fixed)
    }
}
