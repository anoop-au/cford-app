package com.example.litertsm8850

import android.app.Application
import com.example.litertsm8850.data.ModelRepository
import timber.log.Timber

class LiteRtApp : Application() {
    lateinit var modelRepository: ModelRepository
        private set

    override fun onCreate() {
        super.onCreate()
        modelRepository = ModelRepository(contentResolver, filesDir)
        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }
        Timber.i(
            "LiteRtLm: application start, device=%s %s",
            android.os.Build.MODEL,
            android.os.Build.SOC_MODEL
        )
    }

    companion object {
        fun from(app: Application): LiteRtApp = app as LiteRtApp
    }
}
