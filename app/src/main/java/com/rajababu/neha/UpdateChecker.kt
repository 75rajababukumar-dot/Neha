package com.rajababu.neha

import android.content.Context
import android.os.Handler
import android.os.Looper
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Asks the update website for the newest version. The site decides everything: version, APK link,
 * Instagram / YouTube links. Nothing is hard-coded except the site address, which can be edited in Settings.
 */
object UpdateChecker {
    const val DEFAULT_URL = "https://apk-update-site.onrender.com/"

    data class Info(
        val version: String = "",
        val apkUrl: String = "",
        val notes: String = "",
        val instagram: String = "",
        val youtube: String = "",
        val appName: String = "",
        val site: String = "",
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS) // free hosting wakes up slowly
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val paths = listOf(
        "", "api/update", "api/version", "api/app", "api/latest", "api/config", "api/data", "api/info",
        "update", "version", "latest", "version.json", "update.json", "config.json", "app.json", "data.json",
    )

    fun currentVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "1.0"
    } catch (e: Exception) {
        "1.0"
    }

    fun isNewer(remote: String, local: String): Boolean {
        fun parts(v: String) = Regex("\\d+").findAll(v).map { it.value.toIntOrNull() ?: 0 }.toList()
        val a = parts(remote)
        val b = parts(local)
        if (a.isEmpty()) return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** Runs on a background thread; [cb] is delivered on the main thread (null = site unreachable / no data). */
    fun check(ctx: Context, cb: (Info?) -> Unit) {
        val app = ctx.applicationContext
        Thread({
            val info = try {
                fetch(Prefs.load(app).updateUrl.ifBlank { DEFAULT_URL })
            } catch (e: Throwable) {
                null
            }
            if (info != null) {
                // Remember the links so the "About" section works even offline.
                val s = Prefs.load(app)
                if (info.instagram.isNotBlank()) s.instagram = info.instagram
                if (info.youtube.isNotBlank()) s.youtube = info.youtube
                if (info.site.isNotBlank()) s.siteUrl = info.site
                Prefs.save(app, s)
            }
            Handler(Looper.getMainLooper()).post { cb(info) }
        }, "neha-update").start()
    }

    private fun fetch(rawBase: String): Info? {
        var base = rawBase.trim()
        if (!base.startsWith("http")) base = "https://$base"
        val root = base.toHttpUrlOrNull() ?: return null
        val explicit = root.encodedPath.trim('/').isNotEmpty()
        val candidates = if (explicit) listOf("") else paths
        var best: Info? = null
        for (p in candidates) {
            val url = if (p.isEmpty()) root else (root.resolve("/$p") ?: continue)
            val body = try {
                client.newCall(Request.Builder().url(url).header("Accept", "application/json,text/html").build()).execute().use {
                    if (!it.isSuccessful) null else it.body?.string()
                }
            } catch (e: Exception) {
                null
            } ?: continue
            val t = body.trim()
            val info = if (t.startsWith("{") || t.startsWith("[")) parseJson(t, root.toString()) else if (p.isEmpty()) parseHtml(t, root.toString()) else null
            if (info == null) continue
            if (info.version.isNotBlank()) return info.copy(site = root.toString())
            if (best == null || (info.instagram.isNotBlank() && best.instagram.isBlank())) best = info.copy(site = root.toString())
        }
        return best
    }

    // ---------------------------------------------------------------- parsing

    private fun flatten(any: Any?, out: MutableMap<String, String>) {
        when (any) {
            is JSONObject -> any.keys().forEach { k ->
                val v = any.opt(k)
                if (v is JSONObject || v is JSONArray) flatten(v, out)
                else if (v != null && v != JSONObject.NULL) out.putIfAbsent(k.lowercase().replace("-", "_"), v.toString())
            }
            is JSONArray -> for (i in 0 until minOf(any.length(), 5)) flatten(any.opt(i), out)
        }
    }

    private fun parseJson(text: String, base: String): Info? {
        val root: Any = try {
            if (text.startsWith("[")) JSONArray(text) else JSONObject(text)
        } catch (e: Exception) {
            return null
        }
        val m = LinkedHashMap<String, String>()
        flatten(root, m)
        fun first(vararg keys: String) = keys.firstNotNullOfOrNull { m[it]?.takeIf { v -> v.isNotBlank() } } ?: ""
        fun link(v: String): String {
            if (v.isBlank()) return ""
            if (v.startsWith("http")) return v
            return base.toHttpUrlOrNull()?.resolve(v)?.toString() ?: ""
        }
        val version = first("version", "new_version", "newversion", "latest_version", "latestversion", "version_name", "versionname", "app_version", "v")
        val apk = link(
            first(
                "apk_url", "apkurl", "download_url", "downloadurl", "direct_link", "directlink", "direct_apk_link", "directapklink",
                "apk_link", "apklink", "apk_file", "apk_path", "apk", "file", "download", "url", "link",
            ),
        )
        val insta = m.entries.firstOrNull { it.key.contains("insta") && it.value.startsWith("http") }?.value ?: ""
        val yt = m.entries.firstOrNull { it.key.contains("youtube") && it.value.startsWith("http") }?.value ?: ""
        val notes = first("changelog", "notes", "release_notes", "update_message", "message", "description")
        val name = first("app_name", "appname", "name", "title")
        if (version.isBlank() && apk.isBlank() && insta.isBlank() && yt.isBlank()) return null
        return Info(version, apk, notes, insta, yt, name)
    }

    private fun parseHtml(html: String, base: String): Info? {
        val hrefs = Regex("href=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).findAll(html).map { it.groupValues[1] }.toList()
        val insta = hrefs.firstOrNull { it.contains("instagram.com", true) } ?: ""
        val yt = hrefs.firstOrNull { it.contains("youtube.com", true) || it.contains("youtu.be", true) } ?: ""
        val apk = hrefs.firstOrNull { it.contains(".apk", true) }?.let { base.toHttpUrlOrNull()?.resolve(it)?.toString() } ?: ""
        val ver = Regex("Version:?\\s*(?:<[^>]*>\\s*)*v?([0-9]+(?:\\.[0-9]+)*)", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1) ?: ""
        if (ver.isBlank() && apk.isBlank() && insta.isBlank() && yt.isBlank()) return null
        return Info(ver, apk, "", insta, yt, "")
    }
}
