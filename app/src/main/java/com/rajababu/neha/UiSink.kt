package com.rajababu.neha

/** Anything that shows Neha (the full-screen activity, the floating overlay). All methods may be called from any thread. */
interface UiSink {
    /** Run a JavaScript snippet inside the 3D page. */
    fun js(code: String)

    fun keepScreenOn(on: Boolean) {}

    fun micActive(on: Boolean) {}
}
