package com.bosmuda.rtts

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dialog tanya-jawab dengan Gemini, dipakai bersama oleh semua fitur AI:
 * Lensa, halaman Teks, Percakapan, menu "Pilih teks", dan menu bulatan layar.
 * Tombol-tombolnya hanya muncul kalau Fitur AI dinyalakan di Pengaturan. Semua fungsi dipanggil dari main thread.
 */
object TanyaAi {

    private val worker = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    /**
     * Menampilkan kotak pertanyaan, mengirimnya ke Gemini, lalu menampilkan jawabannya.
     * @param konteks tulisan yang jadi bahan pertanyaan (boleh kosong, berarti pertanyaan umum)
     * @param bahasaJawab kode bahasa jawaban, misalnya "id"
     * @param onSelesai dipanggil sekali, setelah semua dialog tertutup (dipakai activity transparan untuk menutup diri)
     */
    fun mulai(activity: Activity, konteks: String, bahasaJawab: String, onSelesai: () -> Unit = {}) {
        val sudahSelesai = AtomicBoolean(false)
        val akhiri: () -> Unit = { if (sudahSelesai.compareAndSet(false, true)) onSelesai() }

        if (!Gemini.aktif()) {
            toast(activity, I18n.tr(activity, "Fitur AI belum dinyalakan. Nyalakan di Pengaturan RTTS."))
            akhiri()
            return
        }
        if (!Gemini.adaKunci()) {
            toast(activity, I18n.tr(activity, "Isi kunci Gemini dulu di Pengaturan RTTS."))
            akhiri()
            return
        }

        val kolom = EditText(activity)
        kolom.hint = I18n.tr(activity, "Tulis pertanyaanmu")
        kolom.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        kolom.minLines = 2
        kolom.maxLines = 5
        val tepi = (20 * activity.resources.displayMetrics.density).toInt()
        val ruang = FrameLayout(activity)
        ruang.setPadding(tepi, 0, tepi, 0)
        ruang.addView(kolom)

        val ringkas = konteks.replace(Regex("\\s+"), " ").trim().let { if (it.length > 160) it.take(160) + "..." else it }
        val lanjut = AtomicBoolean(false)
        val builder = AlertDialog.Builder(activity).setTitle(I18n.tr(activity, "Tanya AI"))
        if (ringkas.isNotEmpty()) builder.setMessage(I18n.tr(activity, "Bahan pertanyaan: ") + ringkas)
        builder.setView(ruang)
        builder.setPositiveButton(I18n.tr(activity, "Kirim"), null)
        builder.setNegativeButton(I18n.tr(activity, "Batal"), null)
        builder.setOnDismissListener { if (!lanjut.get()) akhiri() }
        val dialog = builder.create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        // Tombol Kirim dipasang setelah tampil, supaya kotak tidak menutup sendiri kalau pertanyaannya masih kosong
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pertanyaan = kolom.text.toString().trim()
            if (pertanyaan.isEmpty()) {
                toast(activity, I18n.tr(activity, "Tulis pertanyaannya dulu."))
            } else {
                lanjut.set(true)
                dialog.dismiss()
                kirim(activity, pertanyaan, konteks, bahasaJawab, akhiri)
            }
        }
    }

    /** Mengirim pertanyaan di thread worker, lalu menampilkan jawaban atau galatnya. */
    private fun kirim(activity: Activity, pertanyaan: String, konteks: String, bahasaJawab: String, akhiri: () -> Unit) {
        val batal = AtomicBoolean(false)
        val tunggu = AlertDialog.Builder(activity)
            .setMessage(I18n.tr(activity, "Menunggu jawaban Gemini..."))
            .setOnCancelListener {
                batal.set(true)
                akhiri()
            }
            .show()
        worker.execute {
            val hasil = runCatching { Gemini.tanya(pertanyaan, konteks, bahasaJawab) }
            handler.post {
                if (batal.get()) return@post
                runCatching { tunggu.dismiss() }
                if (activity.isFinishing || activity.isDestroyed) {
                    akhiri()
                    return@post
                }
                hasil
                    .onSuccess { jawaban -> tampilkanJawaban(activity, jawaban, bahasaJawab, akhiri) }
                    .onFailure { e -> tampilkanGalat(activity, e.message ?: "Gemini gagal menjawab.", akhiri) }
            }
        }
    }

    private fun tampilkanJawaban(activity: Activity, jawaban: String, bahasaJawab: String, akhiri: () -> Unit) {
        val teksDengarkan = I18n.tr(activity, "Dengarkan")
        val teksBerhenti = I18n.tr(activity, "Berhenti")
        val dialog = AlertDialog.Builder(activity)
            .setTitle(I18n.tr(activity, "Jawaban AI"))
            .setMessage(jawaban)
            .setPositiveButton(I18n.tr(activity, "Salin"), null)
            .setNeutralButton(teksDengarkan, null)
            .setNegativeButton(I18n.tr(activity, "Tutup"), null)
            .create()
        dialog.setOnDismissListener {
            Speaker.onSelesai = null
            Speaker.stop()
            akhiri()
        }
        dialog.show()

        // Salin dan Dengarkan tidak boleh menutup kotak ini, supaya tulisan jawabannya tetap terlihat selama dibacakan
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val papan = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            papan.setPrimaryClip(ClipData.newPlainText("RTTS", jawaban))
            toast(activity, I18n.tr(activity, "Disalin"))
        }
        val tombolSuara = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        var membaca = false
        fun selesaiMembaca() {
            membaca = false
            tombolSuara.text = teksDengarkan
        }
        tombolSuara.setOnClickListener {
            if (membaca) {
                Speaker.stop()
                selesaiMembaca()
                return@setOnClickListener
            }
            membaca = true
            tombolSuara.text = teksBerhenti
            Speaker.init(activity.applicationContext) { siap ->
                // Mesin suara bisa baru siap setelah kotak ini ditutup; jangan membaca tanpa kotak
                if (!dialog.isShowing) return@init
                Speaker.onSelesai = { selesaiMembaca() }
                val masalah = if (siap) Speaker.speak(jawaban, bahasaJawab) else "Mesin suara belum siap"
                if (masalah != null) {
                    toast(activity, I18n.tr(activity, masalah))
                    selesaiMembaca()
                }
            }
        }
    }

    private fun tampilkanGalat(activity: Activity, pesan: String, akhiri: () -> Unit) {
        AlertDialog.Builder(activity)
            .setTitle(I18n.tr(activity, "Gemini gagal"))
            .setMessage(I18n.tr(activity, pesan))
            .setNegativeButton(I18n.tr(activity, "Tutup"), null)
            .setOnDismissListener { akhiri() }
            .show()
    }

    // Toast memakai konteks aplikasi, supaya tetap aman kalau activity-nya sudah tertutup
    private fun toast(activity: Activity, pesan: String) {
        Toast.makeText(activity.applicationContext, pesan, Toast.LENGTH_SHORT).show()
    }
}
