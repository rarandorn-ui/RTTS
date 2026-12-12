package com.bosmuda.rtts

import android.app.Activity
import android.os.Bundle

/**
 * Activity transparan yang hanya menampilkan dialog Tanya AI.
 * Dibuka dari menu bulatan layar, karena layanan tidak bisa menampilkan dialog biasa.
 * Setelah semua dialog tertutup, activity ini menutup dirinya sendiri.
 */
class TanyaAiActivity : Activity() {

    companion object {
        const val EXTRA_KONTEKS = "konteks"
        const val EXTRA_BAHASA = "bahasa"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Layar dibuat ulang dari awal tidak membawa dialognya, jadi tidak ada yang perlu dipulihkan
        if (savedInstanceState != null || !BuildConfig.FITUR_AI) {
            finish()
            return
        }
        val konteks = intent.getStringExtra(EXTRA_KONTEKS).orEmpty()
        val bahasa = intent.getStringExtra(EXTRA_BAHASA) ?: "id"
        TanyaAi.mulai(this, konteks, bahasa) { finish() }
    }
}
