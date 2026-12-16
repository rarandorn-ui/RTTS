package com.bosmuda.rtts

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Tile pusat kontrol untuk RTTS. Satu ketukan = sama seperti tombol "Mulai" di aplikasi,
 * dan ketukan berikutnya (saat layanan jalan) menghentikan layanan.
 *
 * Izin rekam layar tidak bisa diminta dari tile, jadi tile membuka MulaiRekamActivity
 * yang transparan. Layar utama RTTS tidak dibuka.
 */
class TileRttsService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        perbaruiTile(TranslateService.isRunning)
    }

    override fun onClick() {
        super.onClick()
        if (TranslateService.isRunning) {
            stopService(Intent(this, TranslateService::class.java))
            // isRunning baru berubah sebentar lagi, jadi tampilannya langsung dibuat mati
            perbaruiTile(false)
            return
        }
        // HP terkunci: minta dibuka dulu, baru lanjut
        if (isLocked) unlockAndRun { bukaMulai() } else bukaMulai()
    }

    private fun bukaMulai() {
        val intent = Intent(this, MulaiRekamActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (Build.VERSION.SDK_INT >= 34) {
            val pi = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun perbaruiTile(aktif: Boolean) {
        val tile: Tile = qsTile ?: return
        tile.label = getString(R.string.tile_rtts)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile_rtts)
        tile.state = if (aktif) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = getString(if (aktif) R.string.tile_rtts_hidup else R.string.tile_rtts_mati)
        }
        tile.updateTile()
    }

    companion object {
        /** Dipanggil saat layanan mulai atau berhenti, supaya tile ikut berubah kalau panelnya sedang terbuka. */
        fun segarkan(context: Context) {
            try {
                TileService.requestListeningState(context, ComponentName(context, TileRttsService::class.java))
            } catch (e: Exception) {
                // Tile belum ditambahkan atau HP menolak: tidak apa-apa, tile memperbarui diri saat panel dibuka
            }
        }
    }
}
