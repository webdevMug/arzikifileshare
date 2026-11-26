package com.arziki.fileshare

import android.app.Application

class ArzikiApp : Application() {
    lateinit var core: Core

    override fun onCreate() {
        super.onCreate()
        core = Core(this)
    }
}
