package com.rajababu.neha

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

/** Speaks battery notices once per event: below 10 %, at 50 %, at 100 %. Lives inside the always-on service. */
object BatteryAnnouncer {
    private var app: Context? = null
    private var receiver: BroadcastReceiver? = null
    private var last = -1
    private var lowDone = false
    private var halfDone = false
    private var fullDone = false

    fun start(ctx: Context) {
        if (receiver != null) return
        val c = ctx.applicationContext
        app = c
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                intent?.let { handle(it) }
            }
        }
        receiver = r
        val sticky = try {
            c.registerReceiver(r, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (e: Exception) {
            null
        }
        // Baseline only: do not speak for the state the phone is already in.
        sticky?.let { baseline(it) }
    }

    fun stop() {
        try {
            receiver?.let { app?.unregisterReceiver(it) }
        } catch (_: Exception) {
        }
        receiver = null
    }

    private fun pct(i: Intent): Int {
        val l = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val s = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        return if (l < 0 || s <= 0) -1 else l * 100 / s
    }

    private fun baseline(i: Intent) {
        val p = pct(i)
        last = p
        lowDone = p in 0..9
        halfDone = p == 50
        fullDone = p >= 100
    }

    private fun handle(i: Intent) {
        val c = app ?: return
        val p = pct(i)
        if (p < 0) return
        val s = Prefs.load(c)
        val who = s.callName.trim()
        val prefix = if (who.isEmpty()) "" else "$who, "
        val charging = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0

        if (p >= 15) lowDone = false
        if (p < 47 || p > 53) halfDone = false
        if (p < 97) fullDone = false

        if (p < 10 && !lowDone && !charging) {
            lowDone = true
            if (s.batLow) NehaCore.announce(prefix + "बैटरी 10 प्रतिशत से कम चार्ज है, कृपया चार्ज करें।")
        }
        if (p == 50 && !halfDone && last != 50) {
            halfDone = true
            if (s.bat50) NehaCore.announce(prefix + "बैटरी 50 प्रतिशत हो गई है।")
        }
        if (p >= 100 && !fullDone) {
            fullDone = true
            if (s.bat100) NehaCore.announce(prefix + "बैटरी 100 प्रतिशत चार्ज हो गई है, अब चार्जर निकाल सकते हैं।")
        }
        last = p
    }
}
