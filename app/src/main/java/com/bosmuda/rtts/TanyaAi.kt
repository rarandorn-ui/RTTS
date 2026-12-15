package com.bosmuda.rtts

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.InputType
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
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

    /** Kode permintaan izin mikrofon. Hasilnya tidak perlu ditangani: tombol Bicara cukup ditekan lagi. */
    const val KODE_IZIN_MIC = 7710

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
        var pengenal: SpeechRecognizer? = null
        val builder = AlertDialog.Builder(activity).setTitle(I18n.tr(activity, "Tanya AI"))
        if (ringkas.isNotEmpty()) builder.setMessage(I18n.tr(activity, "Bahan pertanyaan: ") + ringkas)
        builder.setView(ruang)
        builder.setPositiveButton(I18n.tr(activity, "Kirim"), null)
        builder.setNeutralButton(I18n.tr(activity, "🎤 Bicara"), null)
        builder.setNegativeButton(I18n.tr(activity, "Batal"), null)
        builder.setOnDismissListener {
            pengenal?.destroy()
            pengenal = null
            if (!lanjut.get()) akhiri()
        }
        val dialog = builder.create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        // Tombol dipasang setelah tampil, supaya kotak tidak menutup sendiri kalau pertanyaannya masih kosong
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pertanyaan = kolom.text.toString().trim()
            if (pertanyaan.isEmpty()) {
                toast(activity, I18n.tr(activity, "Tulis pertanyaannya dulu."))
            } else {
                lanjut.set(true)
                pengenal?.destroy()
                pengenal = null
                dialog.dismiss()
                kirim(activity, pertanyaan, konteks, bahasaJawab, akhiri)
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val tombolBicara = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            pengenal?.destroy()
            pengenal = bicara(activity, kolom, tombolBicara)
        }
    }

    /**
     * Mendengarkan lewat pengenal suara HP. Hasilnya mengisi kolom pertanyaan supaya bisa diedit dulu.
     * Mengembalikan pengenal yang sedang jalan (null kalau tidak bisa mulai, misalnya izin mikrofon belum ada).
     */
    private fun bicara(activity: Activity, kolom: EditText, tombol: Button): SpeechRecognizer? {
        val teksBicara = I18n.tr(activity, "🎤 Bicara")
        if (!SpeechRecognizer.isRecognitionAvailable(activity)) {
            toast(activity, I18n.tr(activity, "HP ini belum punya layanan pengenalan suara"))
            return null
        }
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), KODE_IZIN_MIC)
            toast(activity, I18n.tr(activity, "Izinkan mikrofon dulu, lalu tekan Bicara lagi."))
            return null
        }

        val pengenal = SpeechRecognizer.createSpeechRecognizer(activity)
        pengenal.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                tombol.text = I18n.tr(activity, "Mendengarkan...")
            }
            override fun onResults(hasil: Bundle?) {
                tombol.text = teksBicara
                val teks = hasil?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (teks.isNullOrBlank()) {
                    toast(activity, I18n.tr(activity, "Tidak ada suara yang terdengar."))
                } else {
                    kolom.setText(teks)
                    kolom.setSelection(teks.length)
                }
            }
            override fun onError(error: Int) {
                tombol.text = teksBicara
                toast(activity, I18n.tr(activity, "Suara tidak terbaca. Coba lagi."))
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = android.content.Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }
        pengenal.startListening(intent)
        return pengenal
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
                    .onSuccess { jawaban -> tampilkanJawaban(activity, jawaban, konteks, bahasaJawab, akhiri) }
                    .onFailure { e -> tampilkanGalat(activity, e.message ?: "Gemini gagal menjawab.", akhiri) }
            }
        }
    }

    private fun tampilkanJawaban(
        activity: Activity,
        jawaban: String,
        konteks: String,
        bahasaJawab: String,
        akhiri: () -> Unit
    ) {
        val teksDengarkan = I18n.tr(activity, "Dengarkan")
        val teksBerhenti = I18n.tr(activity, "Berhenti")
        val lanjutLagi = AtomicBoolean(false)
        // Layar, salin, dan suara memakai teks yang sudah dibersihkan dari simbol markdown
        val bersih = bersihkanJawaban(jawaban)

        // Isi kotak: jawaban yang bisa digulir, lalu tombol Tanya lagi di bawahnya
        val tepi = (20 * activity.resources.displayMetrics.density).toInt()
        val tulisan = TextView(activity).apply {
            text = bersih
            textSize = 16f
        }
        val gulungan = ScrollView(activity).apply { addView(tulisan) }
        val tombolTanya = Button(activity).apply {
            text = I18n.tr(activity, "Tanya lagi")
        }
        val isi = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(tepi, tepi / 2, tepi, 0)
            addView(gulungan, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(tombolTanya, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = tepi / 2
            })
        }

        val dialog = AlertDialog.Builder(activity)
            .setTitle(I18n.tr(activity, "Jawaban AI"))
            .setView(isi)
            .setPositiveButton(I18n.tr(activity, "Salin"), null)
            .setNeutralButton(teksDengarkan, null)
            .setNegativeButton(I18n.tr(activity, "Tutup"), null)
            .create()
        dialog.setOnDismissListener {
            Speaker.onSelesai = null
            Speaker.stop()
            // Tanya lagi menutup kotak ini tanpa mengakhiri alur, supaya kotak pertanyaan baru bisa tampil
            if (!lanjutLagi.get()) akhiri()
        }
        dialog.show()

        tombolTanya.setOnClickListener {
            lanjutLagi.set(true)
            dialog.dismiss()
            mulai(activity, konteks, bahasaJawab, akhiri)
        }

        // Salin dan Dengarkan tidak boleh menutup kotak ini, supaya tulisan jawabannya tetap terlihat selama dibacakan
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val papan = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            papan.setPrimaryClip(ClipData.newPlainText("RTTS", bersih))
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
                val masalah = if (siap) Speaker.speak(bersih, bahasaJawab) else "Mesin suara belum siap"
                if (masalah != null) {
                    toast(activity, I18n.tr(activity, masalah))
                    selesaiMembaca()
                }
            }
        }
    }

    /**
     * Membersihkan jawaban Gemini dari simbol markdown (**, *, #, `, _) supaya tidak dibacakan atau tampil sebagai simbol.
     * Tanda "x" di antara dua angka (misalnya 9 x 100) diganti "kali" supaya dibaca benar.
     */
    fun bersihkanJawaban(teks: String): String {
        var hasil = teks
            .replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
            .replace(Regex("__(.+?)__"), "$1")
            .replace(Regex("(?<![\\w])\\*(?!\\s)(.+?)\\*(?![\\w])"), "$1")
            .replace(Regex("`([^`]*)`"), "$1")
            .replace(Regex("(?m)^\\s*#{1,6}\\s*"), "")
            .replace(Regex("(?m)^\\s*[-*]\\s+"), "• ")
            .replace(Regex("(?<=\\d)\\s*[xX×]\\s*(?=\\d)"), " kali ")
            .replace(Regex("[*`#]"), "")
        hasil = hasil.replace(Regex("[ \\t]{2,}"), " ").trim()
        return hasil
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
