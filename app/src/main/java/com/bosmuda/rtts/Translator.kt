package com.bosmuda.rtts

import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Terjemahan di HP lewat ML Kit (gratis, tanpa API key).
 * Model bahasa diunduh sekali saat pertama dipakai, setelah itu bisa offline.
 * Harus dipanggil dari background thread, bukan main thread.
 */
object Translator {

    private const val MEMO_LIMIT = 2000

    // Batas waktu supaya satu proses yang macet tidak menahan terjemahan berikutnya
    private const val DOWNLOAD_TIMEOUT_S = 120L
    private const val TRANSLATE_TIMEOUT_S = 30L
    private const val DETECT_TIMEOUT_S = 15L
    private const val DETECT_PAUSE_MS = 60_000L

    // Daftar bahasa yang modelnya sudah ada, dicache sebentar supaya tidak dibaca ulang untuk tiap baris
    private const val TERUNDUH_CACHE_MS = 15_000L

    // Dipakai dari beberapa thread (layanan, menu pilih teks, dan persiapan model)
    private val clients = ConcurrentHashMap<String, com.google.mlkit.nl.translate.Translator>()

    // Teks yang sudah pernah diterjemahkan, supaya tidak diterjemahkan ulang
    private val memo = ConcurrentHashMap<String, String>()

    // Pasangan bahasa yang sedang diunduh, dan yang modelnya sudah siap
    private val downloading = ConcurrentHashMap.newKeySet<String>()
    private val ready = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var terunduhCache: Set<String>? = null

    @Volatile
    private var terunduhCacheAt = 0L

    // Pengenal bahasa per baris, dibuat sekali supaya tidak lambat untuk banyak baris
    private val identifier by lazy { LanguageIdentification.getClient() }

    // Hasil pengenalan bahasa per baris, supaya baris yang sama tidak dikenali ulang
    private val detectMemo = ConcurrentHashMap<String, String>()

    // Sampai kapan pengenalan per baris dilewati, setelah ia gagal atau macet
    @Volatile
    private var detectPausedUntil = 0L

    // Bahasa Asia timur yang sering tertukar oleh pengenal
    private val CJK = setOf("ja", "zh", "ko")

    // Bahasa di daftar ML Kit yang tidak memakai huruf Latin
    private val NON_LATIN = setOf(
        "ar", "be", "bg", "bn", "el", "fa", "gu", "he", "hi", "ja", "ka",
        "kn", "ko", "mk", "mr", "ru", "ta", "te", "th", "uk", "ur", "zh"
    )

    /**
     * Menyiapkan model bahasa lebih dulu (perlu internet sekali), supaya tidak menunggu saat dipakai.
     * Boleh dipanggil dari thread mana pun.
     */
    fun prepare(source: String, target: String) {
        val src = TranslateLanguage.fromLanguageTag(source) ?: return
        val tgt = TranslateLanguage.fromLanguageTag(target) ?: return
        if (src == tgt) return
        ensureModel(src, tgt, clientFor(src, tgt))
    }

    /**
     * Di RTTS yang offline, terjemahan berjalan di HP lewat ML Kit tanpa API key.
     * Di RTTS AI, kalau kunci Gemini sudah diisi, Gemini dipakai lebih dulu, dan kalau gagal
     * (tanpa internet, batas pemakaian, kunci salah) otomatis kembali ke ML Kit.
     * @param source kode bahasa asal, atau null untuk deteksi otomatis
     * @param target kode bahasa tujuan
     * @return hasil terjemahan dengan urutan yang sama dengan [texts]
     */
    @Throws(Exception::class)
    fun translate(texts: List<String>, source: String?, target: String): List<String> {
        viaGemini(texts, target)?.let { return it }
        return translateOffline(texts, source, target)
    }

    /**
     * Terjemahan lewat Gemini, atau null kalau tidak dipakai (versi offline, kunci belum ada, sedang dijeda)
     * atau gagal. Null berarti pemanggil harus memakai ML Kit.
     */
    private fun viaGemini(texts: List<String>, target: String): List<String>? {
        if (!BuildConfig.FITUR_AI || !Gemini.siap()) return null
        return try {
            Gemini.terjemahkan(texts, target)
        } catch (e: Exception) {
            null
        }
    }

    /** Terjemahan lewat ML Kit di HP. */
    private fun translateOffline(texts: List<String>, source: String?, target: String): List<String> {
        val tgt = TranslateLanguage.fromLanguageTag(target)
            ?: throw IllegalArgumentException("Bahasa tujuan belum didukung: $target")

        val srcTag = source ?: detectLanguage(texts.joinToString(" "))
        val src = TranslateLanguage.fromLanguageTag(srcTag)
            ?: throw IllegalArgumentException("Bahasa asal belum didukung: $srcTag")

        if (src == tgt) return texts

        val pair = "$src>$tgt"
        val result = arrayOfNulls<String>(texts.size)
        val misses = ArrayList<Int>()
        for (i in texts.indices) {
            val hit = memo[pair + "\u0001" + texts[i]]
            if (hit != null) {
                result[i] = hit
            } else {
                misses.add(i)
            }
        }
        if (misses.isEmpty()) return result.map { it ?: "" }

        val translator = clientFor(src, tgt)

        // Model bahasa diunduh sekali (perlu internet), setelah itu bisa offline
        ensureModel(src, tgt, translator)

        for (i in misses) {
            val out = awaitOrFail(
                translator.translate(texts[i]),
                TRANSLATE_TIMEOUT_S,
                "Terjemahan terlalu lama. Coba lagi sebentar."
            )
            if (memo.size >= MEMO_LIMIT) memo.clear()
            memo[pair + "\u0001" + texts[i]] = out
            result[i] = out
        }
        return result.map { it ?: "" }
    }

    /**
     * Menerjemahkan banyak baris sekaligus, dengan bahasa asal ditentukan untuk tiap baris.
     * Jadi teks Inggris di halaman yang bahasa asalnya Jepang tetap diterjemahkan sebagai Inggris.
     * Harus dipanggil dari background thread.
     * @param chosen bahasa asal yang dipilih pengguna, atau null untuk otomatis
     */
    @Throws(Exception::class)
    fun translateMixed(texts: List<String>, chosen: String?, target: String): List<String> {
        viaGemini(texts, target)?.let { return it }
        // Bahasa halaman dihitung sekali, hanya kalau ada baris pendek yang butuh acuan
        val halaman: String? by lazy { bahasaHalaman(texts) }
        val sources = texts.map { resolveSource(it, chosen) { halaman } }

        // Baris dikelompokkan per bahasa asal, supaya tiap pasangan bahasa hanya dipanggil sekali
        val byLang = LinkedHashMap<String, MutableList<Int>>()
        sources.forEachIndexed { i, src -> byLang.getOrPut(src) { ArrayList() }.add(i) }

        val result = arrayOfNulls<String>(texts.size)
        var firstError: Exception? = null
        val tersedia = bahasaTerunduh()
        for ((src, indexes) in byLang) {
            // Bahasa yang modelnya belum ada dilewati, tanpa mengunduh di tengah terjemahan layar.
            // Bahasa yang dipilih pengguna sendiri tetap boleh diunduh seperti biasa.
            if (tersedia != null && src != chosen && src != target && src !in tersedia && !ready.contains("$src>$target")) {
                continue
            }
            try {
                val out = translateOffline(indexes.map { texts[it] }, src, target)
                indexes.forEachIndexed { k, i -> result[i] = out.getOrElse(k) { "" } }
            } catch (e: Exception) {
                // Kelompok yang gagal dikosongkan, kelompok lain tetap diterjemahkan
                if (firstError == null) firstError = e
            }
        }
        // Hanya kalau semua kelompok gagal, penyebabnya dilaporkan ke pemanggil
        val err = firstError
        if (err != null && result.all { it == null }) throw err
        return result.map { it ?: "" }
    }

    /** Bahasa asal untuk satu baris. Kalau pengenal tidak yakin, dipakai tebakan dari jenis huruf, lalu pilihan pengguna. */
    private fun resolveSource(text: String, chosen: String?, halaman: () -> String?): String {
        val pick: String? = chosen?.takeIf { TranslateLanguage.fromLanguageTag(it) != null }
        // Kana dan Hangul hanya dipakai di satu bahasa. Pengenal sering salah menebak caption Jepang yang pendek
        // sebagai Mandarin atau Korea, lalu model yang salah dipakai. Jadi jenis huruf dicek lebih dulu
        sureScript(text)?.let { return it }
        // Baris pendek berhuruf Latin ("Market", "Hills") sering ditebak jadi Indonesia, Turki, atau Swedia, padahal
        // kalimat di sekitarnya Inggris. Untuk baris seperti itu dipakai bahasa pilihan, atau bahasa halamannya
        if (barisPendekLatin(text)) {
            val dasar = pick?.takeIf { it !in NON_LATIN } ?: halaman()?.takeIf { it !in NON_LATIN }
            if (dasar != null) return dasar
        }
        val detected: String? = detectLine(text)?.takeIf { TranslateLanguage.fromLanguageTag(it) != null }
        if (detected != null) {
            // Jepang, Mandarin, dan Korea sering tertukar. Kalau pilihan pengguna salah satu dari itu, pilihan itu yang dipakai
            if (pick != null && pick in CJK && detected in CJK) return pick
            return detected
        }
        return scriptGuess(text, pick) ?: pick ?: "en"
    }

    /**
     * True untuk baris yang hanya berhuruf Latin dan pendek (dua kata atau kurang, atau kurang dari 12 huruf).
     * Pengenal bahasa tidak bisa diandalkan untuk baris sependek itu.
     */
    private fun barisPendekLatin(text: String): Boolean {
        var huruf = 0
        for (ch in text) {
            if (!ch.isLetter()) continue
            if (Character.UnicodeScript.of(ch.code) != Character.UnicodeScript.LATIN) return false
            huruf++
        }
        if (huruf == 0) return false
        val kata = text.split(Regex("\\s+")).count { k -> k.any { it.isLetter() } }
        return kata <= 2 || huruf < 12
    }

    /**
     * Bahasa yang paling mewakili satu halaman, dikenali dari baris berhuruf Latin yang tidak pendek
     * (kalau tidak ada, dari semua baris berhuruf Latin). Null kalau tidak bisa dipastikan.
     */
    private fun bahasaHalaman(texts: List<String>): String? {
        val latin = texts.filter { t -> t.any { it.isLetter() } && t.none { it.isLetter() && Character.UnicodeScript.of(it.code) != Character.UnicodeScript.LATIN } }
        val panjang = latin.filter { !barisPendekLatin(it) }
        val bahan = (panjang.ifEmpty { latin }).joinToString(" ").take(500)
        if (bahan.isBlank()) return null
        return detectLine(bahan)?.takeIf { TranslateLanguage.fromLanguageTag(it) != null }
    }

    /** Bahasa yang pasti dari jenis huruf: kana berarti Jepang, Hangul berarti Korea. Selain itu null. */
    private fun sureScript(text: String): String? {
        var kana = false
        var hangul = false
        for (ch in text) {
            when (Character.UnicodeBlock.of(ch)) {
                Character.UnicodeBlock.HIRAGANA, Character.UnicodeBlock.KATAKANA -> kana = true
                Character.UnicodeBlock.HANGUL_SYLLABLES,
                Character.UnicodeBlock.HANGUL_JAMO,
                Character.UnicodeBlock.HANGUL_COMPATIBILITY_JAMO -> hangul = true
                else -> Unit
            }
        }
        return when {
            kana -> "ja"
            hangul -> "ko"
            else -> null
        }
    }

    /**
     * Tebakan bahasa dari jenis huruf, untuk teks pendek yang pengenalnya tidak yakin.
     * Hangul berarti Korea, kana berarti Jepang, dan kanji saja mengikuti pilihan atau Jepang.
     */
    private fun scriptGuess(text: String, pick: String?): String? {
        var kana = false
        var hangul = false
        var han = false
        for (ch in text) {
            when (Character.UnicodeBlock.of(ch)) {
                Character.UnicodeBlock.HIRAGANA, Character.UnicodeBlock.KATAKANA -> kana = true
                Character.UnicodeBlock.HANGUL_SYLLABLES,
                Character.UnicodeBlock.HANGUL_JAMO,
                Character.UnicodeBlock.HANGUL_COMPATIBILITY_JAMO -> hangul = true
                Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS -> han = true
                else -> Unit
            }
        }
        return when {
            hangul -> "ko"
            kana -> "ja"
            han -> if (pick != null && pick in CJK) pick else "ja"
            else -> null
        }
    }

    /** Bahasa satu baris teks, atau null kalau pengenal tidak yakin atau gagal. */
    private fun detectLine(text: String): String? {
        detectMemo[text]?.let { return it.ifEmpty { null } }
        // Kalau pengenal baru saja gagal, lewati dulu supaya terjemahan tidak tertahan baris demi baris
        if (System.currentTimeMillis() < detectPausedUntil) return null
        val code: String = try {
            awaitOrFail(identifier.identifyLanguage(text), DETECT_TIMEOUT_S, "Deteksi bahasa terlalu lama.")
        } catch (e: Exception) {
            detectPausedUntil = System.currentTimeMillis() + DETECT_PAUSE_MS
            return null
        }
        if (detectMemo.size >= MEMO_LIMIT) detectMemo.clear()
        val tag = if (code == "und") "" else code
        detectMemo[text] = tag
        return tag.ifEmpty { null }
    }

    /** Mengunduh model pasangan bahasa kalau belum ada, sambil mencatat statusnya. */
    private fun ensureModel(src: String, tgt: String, client: com.google.mlkit.nl.translate.Translator) {
        val key = "$src>$tgt"
        if (ready.contains(key)) return
        downloading.add(key)
        try {
            awaitOrFail(
                client.downloadModelIfNeeded(DownloadConditions.Builder().build()),
                DOWNLOAD_TIMEOUT_S,
                "Model bahasa belum selesai diunduh. Pastikan internet aktif, lalu coba lagi."
            )
            ready.add(key)
            terunduhCache = null
        } finally {
            downloading.remove(key)
        }
    }

    /** Melupakan status model yang sudah siap, misalnya setelah model dihapus. */
    fun forgetReady() {
        ready.clear()
        terunduhCache = null
    }

    /**
     * Bahasa yang modelnya sudah ada di HP, dibaca dari daftar model ML Kit. Tidak mengunduh apa pun.
     * Dicache sebentar. Mengembalikan null kalau daftarnya tidak terbaca. Harus dipanggil dari background thread.
     */
    private fun bahasaTerunduh(): Set<String>? {
        val now = System.currentTimeMillis()
        terunduhCache?.let { if (now - terunduhCacheAt < TERUNDUH_CACHE_MS) return it }
        return try {
            val models = Tasks.await(
                RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel::class.java),
                DETECT_TIMEOUT_S, TimeUnit.SECONDS
            )
            val hasil = models.map { it.language }.toSet()
            terunduhCache = hasil
            terunduhCacheAt = now
            hasil
        } catch (e: Exception) {
            null
        }
    }

    /**
     * True kalau model kedua bahasa sudah ada di HP, jadi terjemahan bisa langsung jalan.
     * Kalau daftar model tidak terbaca, dianggap siap supaya tidak ada pesan unduhan yang keliru.
     * Harus dipanggil dari background thread.
     */
    fun sudahSiap(source: String, target: String): Boolean {
        if (ready.contains("$source>$target")) return true
        val terunduh = bahasaTerunduh() ?: return true
        return source in terunduh && target in terunduh
    }

    /** True kalau model pasangan bahasa ini sedang diunduh dan belum siap. */
    fun isDownloading(source: String, target: String): Boolean {
        val key = "$source>$target"
        return downloading.contains(key) && !ready.contains(key)
    }

    private fun clientFor(src: String, tgt: String): com.google.mlkit.nl.translate.Translator =
        clients.getOrPut("$src>$tgt") {
            Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(src)
                    .setTargetLanguage(tgt)
                    .build()
            )
        }

    /** Menunggu hasil dengan batas waktu. Kalau lewat, dilempar pesan yang bisa dibaca pengguna. */
    private fun <T> awaitOrFail(task: Task<T>, timeoutS: Long, message: String): T =
        try {
            Tasks.await(task, timeoutS, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            throw IllegalStateException(message, e)
        }

    /** Dipakai dari luar untuk menebak kode bahasa teks. Harus dipanggil dari background thread. */
    fun detectLanguageTag(text: String): String = detectLanguage(text)

    /** Menebak bahasa dari teks. Kalau tidak yakin, dianggap bahasa Inggris. */
    private fun detectLanguage(text: String): String {
        val identifier = LanguageIdentification.getClient()
        try {
            val code = awaitOrFail(identifier.identifyLanguage(text), DETECT_TIMEOUT_S, "Deteksi bahasa terlalu lama.")
            return if (code == "und") "en" else code
        } finally {
            identifier.close()
        }
    }
}
