package com.yc.loudnorm

import android.app.Application

class LoudnormApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppLocale.applySaved(this)
    }
}
