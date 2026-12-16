package com.bosmuda.rtts

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

/**
 * Dibuka dari tile pusat kontrol. Alurnya sama dengan tombol "Mulai" di MainActivity:
 * cek izin tampil di atas aplikasi lain, minta izin rekam layar, lalu jalankan TranslateService.
 * Layarnya transparan dan langsung tertutup, jadi tidak ada halaman yang menutupi aplikasi lain.
 */
class MulaiRekamActivity : ComponentActivity() {

    private val izinRekam = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            val intent = Intent(this, TranslateService::class.java).apply {
                action = TranslateService.ACTION_START
                putExtra(TranslateService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(TranslateService.EXTRA_DATA, data)
            }
            ContextCompat.startForegroundService(this, intent)
        } else {
            Toast.makeText(this, "Izin rekam layar dibatalkan", Toast.LENGTH_SHORT).show()
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Setelah layar diputar, hasil izin tetap sampai ke penerima di atas; jangan membuka dialog dua kali
        if (savedInstanceState == null) mulai()
    }

    private fun mulai() {
        if (TranslateService.isRunning) {
            Toast.makeText(this, "Layanan sudah berjalan. Ketuk bulatan untuk memakainya.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Izinkan 'tampil di atas aplikasi lain' dulu", Toast.LENGTH_LONG).show()
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            finish()
            return
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        izinRekam.launch(mpm.createScreenCaptureIntent())
    }
}
