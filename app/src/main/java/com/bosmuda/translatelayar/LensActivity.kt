package com.bosmuda.translatelayar

import android.Manifest
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

/**
 * Terjemahan langsung di atas tulisan, dengan cara yang mirip Google Lens.
 * - Mode gambar: foto dipilih dari galeri, lalu terjemahan digambar di atas tulisan aslinya.
 * - Mode kamera: kamera langsung. Tulisan dan kode QR dibaca terus-menerus.
 * Link (URL) dikenali dari tulisan maupun dari QR. Ketuk kotak untuk membuka atau menyalin link,
 * melihat teks asli, menyalin, atau membacakan.
 */
class LensActivity : ComponentActivity() {

    /** Satu hasil pembacaan. [kotak] dan [tampil] siap digambar, [link] terisi kalau ada URL di dalamnya. */
    private data class Deteksi(
        val kotak: RectF,
        val teks: String,
        val qr: Boolean
    )

    /** Hasil yang sudah diterjemahkan dan siap ditampilkan. [kotakLokal] memakai koordinat overlay. */
    private data class Terjemahan(
        val asli: String,
        val tampil: String,
        val kotakLokal: RectF,
        val link: String?
    )

    private val handler = Handler(Looper.getMainLooper())
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private val analisisExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private val mode: String by lazy { intent.getStringExtra(EXTRA_MODE) ?: MODE_KAMERA }
    private val asal: String by lazy { intent.getStringExtra(EXTRA_SOURCE) ?: "auto" }
    private val tujuan: String by lazy { intent.getStringExtra(EXTRA_TARGET) ?: "id" }

    private lateinit var root: FrameLayout
    private lateinit var previewLens: PreviewView
    private lateinit var ivLens: ImageView
    private lateinit var tvStatus: TextView
    private lateinit var btnJeda: Button
    private lateinit var btnSalinSemua: Button
    private lateinit var btnPilih: Button
    private lateinit var overlay: OverlayView

    @Volatile private var recognizer: TextRecognizer? = null
    private val pemindaiKode: BarcodeScanner = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build()
    )
    private var hasilTerjemahan: List<Terjemahan> = emptyList()

    // Hanya dipakai di thread worker
    private val cacheTerjemahan = HashMap<String, String>()

    @Volatile private var jeda = false
    @Volatile private var sedangProses = false
    @Volatile private var terakhirJalan = 0L
    private val nomorOcr = AtomicInteger(0)
    private var gambarTerpilih = false

    // Diisi saat halaman ditutup, supaya hasil pengenalan yang terlambat tidak dipakai lagi
    @Volatile private var ditutup = false
    private var uriGambar: Uri? = null

    private val pilihGambar = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            bukaGambar(uri)
        } else if (!gambarTerpilih) {
            finish()
        }
    }

    private val mintaKamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { diberi ->
        if (diberi) {
            mulaiKamera()
        } else {
            tampilStatus(I18n.tr(this, "Izin kamera ditolak. Fitur kamera tidak bisa dipakai."))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_lens)

        root = findViewById(R.id.rootLens)
        previewLens = findViewById(R.id.previewLens)
        ivLens = findViewById(R.id.ivLens)
        tvStatus = findViewById(R.id.tvStatusLens)
        btnJeda = findViewById(R.id.btnJedaLens)
        btnSalinSemua = findViewById(R.id.btnSalinSemuaLens)
        btnPilih = findViewById(R.id.btnPilihLens)
        val btnTutup = findViewById<Button>(R.id.btnTutupLens)

        // Terjemahan digambar di lapisan ini. Ukurannya harus penuh, kalau tidak (WRAP_CONTENT) tidak ada yang tergambar
        overlay = OverlayView(this)
        root.addView(
            overlay,
            2,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        I18n.translateTree(this, root)
        overlay.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_UP) cariKotakDi(e.x, e.y)
            true
        }

        btnTutup.setOnClickListener { finish() }
        btnJeda.setOnClickListener { togelJeda() }
        btnSalinSemua.setOnClickListener { salinSemua() }
        btnPilih.setOnClickListener { pilihGambar.launch("image/*") }

        if (mode == MODE_GAMBAR) {
            previewLens.visibility = View.GONE
            btnJeda.visibility = View.GONE
            // Setelah layar diputar, gambar yang sama dibaca lagi tanpa membuka pemilih gambar
            val uriLama = savedInstanceState?.getString(KUNCI_URI)?.let { Uri.parse(it) }
            if (uriLama != null) {
                bukaGambar(uriLama)
            } else {
                tampilStatus(I18n.tr(this, "Pilih gambar yang berisi tulisan atau kode QR."))
                pilihGambar.launch("image/*")
            }
        } else {
            ivLens.visibility = View.GONE
            btnPilih.visibility = View.GONE
            tampilStatus(I18n.tr(this, "Arahkan kamera ke tulisan atau kode QR"))
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                mulaiKamera()
            } else {
                mintaKamera.launch(Manifest.permission.CAMERA)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        uriGambar?.let { outState.putString(KUNCI_URI, it.toString()) }
    }

    override fun onDestroy() {
        ditutup = true
        handler.removeCallbacksAndMessages(null)
        // Kamera dilepas lebih dulu (lewat super), baru pengenal dan thread ditutup
        super.onDestroy()
        recognizer?.close()
        recognizer = null
        pemindaiKode.close()
        analisisExecutor.shutdown()
        worker.shutdown()
    }

    // ---------- Mode gambar ----------

    /** Membuka gambar yang dipilih, lalu membaca tulisan dan kode QR-nya. */
    private fun bukaGambar(uri: Uri) {
        uriGambar = uri
        tampilStatus(I18n.tr(this, "Membaca gambar..."))
        Thread {
            val bmp: Bitmap? = try {
                muatGambar(uri)
            } catch (e: Exception) {
                null
            }
            handler.post {
                if (ditutup) return@post
                if (bmp == null) {
                    tampilStatus(I18n.tr(this, "Gambar tidak bisa dibuka"))
                    return@post
                }
                gambarTerpilih = true
                ivLens.setImageBitmap(bmp)
                bersihkanHasil()
                val rec = buatPengenal(asal)
                val nomor = nomorOcr.incrementAndGet()
                tampilStatus(I18n.tr(this, "Membaca tulisan di gambar..."))
                kenaliSemua(rec, InputImage.fromBitmap(bmp, 0), bmp.width, bmp.height, bmp, nomor) {
                    rec.close()
                }
            }
        }.start()
    }

    /** Membaca gambar dengan ukuran yang wajar, lalu memutarnya sesuai orientasi dari EXIF. */
    private fun muatGambar(uri: Uri): Bitmap {
        val ukuran = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, ukuran) }
        var contoh = 1
        while (max(ukuran.outWidth, ukuran.outHeight) / contoh > MAKS_SISI_GAMBAR) contoh *= 2
        val opsi = BitmapFactory.Options().apply { inSampleSize = contoh }
        val mentah = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opsi) }
            ?: throw IllegalStateException("gambar tidak bisa dibuka")
        val derajat = contentResolver.openInputStream(uri)?.use { aliran ->
            when (ExifInterface(aliran).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } ?: 0
        return putar(mentah, derajat)
    }

    private fun putar(bmp: Bitmap, derajat: Int): Bitmap {
        if (derajat == 0) return bmp
        val matriks = Matrix().apply { postRotate(derajat.toFloat()) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matriks, true)
    }

    // ---------- Mode kamera ----------

    /** Menyalakan kamera belakang. Setiap frame dibaca dengan pengenal tulisan dan pemindai QR. */
    private fun mulaiKamera() {
        recognizer?.close()
        recognizer = buatPengenal(asal)
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val seleksi = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .build()
                val preview = Preview.Builder().setResolutionSelector(seleksi).build()
                preview.setSurfaceProvider(previewLens.surfaceProvider)
                val analisis = ImageAnalysis.Builder()
                    .setResolutionSelector(seleksi)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analisis.setAnalyzer(analisisExecutor) { frame -> analisisFrame(frame) }
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analisis)
            } catch (e: Exception) {
                tampilStatus(I18n.tr(this, "Kamera tidak bisa dibuka") + ": " + e.message)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /**
     * Dipanggil untuk setiap frame. Hanya satu frame yang diproses dalam satu waktu,
     * dan frame baru dilewati kalau yang sebelumnya belum selesai atau masih terlalu cepat.
     */
    @OptIn(ExperimentalGetImage::class)
    private fun analisisFrame(frame: ImageProxy) {
        val sekarang = System.currentTimeMillis()
        val rec = recognizer
        val media = frame.image
        if (ditutup || jeda || sedangProses || rec == null || media == null || sekarang - terakhirJalan < JEDA_BACA_MS) {
            frame.close()
            return
        }
        terakhirJalan = sekarang
        sedangProses = true
        val putaran = frame.imageInfo.rotationDegrees
        val miring = putaran == 90 || putaran == 270
        val iw = if (miring) media.height else media.width
        val ih = if (miring) media.width else media.height
        val nomor = nomorOcr.incrementAndGet()
        try {
            // Frame baru boleh ditutup setelah semua pengenalan selesai, karena ML Kit masih memakai gambarnya
            kenaliSemua(rec, InputImage.fromMediaImage(media, putaran), iw, ih, null, nomor) {
                frame.close()
            }
        } catch (e: Exception) {
            // Pengenal sudah ditutup atau gagal dimulai: frame dilepas supaya kamera tidak macet
            sedangProses = false
            frame.close()
        }
    }

    // ---------- Pengenalan dan terjemahan ----------

    /**
     * Menjalankan pengenal tulisan dan pemindai QR pada gambar yang sama.
     * Hasil digabung dan diproses setelah dua-duanya selesai.
     */
    private fun kenaliSemua(
        rec: TextRecognizer,
        input: InputImage,
        iw: Int,
        ih: Int,
        bmp: Bitmap?,
        nomor: Int,
        selesai: () -> Unit
    ) {
        var teks: Text? = null
        var kode: List<Barcode> = emptyList()
        val sisa = AtomicInteger(2)
        val satuSelesai: () -> Unit = {
            if (sisa.decrementAndGet() == 0) {
                val deteksi = (teks?.let { ambilBaris(it) } ?: emptyList()) + kode.mapNotNull { ambilKode(it) }
                terjemahkanBaris(deteksi, iw, ih, bmp, nomor)
                selesai()
            }
        }

        rec.process(input)
            .addOnSuccessListener { hasil -> teks = hasil }
            .addOnCompleteListener { satuSelesai() }

        pemindaiKode.process(input)
            .addOnSuccessListener { hasil -> kode = hasil }
            .addOnCompleteListener { satuSelesai() }
    }

    /** Mengambil setiap baris tulisan beserta kotaknya. Baris yang terlalu pendek dilewati. */
    private fun ambilBaris(teks: Text): List<Deteksi> {
        val hasil = ArrayList<Deteksi>()
        for (blok in teks.textBlocks) {
            for (baris in blok.lines) {
                val kotak = baris.boundingBox ?: continue
                val isi = baris.text.trim()
                if (isi.length < 2) continue
                hasil.add(Deteksi(RectF(kotak), isi, qr = false))
            }
        }
        return hasil
    }

    /** Mengambil isi kode QR beserta kotaknya. */
    private fun ambilKode(kode: Barcode): Deteksi? {
        val kotak = kode.boundingBox ?: return null
        val isi = kode.rawValue?.trim().orEmpty()
        if (isi.isEmpty()) return null
        return Deteksi(RectF(kotak), isi, qr = true)
    }

    /** Menerjemahkan teks yang terbaca di thread worker, lalu menggambarnya di layar. */
    private fun terjemahkanBaris(
        deteksi: List<Deteksi>,
        iw: Int,
        ih: Int,
        bmp: Bitmap?,
        nomor: Int
    ) {
        if (ditutup || nomor != nomorOcr.get()) {
            sedangProses = false
            return
        }
        if (deteksi.isEmpty()) {
            sedangProses = false
            bersihkanHasil()
            tampilStatus(I18n.tr(this, "Tidak ada tulisan atau kode QR yang terbaca"))
            return
        }
        val chosen = if (asal == "auto") null else asal
        // Link yang hanya berisi alamat tidak diterjemahkan, supaya alamatnya tidak berubah
        val perluTerjemah = deteksi.filter { !adalahLinkSaja(it.teks) }.map { it.teks }
        // Warna kotak diambil dari gambar yang sama. Di kamera, kalau gambarnya tidak tersedia, dipakai putih dan hitam
        val warna = deteksi.map { if (bmp != null) warnaLatar(bmp, it.kotak) else Pair(Color.WHITE, Color.BLACK) }

        if (perluTerjemah.isEmpty()) {
            sedangProses = false
            tampilkanTerjemahan(deteksi, emptyList(), warna, iw, ih)
            return
        }
        tampilStatus(I18n.tr(this, "Menerjemahkan..."))

        worker.execute {
            val hasil = runCatching {
                if (cacheTerjemahan.size > MAKS_CACHE) cacheTerjemahan.clear()
                val kurang = perluTerjemah.filter { !cacheTerjemahan.containsKey(it) }.distinct()
                if (kurang.isNotEmpty()) {
                    val terjemahan = Translator.translateMixed(kurang, chosen, tujuan)
                    kurang.forEachIndexed { i, teks ->
                        val hasilTeks = terjemahan.getOrElse(i) { "" }
                        // Yang kosong (model belum ada) tidak disimpan, supaya dicoba lagi nanti
                        if (hasilTeks.isNotEmpty()) cacheTerjemahan[teks] = hasilTeks
                    }
                }
                perluTerjemah.map { cacheTerjemahan[it].orEmpty() }
            }
            handler.post {
                sedangProses = false
                if (ditutup || nomor != nomorOcr.get()) return@post
                hasil
                    .onSuccess { daftar -> tampilkanTerjemahan(deteksi, daftar, warna, iw, ih) }
                    .onFailure { e -> tampilStatus(I18n.tr(this, "Gagal menerjemahkan: ") + e.message?.take(80)) }
            }
        }
    }

    /**
     * Menggambar hasil di atas posisi aslinya. [terjemahan] hanya berisi teks yang diterjemahkan,
     * urutannya sama dengan deteksi yang tidak berupa link saja.
     */
    private fun tampilkanTerjemahan(
        deteksi: List<Deteksi>,
        terjemahan: List<String>,
        warna: List<Pair<Int, Int>>,
        iw: Int,
        ih: Int
    ) {
        val vw = overlay.width.toFloat()
        val vh = overlay.height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        val loc = IntArray(2)
        overlay.getLocationOnScreen(loc)

        val items = ArrayList<OverlayView.Item>()
        val hasil = ArrayList<Terjemahan>()
        var k = 0
        for (i in deteksi.indices) {
            val d = deteksi[i]
            val linkSaja = adalahLinkSaja(d.teks)
            val tampil = if (linkSaja) d.teks else terjemahan.getOrElse(k++) { "" }.trim()
            val link = cariLink(d.teks)
            // Tidak ada yang berubah dan tidak ada link: tidak perlu digambar
            if (!linkSaja && link == null && (tampil.isEmpty() || tampil.equals(d.teks, ignoreCase = true))) continue

            val lokal = petakKeLayar(d.kotak, iw, ih, vw, vh)
            // OverlayView memakai koordinat layar, jadi posisi overlay ditambahkan di sini
            val layar = RectF(lokal)
            layar.offset(loc[0].toFloat(), loc[1].toFloat())
            val (bg, fg) = if (linkSaja) Pair(WARNA_LINK_BG, WARNA_LINK_FG) else warna[i]
            items.add(OverlayView.Item(layar, tampil, bg, fg))
            hasil.add(Terjemahan(d.teks, tampil, lokal, link))
        }
        hasilTerjemahan = hasil
        overlay.setItems(items)
        btnSalinSemua.isEnabled = hasil.isNotEmpty()
        tampilStatus(
            if (hasil.isEmpty()) I18n.tr(this, "Sudah dalam bahasa tujuan")
            else I18n.tr(this, "Ketuk kotak untuk detail atau link")
        )
    }

    /**
     * Mengubah kotak dari koordinat gambar ke koordinat overlay.
     * Di galeri gambar ditampilkan utuh (fit), di kamera gambar mengisi layar (fill).
     */
    private fun petakKeLayar(kotak: RectF, iw: Int, ih: Int, vw: Float, vh: Float): RectF {
        val skala = if (mode == MODE_GAMBAR) min(vw / iw, vh / ih) else max(vw / iw, vh / ih)
        val dx = (vw - iw * skala) / 2f
        val dy = (vh - ih * skala) / 2f
        return RectF(
            kotak.left * skala + dx,
            kotak.top * skala + dy,
            kotak.right * skala + dx,
            kotak.bottom * skala + dy
        )
    }

    /** Warna latar dan warna tulisan dari sekitar baris, dengan median supaya piksel tulisan tidak ikut. */
    private fun warnaLatar(bmp: Bitmap, kotak: RectF): Pair<Int, Int> {
        val standar = Pair(Color.WHITE, Color.BLACK)
        if (bmp.isRecycled) return standar
        return try {
            val kiri = kotak.left.toInt()
            val kanan = kotak.right.toInt()
            val atas = kotak.top.toInt()
            val bawah = kotak.bottom.toInt()
            val merah = ArrayList<Int>()
            val hijau = ArrayList<Int>()
            val biru = ArrayList<Int>()
            fun ambil(x: Int, y: Int) {
                if (x < 0 || y < 0 || x >= bmp.width || y >= bmp.height) return
                val c = bmp.getPixel(x, y)
                merah.add(Color.red(c))
                hijau.add(Color.green(c))
                biru.add(Color.blue(c))
            }
            val langkahX = maxOf(1, (kanan - kiri) / 6)
            val langkahY = maxOf(1, (bawah - atas) / 4)
            for (x in kiri..kanan step langkahX) {
                ambil(x, atas - 3)
                ambil(x, bawah + 3)
            }
            for (y in atas..bawah step langkahY) {
                ambil(kiri - 3, y)
                ambil(kanan + 3, y)
            }
            if (merah.isEmpty()) return standar
            merah.sort()
            hijau.sort()
            biru.sort()
            val tengah = merah.size / 2
            val r = merah[tengah]
            val g = hijau[tengah]
            val b = biru[tengah]
            val terang = 0.299 * r + 0.587 * g + 0.114 * b > 140
            Pair(Color.rgb(r, g, b), if (terang) Color.BLACK else Color.WHITE)
        } catch (e: Exception) {
            standar
        }
    }

    // ---------- Link ----------

    /** Mencari URL di dalam teks. Mengembalikan null kalau tidak ada. */
    private fun cariLink(teks: String): String? {
        val cocok = POLA_LINK.find(teks)?.value ?: return null
        val bersih = cocok.trimEnd('.', ',', ';', ':', ')', '"', '\'')
        return if (bersih.isEmpty()) null else bersih
    }

    /** Teks yang hampir seluruhnya berupa link, misalnya hasil scan QR berisi alamat situs. */
    private fun adalahLinkSaja(teks: String): Boolean {
        val bersih = teks.trim()
        val link = cariLink(bersih) ?: return false
        return link.length >= bersih.length * 0.9
    }

    /** Menambahkan https:// kalau link tidak punya skema, supaya bisa dibuka. */
    private fun normalisasiLink(raw: String): String {
        val bersih = raw.trim()
        return if (bersih.startsWith("http://", ignoreCase = true) || bersih.startsWith("https://", ignoreCase = true)) {
            bersih
        } else {
            "https://$bersih"
        }
    }

    private fun bukaLink(raw: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(normalisasiLink(raw))))
        } catch (e: ActivityNotFoundException) {
            toast(I18n.tr(this, "Tidak ada aplikasi untuk membuka link"))
        }
    }

    // ---------- Interaksi ----------

    /** Mencari kotak di titik yang disentuh, lalu menampilkan detailnya dengan tombol yang sesuai. */
    private fun cariKotakDi(x: Float, y: Float) {
        val kena = hasilTerjemahan.firstOrNull { t ->
            val area = RectF(t.kotakLokal)
            area.inset(-12f, -12f)
            area.contains(x, y)
        } ?: return

        val link = kena.link
        var pesan = I18n.tr(this, "Asli") + ":\n" + kena.asli + "\n\n" +
            I18n.tr(this, "Terjemahan") + ":\n" + kena.tampil
        if (link != null) pesan += "\n\nLink: " + link

        val kotak = AlertDialog.Builder(this)
            .setTitle(I18n.tr(this, "Detail"))
            .setMessage(pesan)
            .setNegativeButton(I18n.tr(this, "Tutup"), null)
        if (link != null) {
            kotak.setPositiveButton(I18n.tr(this, "Buka link")) { _, _ -> bukaLink(link) }
            kotak.setNeutralButton(I18n.tr(this, "Salin link")) { _, _ -> salin(link) }
        } else {
            kotak.setPositiveButton(I18n.tr(this, "Salin")) { _, _ -> salin(kena.tampil) }
            kotak.setNeutralButton(I18n.tr(this, "Bacakan")) { _, _ -> bacakan(kena.tampil, tujuan) }
        }
        kotak.show()
    }

    private fun togelJeda() {
        jeda = !jeda
        btnJeda.text = if (jeda) I18n.tr(this, "Lanjut") else I18n.tr(this, "Jeda")
        tampilStatus(
            if (jeda) I18n.tr(this, "Dijeda. Hasil terakhir tetap tampil.")
            else I18n.tr(this, "Arahkan kamera ke tulisan atau kode QR")
        )
    }

    private fun salin(teks: String) {
        val papan = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        papan.setPrimaryClip(ClipData.newPlainText("RTTS", teks))
        toast(I18n.tr(this, "Disalin"))
    }

    private fun salinSemua() {
        if (hasilTerjemahan.isEmpty()) return
        salin(hasilTerjemahan.joinToString("\n") { it.tampil })
    }

    private fun bacakan(teks: String, kode: String) {
        val masalah = Speaker.speak(teks, kode)
        if (masalah != null) toast(masalah)
    }

    private fun bersihkanHasil() {
        hasilTerjemahan = emptyList()
        overlay.setItems(emptyList())
        btnSalinSemua.isEnabled = false
    }

    private fun tampilStatus(teks: String) {
        tvStatus.text = teks
    }

    private fun toast(pesan: String) {
        Toast.makeText(this, pesan, Toast.LENGTH_SHORT).show()
    }

    /** Pengenal tulisan sesuai bahasa asal, sama seperti layanan layar. Mode Otomatis memakai pengenal Jepang. */
    private fun buatPengenal(kode: String): TextRecognizer =
        when (Languages.byCode(kode, Languages.SOURCE).script) {
            Script.LATIN -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            Script.CHINESE -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            Script.JAPANESE -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            Script.KOREAN -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
        }

    companion object {
        const val EXTRA_MODE = "mode"
        const val EXTRA_SOURCE = "source"
        const val EXTRA_TARGET = "target"
        const val MODE_GAMBAR = "gambar"
        const val MODE_KAMERA = "kamera"
        private const val KUNCI_URI = "uri_gambar"

        // Jeda antar pembacaan frame kamera, supaya HP tidak terlalu panas dan hasil tidak berkedip
        private const val JEDA_BACA_MS = 700L
        private const val MAKS_SISI_GAMBAR = 2048
        private const val MAKS_CACHE = 2000

        // URL dengan skema, www., atau nama situs dengan akhiran umum (misalnya .com, .co.id, .id)
        private val POLA_LINK = Regex(
            """(?i)(https?://\S+|www\.\S+|[a-z0-9-]+(\.[a-z0-9-]+)*\.(com|co\.id|id|net|org|io|app|dev|me|info|xyz|ac\.id|go\.id|web\.id|sch\.id)(/\S*)?)"""
        )
        private val WARNA_LINK_BG = Color.rgb(227, 242, 253)
        private val WARNA_LINK_FG = Color.rgb(13, 71, 161)
    }
}
