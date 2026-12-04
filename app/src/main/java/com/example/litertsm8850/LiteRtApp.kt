package com.example.litertsm8850

import android.app.Application
import timber.log.Timber

class LiteRtApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }
        Timber.i("LiteRtLm: application start, device=%s %s", android.os.Build.MODEL, android.os.Build.SOC_MODEL)
    }
}
