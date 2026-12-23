package com.bosmuda.rtts

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Terjemahan dan tanya-jawab lewat Google Gemini. Hanya jalan kalau pengguna menyalakan "Fitur AI"
 * di Pengaturan. Selama fitur itu mati, tidak ada satu pun permintaan ke Gemini dan tidak ada data AI di HP.
 * Saat fitur dimatikan, semua data AI (kunci, tanda aktif, hasil terjemahan simpanan) dihapus.
 *
 * Kunci API dimasukkan pengguna lewat Pengaturan dan disimpan di HP ini saja. Kunci tidak ada di kode,
 * tidak ada di alamat permintaan (dikirim lewat header), dan tidak pernah ikut ditulis di pesan galat.
 * Semua fungsi jaringan harus dipanggil dari background thread.
 */
object Gemini {

    // Kalau nama model ini suatu saat dihapus Google, cukup ganti satu baris ini
    const val MODEL = "gemini-3.5-flash-lite"

    private const val ALAMAT = "https://generativelanguage.googleapis.com/v1beta/models/"
    private const val PREFS = "gemini"
    private const val KEY_KUNCI = "api_key"
    private const val KEY_AKTIF = "aktif"
    private const val KEY_VALID = "kunci_valid"

    private const val SAMBUNG_MS = 8_000

    // Terjemahan harus cepat, kalau lewat ini dipakai ML Kit. Tanya-jawab boleh menunggu lebih lama
    private const val BACA_TERJEMAH_MS = 15_000
    private const val BACA_TANYA_MS = 40_000

    // Satu permintaan memuat paling banyak ini, supaya tidak terlalu besar
    private const val BATAS_BARIS = 40
    private const val BATAS_HURUF = 6_000

    // Setelah kena batas pemakaian atau Gemini bermasalah, Gemini dilewati sebentar dan dipakai ML Kit
    private const val JEDA_BATAS_MS = 60_000L
    private const val JEDA_GANGGUAN_MS = 15_000L

    // Kunci ditolak atau model tidak ada: jangan diulang tiap terjemahan. Jeda berakhir kalau kunci diganti
    private const val JEDA_KUNCI_MS = 300_000L

    private const val MEMO_LIMIT = 1_000

    /** [sementara] true berarti kegagalannya wajar dicoba lagi nanti (internet, batas pemakaian, gangguan). */
    class GalatGemini(message: String, val sementara: Boolean) : Exception(message)

    // Fitur AI mati sampai pengguna menyalakannya sendiri di Pengaturan
    @Volatile
    private var menyala = false

    @Volatile
    private var kunci: String? = null

    // Kunci sudah diuji dan berhasil. Selama belum berhasil, kolom kunci tetap tampil di Pengaturan
    @Volatile
    private var kunciSudahDiuji = false

    @Volatile
    private var jedaSampai = 0L

    /** Pesan galat terakhir dari Gemini, atau null kalau panggilan terakhir berhasil. Untuk ditampilkan di Pengaturan. */
    @Volatile
    var galatTerakhir: String? = null
        private set

    // Terjemahan yang sudah pernah diminta, supaya teks yang sama tidak dikirim ulang
    private val memo = ConcurrentHashMap<String, String>()

    // ---------- Saklar fitur AI ----------

    /** Memuat saklar dan kunci dari penyimpanan HP. Dipanggil sekali saat aplikasi mulai. */
    fun muat(context: Context) {
        val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        menyala = sp.getBoolean(KEY_AKTIF, false)
        // Kalau fitur mati, kunci tidak dimuat sama sekali
        kunci = if (menyala) {
            sp.getString(KEY_KUNCI, null)?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        kunciSudahDiuji = kunci != null && sp.getBoolean(KEY_VALID, false)
    }

    /** True kalau pengguna sudah menyalakan Fitur AI di Pengaturan. Semua tombol AI mengikuti ini. */
    fun aktif(): Boolean = menyala

    /** Menyalakan Fitur AI. Kunci belum ada, jadi terjemahan tetap memakai model di HP sampai kunci diisi. */
    fun aktifkan(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AKTIF, true)
            .apply()
        menyala = true
        memo.clear()
        jedaSampai = 0L
        galatTerakhir = null
    }

    /**
     * Mematikan Fitur AI dan menghapus semua datanya: kunci, tanda aktif, hasil terjemahan simpanan,
     * jeda, dan catatan galat. Berkas penyimpanannya ikut dihapus, jadi tidak ada sisa di HP.
     */
    fun matikan(context: Context) {
        menyala = false
        kunci = null
        kunciSudahDiuji = false
        memo.clear()
        jedaSampai = 0L
        galatTerakhir = null
        val app = context.applicationContext
        // Hapus dulu isinya, lalu berkasnya. Kalau berkasnya gagal dihapus, isinya tetap sudah kosong
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        app.deleteSharedPreferences(PREFS)
    }

    // ---------- Kunci ----------

    /** Menyimpan kunci. Kalau kosong, kunci dihapus. Hanya berlaku kalau Fitur AI menyala. */
    fun simpan(context: Context, nilai: String) {
        if (!menyala) return
        val bersih = nilai.trim().takeIf { it.isNotEmpty() }
        val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (bersih == null) sp.remove(KEY_KUNCI) else sp.putString(KEY_KUNCI, bersih)
        // Kunci baru, atau kunci dihapus, belum diuji. Jadi statusnya kembali belum valid
        sp.putBoolean(KEY_VALID, false)
        sp.apply()
        kunci = bersih
        kunciSudahDiuji = false
        memo.clear()
        jedaSampai = 0L
        galatTerakhir = null
    }

    fun adaKunci(): Boolean = kunci != null

    /** True kalau kunci sudah pernah diuji dan berhasil. Kolom kunci lalu disembunyikan di Pengaturan. */
    fun kunciValid(): Boolean = kunciSudahDiuji && kunci != null

    /** Mencatat hasil uji kunci, dan menyimpannya supaya tetap berlaku setelah aplikasi dibuka ulang. */
    fun tandaiKunciValid(context: Context, valid: Boolean) {
        if (!menyala || kunci == null) return
        kunciSudahDiuji = valid
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_VALID, valid)
            .apply()
    }

    /** Kunci yang disamarkan untuk ditampilkan, misalnya "•••• 9xYz". Tidak pernah memuat kunci utuh. */
    fun kunciTersamar(): String? = kunci?.let { "•••• " + it.takeLast(4) }

    /** True kalau Gemini boleh dipakai sekarang: fitur menyala, kunci ada, dan tidak sedang dijeda. */
    fun siap(): Boolean =
        menyala && kunci != null && System.currentTimeMillis() >= jedaSampai

    // ---------- Fitur ----------

    /** Memeriksa kunci dengan satu permintaan kecil. Melempar [GalatGemini] kalau gagal. */
    @Throws(GalatGemini::class)
    fun uji() {
        panggil("Reply with the single word: OK", json = false, suhu = 0.0, bacaMs = BACA_TANYA_MS)
    }

    /**
     * Menerjemahkan banyak baris ke [target] dengan urutan yang sama. Baris dibaca sebagai satu halaman,
     * jadi artinya mengikuti konteks. Melempar [GalatGemini] kalau gagal, supaya pemanggil bisa memakai ML Kit.
     */
    @Throws(GalatGemini::class)
    fun terjemahkan(texts: List<String>, target: String): List<String> {
        if (texts.isEmpty()) return emptyList()
        val hasil = arrayOfNulls<String>(texts.size)
        val butuh = ArrayList<Int>()
        for (i in texts.indices) {
            val tersimpan = memo[target + "\u0001" + texts[i]]
            when {
                tersimpan != null -> hasil[i] = tersimpan
                texts[i].isBlank() -> hasil[i] = texts[i]
                else -> butuh.add(i)
            }
        }
        val bahasa = namaBahasa(target)
        var mulai = 0
        while (mulai < butuh.size) {
            var akhir = mulai
            var huruf = 0
            while (akhir < butuh.size && akhir - mulai < BATAS_BARIS) {
                val panjang = texts[butuh[akhir]].length
                if (akhir > mulai && huruf + panjang > BATAS_HURUF) break
                huruf += panjang
                akhir++
            }
            val indeks = butuh.subList(mulai, akhir)
            val keluar = terjemahkanKelompok(indeks.map { texts[it] }, bahasa)
            for ((k, i) in indeks.withIndex()) {
                hasil[i] = keluar[k]
                // Kalau fitur dimatikan di tengah jalan, tidak ada yang disimpan lagi
                if (menyala) {
                    if (memo.size >= MEMO_LIMIT) memo.clear()
                    memo[target + "\u0001" + texts[i]] = keluar[k]
                }
            }
            mulai = akhir
        }
        return hasil.map { it ?: "" }
    }

    /**
     * Menjawab pertanyaan pengguna. [konteks] adalah tulisan yang terbaca dari layar atau gambar
     * (boleh kosong), dan jawabannya memakai [bahasaJawab] (kode bahasa, misalnya "id").
     */
    @Throws(GalatGemini::class)
    fun tanya(pertanyaan: String, konteks: String, bahasaJawab: String): String {
        val bahasa = namaBahasa(bahasaJawab)
        val prompt = buildString {
            append("You are the assistant inside a phone app that translates text on the screen. ")
            append("Answer the user's question in $bahasa. Be concise, accurate and practical. ")
            append("The context below is text read from the user's screen or a picture by OCR, so it may contain small mistakes. ")
            append("Use it when it is relevant. If the answer is not in the context, say so briefly, then answer from general knowledge.\n\n")
            if (konteks.isNotBlank()) {
                append("Context:\n\"\"\"\n")
                append(konteks.take(BATAS_HURUF))
                append("\n\"\"\"\n\n")
            }
            append("Question: ")
            append(pertanyaan.take(2_000))
        }
        val jawaban = panggil(prompt, json = false, suhu = 0.4, bacaMs = BACA_TANYA_MS).trim()
        if (jawaban.isEmpty()) throw GalatGemini("Gemini tidak memberi jawaban. Coba ubah pertanyaannya.", false)
        return jawaban
    }

    // ---------- Di balik layar ----------

    private fun terjemahkanKelompok(baris: List<String>, bahasa: String): List<String> {
        val masukan = JSONArray()
        for (b in baris) masukan.put(b)
        val prompt = buildString {
            append("Translate each item of the JSON array below into $bahasa.\n")
            append("The items are lines of text read from a phone screen by OCR, so they may contain small recognition mistakes. ")
            append("Read them together as one page so the meaning follows the context.\n")
            append("Keep numbers, names, usernames, URLs, emoji and punctuation unchanged. ")
            append("If an item is already in $bahasa, or is only a name or a number, return it unchanged.\n")
            append("Reply with ONLY a JSON array of strings with exactly ${baris.size} items, in the same order. No explanations.\n\n")
            append(masukan.toString())
        }
        val jawaban = panggil(prompt, json = true, suhu = 0.2, bacaMs = BACA_TERJEMAH_MS)
        val larik = try {
            JSONArray(buangPagar(jawaban))
        } catch (e: Exception) {
            throw GalatGemini("Jawaban Gemini tidak bisa dibaca.", true)
        }
        if (larik.length() != baris.size) throw GalatGemini("Jawaban Gemini tidak sesuai jumlah barisnya.", true)
        return List(baris.size) { i -> larik.optString(i, "").trim() }
    }

    /** Membuang pagar kode ```json ... ``` kalau model membungkus jawabannya. */
    private fun buangPagar(teks: String): String {
        var t = teks.trim()
        if (t.startsWith("```")) {
            t = t.removePrefix("```json").removePrefix("```JSON").removePrefix("```").trim()
            t = t.removeSuffix("```").trim()
        }
        return t
    }

    private fun namaBahasa(kode: String): String =
        Locale.forLanguageTag(kode).getDisplayLanguage(Locale.ENGLISH).ifBlank { kode }

    /** Satu permintaan generateContent. Mengembalikan teks jawaban, atau melempar [GalatGemini]. */
    private fun panggil(prompt: String, json: Boolean, suhu: Double, bacaMs: Int): String {
        if (!menyala) throw GalatGemini("Fitur AI sedang mati. Nyalakan di Pengaturan.", false)
        val k = kunci ?: throw GalatGemini("Kunci Gemini belum diisi.", false)
        val badan = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                )
            )
        val konfigurasi = JSONObject().put("temperature", suhu)
        if (json) konfigurasi.put("responseMimeType", "application/json")
        badan.put("generationConfig", konfigurasi)

        val sambungan = URL(ALAMAT + MODEL + ":generateContent").openConnection() as HttpURLConnection
        try {
            sambungan.requestMethod = "POST"
            sambungan.connectTimeout = SAMBUNG_MS
            sambungan.readTimeout = bacaMs
            sambungan.doOutput = true
            sambungan.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            // Kunci lewat header, bukan di alamat, supaya tidak tercatat di log mana pun
            sambungan.setRequestProperty("x-goog-api-key", k)
            sambungan.outputStream.use { it.write(badan.toString().toByteArray(Charsets.UTF_8)) }

            val kode = sambungan.responseCode
            val aliran = if (kode in 200..299) sambungan.inputStream else sambungan.errorStream
            val isi = aliran?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (kode !in 200..299) throw galat(kode, isi, k)
            val teks = ambilTeks(isi)
            // Berhasil: kunci dan jaringan baik, jadi jeda apa pun dibatalkan
            galatTerakhir = null
            jedaSampai = 0L
            return teks
        } catch (e: GalatGemini) {
            galatTerakhir = e.message
            throw e
        } catch (e: SocketTimeoutException) {
            jedaSampai = System.currentTimeMillis() + JEDA_GANGGUAN_MS
            val g = GalatGemini("Gemini terlalu lama menjawab.", true)
            galatTerakhir = g.message
            throw g
        } catch (e: IOException) {
            jedaSampai = System.currentTimeMillis() + JEDA_GANGGUAN_MS
            val g = GalatGemini("Tidak bisa tersambung ke Gemini. Cek internet.", true)
            galatTerakhir = g.message
            throw g
        } finally {
            sambungan.disconnect()
        }
    }

    /** Mengubah balasan galat HTTP menjadi pesan yang bisa dibaca. Kunci tidak pernah ikut tertulis. */
    private fun galat(kode: Int, isi: String, k: String): GalatGemini {
        var dariServer = try {
            JSONObject(isi).optJSONObject("error")?.optString("message").orEmpty()
        } catch (e: Exception) {
            ""
        }
        dariServer = dariServer.replace(k, "***").take(100)
        val rinci = if (dariServer.isNotEmpty()) " ($dariServer)" else ""
        if (kode in 400..404 && kode != 429) jedaSampai = System.currentTimeMillis() + JEDA_KUNCI_MS
        return when (kode) {
            400 -> GalatGemini("Gemini menolak permintaan. Kuncinya mungkin salah$rinci", false)
            401, 403 -> GalatGemini("Kunci Gemini ditolak atau tidak punya izin$rinci", false)
            404 -> GalatGemini("Model Gemini tidak ditemukan$rinci", false)
            429 -> {
                jedaSampai = System.currentTimeMillis() + JEDA_BATAS_MS
                GalatGemini("Batas pemakaian Gemini tercapai. Coba lagi sebentar.", true)
            }
            in 500..599 -> {
                jedaSampai = System.currentTimeMillis() + JEDA_GANGGUAN_MS
                GalatGemini("Gemini sedang bermasalah. Coba lagi sebentar.", true)
            }
            else -> GalatGemini("Gemini menolak permintaan (kode $kode)$rinci", false)
        }
    }

    /** Mengambil teks jawaban dari balasan generateContent. */
    private fun ambilTeks(isi: String): String {
        val akar = try {
            JSONObject(isi)
        } catch (e: Exception) {
            throw GalatGemini("Balasan Gemini tidak bisa dibaca.", true)
        }
        val calon = akar.optJSONArray("candidates")?.optJSONObject(0)
            ?: throw GalatGemini("Gemini menolak isi teks ini.", false)
        val bagian = calon.optJSONObject("content")?.optJSONArray("parts")
            ?: throw GalatGemini("Gemini tidak memberi jawaban.", false)
        val sb = StringBuilder()
        for (i in 0 until bagian.length()) {
            val b = bagian.optJSONObject(i) ?: continue
            // Bagian "thought" adalah catatan berpikir model, bukan jawaban
            if (b.optBoolean("thought", false)) continue
            sb.append(b.optString("text", ""))
        }
        return sb.toString()
    }
}
