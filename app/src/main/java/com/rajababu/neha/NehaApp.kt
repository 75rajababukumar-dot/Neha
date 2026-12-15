package com.rajababu.neha

import android.app.Application

class NehaApp : Application() {
    override fun onCreate() {
        super.onCreate()
        NehaCore.init(this)
    }
}
