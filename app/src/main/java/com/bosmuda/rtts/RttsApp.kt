package com.bosmuda.rtts

import android.app.Application

/** Dijalankan sekali saat aplikasi mulai. Memuat saklar Fitur AI dari penyimpanan HP. */
class RttsApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Memuat saklar Fitur AI. Selama saklarnya mati, tidak ada data AI yang dimuat
        Gemini.muat(this)
    }
}
