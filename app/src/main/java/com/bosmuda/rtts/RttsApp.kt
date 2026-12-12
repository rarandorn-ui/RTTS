package com.bosmuda.rtts

import android.app.Application

/** Dijalankan sekali saat aplikasi mulai. Di RTTS AI, kunci Gemini dimuat dari penyimpanan HP. */
class RttsApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.FITUR_AI) Gemini.muat(this)
    }
}
