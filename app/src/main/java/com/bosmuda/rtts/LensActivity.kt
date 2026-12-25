package com.bosmuda.rtts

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
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

/**
 * Terjemahan langsung di atas tulisan, dengan cara yang mirip Google Lens.
 * - Mode gambar: foto dipilih dari galeri. Gambar bisa di-zoom dan digeser, teks bisa dipilih dengan jari
 *   (tahan lalu geser pegangan), lalu bisa disalin, dibacakan, diterjemahkan, atau dicari di web.
 * - Mode kamera: kamera langsung. Tulisan dan kode QR dibaca terus-menerus, dan kamera bisa di-zoom dengan cubitan.
 * Link, nomor telepon, dan email dikenali dari tulisan maupun dari QR. Ketuk kotak untuk membuka atau menyalin,
 * melihat teks asli, menelepon, mengirim email, menyalin, atau membacakan.
 */
class LensActivity : ComponentActivity() {

    /** Satu hasil pembacaan. [kotak] dan [teks] siap digambar, [qr] menandai hasil dari kode QR. */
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

    /** Satu kata atau potongan tulisan dari pengenal, beserta kotaknya di koordinat gambar. */
    private data class Elemen(
        val teks: String,
        val kotakGambar: RectF,
        val baris: Int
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
    private lateinit var btnTanya: Button
    private lateinit var btnSalinAsli: Button
    private lateinit var tvSaklarTerjemahan: TextView
    private lateinit var tvSaklarAsli: TextView
    // Teks yang tampil di gambar: terjemahan (default) atau asli
    private var tampilAsli = false
    // Data terakhir untuk menggambar kotak, supaya bisa digambar ulang saat saklar diubah
    private var terakhirDeteksi: List<Deteksi> = emptyList()
    private var terakhirTerjemahan: List<String> = emptyList()
    private var terakhirWarna: List<Pair<Int, Int>> = emptyList()
    private var terakhirIw = 0
    private var terakhirIh = 0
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

    // Zoom dan geser gambar (mode gambar). Matriks akhir = matriks dasar (muat di layar) lalu geser dan zoom
    private val matriksDasar = Matrix()
    private val matriksGeser = Matrix()
    private val matriksTampil = Matrix()
    private var skalaZoom = 1f
    private var lebarGambar = 0
    private var tinggiGambar = 0
    private lateinit var pendeteksiSkala: ScaleGestureDetector
    private lateinit var pendeteksiKetuk: GestureDetector

    // Kamera yang sedang menyala (mode kamera), dipakai untuk zoom dengan cubitan
    private var kamera: Camera? = null

    // Teks per kata dari hasil pengenal terakhir, dan pilihan teks yang sedang dibuat
    private var elemenTerakhir: List<Elemen> = emptyList()
    private var iwTerakhir = 0
    private var ihTerakhir = 0
    private var selMulai = -1
    private var selAkhir = -1
    private var arahSeret = ARAH_TIDAK

    private val sorotPaint = Paint().apply {
        style = Paint.Style.FILL
        color = Color.argb(90, 33, 150, 243)
    }
    private val pegangPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.rgb(33, 150, 243)
    }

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

    /** Tombol Tanya AI hanya terlihat kalau Fitur AI sedang dinyalakan di Pengaturan. */
    private fun segarkanTombolAi() {
        btnTanya.visibility = if (Gemini.aktif()) View.VISIBLE else View.GONE
    }

    override fun onResume() {
        super.onResume()
        // Saklar Fitur AI bisa berubah selama layar ini ada di belakang
        if (::btnTanya.isInitialized) segarkanTombolAi()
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
        btnTanya = findViewById(R.id.btnTanyaLens)
        btnSalinAsli = findViewById(R.id.btnSalinAsliLens)
        tvSaklarTerjemahan = findViewById(R.id.tvSaklarTerjemahan)
        tvSaklarAsli = findViewById(R.id.tvSaklarAsli)
        perbaruiSaklar()
        // Tombol Tanya AI hanya ada kalau Fitur AI dinyalakan di Pengaturan (dicek lagi tiap onResume)
        segarkanTombolAi()
        btnPilih = findViewById(R.id.btnPilihLens)
        val btnTutup = findViewById<Button>(R.id.btnTutupLens)

        // Terjemahan digambar di lapisan ini. Ukurannya harus penuh, kalau tidak (WRAP_CONTENT) tidak ada yang tergambar
        overlay = OverlayView(this)
        root.addView(
            overlay,
            2,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        // Sorotan pilihan teks dan pegangannya digambar di atas kotak, dengan matriks yang sama
        overlay.lapisanTambahan = { kanvas -> gambarSorotan(kanvas) }
        I18n.translateTree(this, root)

        pendeteksiSkala = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detektor: ScaleGestureDetector): Boolean {
                if (mode == MODE_GAMBAR) zoomGambar(detektor.scaleFactor, detektor.focusX, detektor.focusY)
                else zoomKamera(detektor.scaleFactor)
                return true
            }
        })
        pendeteksiKetuk = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                ketukAt(e.x, e.y)
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (mode == MODE_GAMBAR) resetZoom()
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                mulaiPilih(e.x, e.y)
            }

            override fun onScroll(awal: MotionEvent?, e: MotionEvent, dx: Float, dy: Float): Boolean {
                // Geser gambar hanya saat sedang di-zoom dan tidak sedang memilih teks
                if (mode == MODE_GAMBAR && skalaZoom > 1f && arahSeret == ARAH_TIDAK) geserGambar(-dx, -dy)
                return true
            }
        })
        overlay.setOnTouchListener { _, e -> tanganiSentuhan(e) }
        // Matriks dihitung ulang setiap kali ukuran layar berubah, misalnya saat layar diputar
        overlay.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> perbaruiMatriks() }

        btnTutup.setOnClickListener { finish() }
        btnJeda.setOnClickListener { togelJeda() }
        btnSalinSemua.setOnClickListener { salinSemua() }
        btnTanya.setOnClickListener { tanyaSemua() }
        btnSalinAsli.setOnClickListener { salinAsli() }
        tvSaklarTerjemahan.setOnClickListener { pilihTampilan(false) }
        tvSaklarAsli.setOnClickListener { pilihTampilan(true) }
        btnPilih.setOnClickListener { pilihGambar.launch("image/*") }

        if (mode == MODE_GAMBAR) {
            previewLens.visibility = View.GONE
            btnJeda.visibility = View.GONE
            ivLens.scaleType = ImageView.ScaleType.MATRIX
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
                lebarGambar = bmp.width
                tinggiGambar = bmp.height
                skalaZoom = 1f
                matriksGeser.reset()
                perbaruiMatriks()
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

    // ---------- Zoom dan geser ----------

    /** Menghitung ulang posisi gambar di layar: dasar (muat di layar) lalu ditambah zoom dan geser. */
    private fun perbaruiMatriks() {
        if (mode != MODE_GAMBAR) return
        val vw = overlay.width.toFloat()
        val vh = overlay.height.toFloat()
        if (lebarGambar <= 0 || tinggiGambar <= 0 || vw <= 0f || vh <= 0f) return
        val skala = min(vw / lebarGambar, vh / tinggiGambar)
        matriksDasar.reset()
        matriksDasar.setScale(skala, skala)
        matriksDasar.postTranslate((vw - lebarGambar * skala) / 2f, (vh - tinggiGambar * skala) / 2f)
        matriksTampil.set(matriksDasar)
        matriksTampil.postConcat(matriksGeser)
        ivLens.imageMatrix = matriksTampil
        overlay.matriks = matriksTampil
    }

    /** Matriks yang akan dipakai kalau [geser] diterapkan, dipakai untuk membatasi geser sebelum ditampilkan. */
    private fun matriksSesudah(geser: Matrix): Matrix {
        val hasil = Matrix(matriksDasar)
        hasil.postConcat(geser)
        return hasil
    }

    private fun zoomGambar(faktor: Float, fokusX: Float, fokusY: Float) {
        val baru = (skalaZoom * faktor).coerceIn(ZOOM_MIN, ZOOM_MAKS)
        val perubahan = baru / skalaZoom
        if (perubahan == 1f) return
        matriksGeser.postScale(perubahan, perubahan, fokusX, fokusY)
        skalaZoom = baru
        batasiGeser()
        perbaruiMatriks()
    }

    private fun geserGambar(dx: Float, dy: Float) {
        matriksGeser.postTranslate(dx, dy)
        batasiGeser()
        perbaruiMatriks()
    }

    private fun resetZoom() {
        skalaZoom = 1f
        matriksGeser.reset()
        perbaruiMatriks()
    }

    /** Gambar tidak boleh digeser sampai hilang dari layar. Kalau tidak di-zoom, posisinya kembali ke tengah. */
    private fun batasiGeser() {
        if (skalaZoom <= 1f) {
            skalaZoom = 1f
            matriksGeser.reset()
            return
        }
        val vw = overlay.width.toFloat()
        val vh = overlay.height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        val gambar = RectF(0f, 0f, lebarGambar.toFloat(), tinggiGambar.toFloat())
        matriksSesudah(matriksGeser).mapRect(gambar)

        val dx = if (gambar.width() <= vw) {
            (vw - gambar.width()) / 2f - gambar.left
        } else when {
            gambar.left > 0f -> -gambar.left
            gambar.right < vw -> vw - gambar.right
            else -> 0f
        }
        val dy = if (gambar.height() <= vh) {
            (vh - gambar.height()) / 2f - gambar.top
        } else when {
            gambar.top > 0f -> -gambar.top
            gambar.bottom < vh -> vh - gambar.bottom
            else -> 0f
        }
        if (dx != 0f || dy != 0f) matriksGeser.postTranslate(dx, dy)
    }

    /** Zoom kamera dengan cubitan, dibatasi sesuai kemampuan kamera di HP ini. */
    private fun zoomKamera(faktor: Float) {
        val cam = kamera ?: return
        val info = cam.cameraInfo.zoomState.value ?: return
        val baru = (info.zoomRatio * faktor).coerceIn(info.minZoomRatio, info.maxZoomRatio)
        cam.cameraControl.setZoomRatio(baru)
    }

    // ---------- Sentuhan ----------

    /** Semua sentuhan di halaman ini lewat sini: zoom, geser, ketuk, dan pilih teks. */
    private fun tanganiSentuhan(e: MotionEvent): Boolean {
        pendeteksiSkala.onTouchEvent(e)
        pendeteksiKetuk.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                arahSeret = if (mode == MODE_GAMBAR && rentangPilihan() != null) arahPegangan(e.x, e.y) else ARAH_TIDAK
            }
            MotionEvent.ACTION_MOVE -> {
                if (arahSeret != ARAH_TIDAK && e.pointerCount == 1) seretPilihan(e.x, e.y)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val setelahTahanLama = arahSeret == ARAH_PERLUAS
                arahSeret = ARAH_TIDAK
                // Setelah teks dipilih dengan tahan lalu geser, menu aksinya langsung muncul
                if (setelahTahanLama && e.actionMasked == MotionEvent.ACTION_UP && teksPilihan().isNotBlank()) {
                    tawarkanAksi()
                }
            }
        }
        return true
    }

    /** Titik sentuhan di layar diubah ke koordinat gambar (sebelum zoom dan geser). */
    private fun keBase(x: Float, y: Float): PointF {
        val p = floatArrayOf(x, y)
        val terbalik = Matrix()
        if (matriksTampil.invert(terbalik)) terbalik.mapPoints(p)
        return PointF(p[0], p[1])
    }

    /** Ketuk: kalau ada pilihan teks, ketuk di dalamnya membuka menu aksi. Di luar pilihan, pilihan dihapus. */
    private fun ketukAt(x: Float, y: Float) {
        val p = keBase(x, y)
        val r = rentangPilihan()
        if (r != null) {
            if (cariElemenDi(p.x, p.y) in r) {
                tawarkanAksi()
                return
            }
            hapusPilihan()
        }
        cariKotakDi(p.x, p.y)
    }

    // ---------- Pilih teks ----------

    /** Tahan di atas kata untuk mulai memilih. Kata lain bisa dipilih dengan menggeser jari. */
    private fun mulaiPilih(x: Float, y: Float) {
        if (mode != MODE_GAMBAR || elemenTerakhir.isEmpty()) return
        val p = keBase(x, y)
        val i = cariElemenDi(p.x, p.y)
        if (i < 0) return
        selMulai = i
        selAkhir = i
        arahSeret = ARAH_PERLUAS
        overlay.invalidate()
    }

    /** Menentukan pegangan mana yang disentuh: pegangan awal, pegangan akhir, atau tidak ada. */
    private fun arahPegangan(x: Float, y: Float): Int {
        val r = rentangPilihan() ?: return ARAH_TIDAK
        val p = keBase(x, y)
        val awal = elemenLokal(r.first)
        val akhir = elemenLokal(r.last)
        val jarakAwal = jarak(p.x, p.y, awal.left, awal.bottom)
        val jarakAkhir = jarak(p.x, p.y, akhir.right, akhir.bottom)
        return when {
            jarakAwal <= TOLERANSI_PEGANGAN && jarakAwal <= jarakAkhir -> ARAH_MULAI
            jarakAkhir <= TOLERANSI_PEGANGAN -> ARAH_AKHIR
            else -> ARAH_TIDAK
        }
    }

    private fun seretPilihan(x: Float, y: Float) {
        if (rentangPilihan() == null) return
        val p = keBase(x, y)
        val i = cariElemenDekat(p.x, p.y)
        if (i < 0) return
        when (arahSeret) {
            ARAH_MULAI -> selMulai = i
            ARAH_AKHIR, ARAH_PERLUAS -> selAkhir = i
        }
        overlay.invalidate()
    }

    private fun rentangPilihan(): IntRange? {
        // Indeks harus masih di dalam daftar elemen, supaya tidak keluar batas kalau daftarnya sudah berganti
        val n = elemenTerakhir.size
        if (selMulai < 0 || selAkhir < 0 || selMulai >= n || selAkhir >= n) return null
        return min(selMulai, selAkhir)..max(selMulai, selAkhir)
    }

    /** Teks yang dipilih, dengan spasi antar kata di baris yang sama dan baris baru di antara baris. */
    private fun teksPilihan(): String {
        val r = rentangPilihan() ?: return ""
        val sb = StringBuilder()
        var barisLalu = -1
        for (i in r) {
            val e = elemenTerakhir[i]
            if (sb.isNotEmpty()) sb.append(if (e.baris == barisLalu) " " else "\n")
            sb.append(e.teks)
            barisLalu = e.baris
        }
        return sb.toString()
    }

    private fun hapusPilihan() {
        selMulai = -1
        selAkhir = -1
        arahSeret = ARAH_TIDAK
        overlay.invalidate()
    }

    /** Kotak elemen dalam koordinat overlay (sebelum zoom), sama dengan kotak terjemahan. */
    private fun elemenLokal(i: Int): RectF {
        val vw = overlay.width.toFloat()
        val vh = overlay.height.toFloat()
        return petakKeLayar(elemenTerakhir[i].kotakGambar, iwTerakhir, ihTerakhir, vw, vh)
    }

    /** Elemen yang berada tepat di titik ini, atau -1 kalau tidak ada. */
    private fun cariElemenDi(bx: Float, by: Float): Int {
        for (i in elemenTerakhir.indices) {
            val k = RectF(elemenLokal(i))
            k.inset(-8f, -8f)
            if (k.contains(bx, by)) return i
        }
        return -1
    }

    /** Elemen terdekat dari titik ini. Dipakai saat menggeser pegangan, supaya tetap bisa di luar kata. */
    private fun cariElemenDekat(bx: Float, by: Float): Int {
        var terbaik = -1
        var jarakTerbaik = Float.MAX_VALUE
        for (i in elemenTerakhir.indices) {
            val k = elemenLokal(i)
            val dx = max(max(k.left - bx, 0f), bx - k.right)
            val dy = max(max(k.top - by, 0f), by - k.bottom)
            val jarakKotak = dx * dx + dy * dy
            if (jarakKotak < jarakTerbaik) {
                jarakTerbaik = jarakKotak
                terbaik = i
            }
        }
        return terbaik
    }

    private fun jarak(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x1 - x2
        val dy = y1 - y2
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    /** Sorotan kata yang dipilih, dengan pegangan di awal dan akhir pilihan. */
    private fun gambarSorotan(kanvas: Canvas) {
        val r = rentangPilihan() ?: return
        // Lapisan ini digambar dalam koordinat layar (sama seperti kotak), jadi posisinya ditambah posisi overlay
        for (i in r) kanvas.drawRect(keLayar(elemenLokal(i)), sorotPaint)
        val awal = keLayar(elemenLokal(r.first))
        val akhir = keLayar(elemenLokal(r.last))
        kanvas.drawCircle(awal.left, awal.bottom, JARI_PEGANGAN, pegangPaint)
        kanvas.drawCircle(akhir.right, akhir.bottom, JARI_PEGANGAN, pegangPaint)
    }

    /** Mengubah kotak dari koordinat jendela ke koordinat layar, sama seperti kotak terjemahan. */
    private fun keLayar(kotak: RectF): RectF {
        val loc = IntArray(2)
        overlay.getLocationOnScreen(loc)
        return RectF(kotak).apply { offset(loc[0].toFloat(), loc[1].toFloat()) }
    }

    /** Menu aksi untuk teks yang dipilih: salin, dengarkan, terjemahkan, atau cari di web. */
    private fun tawarkanAksi() {
        val teks = teksPilihan()
        if (teks.isBlank()) return
        val pilihan = ArrayList<CharSequence>()
        pilihan.add(I18n.tr(this, "Salin"))
        pilihan.add(I18n.tr(this, "Dengarkan"))
        pilihan.add(I18n.tr(this, "Terjemahkan"))
        pilihan.add(I18n.tr(this, "Cari di web"))
        // Pilihan kelima hanya ada kalau Fitur AI dinyalakan
        if (Gemini.aktif()) pilihan.add(I18n.tr(this, "Tanya AI"))
        AlertDialog.Builder(this)
            .setTitle(I18n.tr(this, "Teks terpilih"))
            .setMessage(teks)
            .setItems(pilihan.toTypedArray()) { _, which ->
                when (which) {
                    0 -> salin(teks)
                    1 -> bacakan(teks, if (asal == "auto") tujuan else asal)
                    2 -> terjemahkanPilihan(teks)
                    3 -> cariDiWeb(teks)
                    4 -> tanyaAi(teks)
                }
            }
            .setNegativeButton(I18n.tr(this, "Batal"), null)
            .show()
    }

    /** Menerjemahkan teks pilihan di thread worker, lalu menampilkan hasilnya. */
    private fun terjemahkanPilihan(teks: String) {
        val chosen = if (asal == "auto") null else asal
        worker.execute {
            val hasil = runCatching { Translator.translateMixed(listOf(teks), chosen, tujuan).firstOrNull().orEmpty() }
            handler.post {
                if (ditutup) return@post
                hasil
                    .onSuccess { terjemahan ->
                        if (terjemahan.isBlank()) {
                            toast(I18n.tr(this, "Terjemahan kosong. Pastikan model bahasa sudah diunduh."))
                            return@onSuccess
                        }
                        AlertDialog.Builder(this)
                            .setTitle(I18n.tr(this, "Terjemahan"))
                            .setMessage(terjemahan)
                            .setPositiveButton(I18n.tr(this, "Salin")) { _, _ -> salin(terjemahan) }
                            .setNeutralButton(I18n.tr(this, "Dengarkan")) { _, _ -> bacakan(terjemahan, tujuan) }
                            .setNegativeButton(I18n.tr(this, "Tutup"), null)
                            .show()
                    }
                    .onFailure { e -> toast(I18n.tr(this, "Gagal menerjemahkan: ") + e.message?.take(80)) }
            }
        }
    }

    /** Tombol Tanya AI: bahan pertanyaannya semua tulisan asli yang terbaca di gambar atau kamera. */
    private fun tanyaSemua() {
        val konteks = hasilTerjemahan.joinToString("\n") { it.asli }
        if (konteks.isBlank()) {
            toast(I18n.tr(this, "Belum ada tulisan yang terbaca."))
            return
        }
        tanyaAi(konteks)
    }

    /** Menampilkan kotak pertanyaan untuk Gemini. [konteks] adalah tulisan yang jadi bahan pertanyaan. */
    private fun tanyaAi(konteks: String) {
        if (!Gemini.aktif()) return
        TanyaAi.mulai(this, konteks, tujuan)
    }

    private fun cariDiWeb(teks: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(teks))))
        } catch (e: ActivityNotFoundException) {
            toast(I18n.tr(this, "Tidak ada aplikasi untuk membuka link"))
        }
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
                kamera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analisis)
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
        // Frame hanya boleh ditutup sekali, karena bisa dipanggil dari dua jalur (sukses dan gagal)
        val sudahTutup = AtomicBoolean(false)
        val tutupFrame = { if (sudahTutup.compareAndSet(false, true)) frame.close() }
        try {
            // Frame baru boleh ditutup setelah semua pengenalan selesai, karena ML Kit masih memakai gambarnya
            kenaliSemua(rec, InputImage.fromMediaImage(media, putaran), iw, ih, null, nomor) {
                tutupFrame()
            }
        } catch (e: Exception) {
            // Pengenal sudah ditutup atau gagal dimulai: frame dilepas supaya kamera tidak macet
            sedangProses = false
            tutupFrame()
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
                // Pilihan teks lama tidak berlaku lagi setelah ada hasil baru
                hapusPilihan()
                elemenTerakhir = teks?.let { ambilElemen(it) } ?: emptyList()
                iwTerakhir = iw
                ihTerakhir = ih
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

    /** Mengambil setiap kata atau potongan tulisan, supaya bisa dipilih dengan jari. */
    private fun ambilElemen(teks: Text): List<Elemen> {
        val hasil = ArrayList<Elemen>()
        var nomorBaris = 0
        for (blok in teks.textBlocks) {
            for (baris in blok.lines) {
                for (el in baris.elements) {
                    val kotak = el.boundingBox ?: continue
                    val isi = el.text.trim()
                    if (isi.isEmpty()) continue
                    hasil.add(Elemen(isi, RectF(kotak), nomorBaris))
                }
                nomorBaris++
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
     * Setiap kotak dicatat untuk diketuk, termasuk yang teksnya tidak berubah (misalnya nomor telepon).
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
        // Disimpan supaya kotak bisa digambar ulang saat saklar Terjemahan atau Asli diubah
        terakhirDeteksi = deteksi
        terakhirTerjemahan = terjemahan
        terakhirWarna = warna
        terakhirIw = iw
        terakhirIh = ih
        val loc = IntArray(2)
        overlay.getLocationOnScreen(loc)

        val items = ArrayList<OverlayView.Item>()
        val hasil = ArrayList<Terjemahan>()
        var k = 0
        // Baris yang hasilnya kosong, biasanya karena model bahasanya belum ada di HP
        var kosong = 0
        for (i in deteksi.indices) {
            val d = deteksi[i]
            val linkSaja = adalahLinkSaja(d.teks)
            val tampil = if (linkSaja) d.teks else terjemahan.getOrElse(k++) { "" }.trim()
            if (!linkSaja && tampil.isEmpty()) kosong++
            // Alamat email memuat nama domain yang mirip link, jadi email didahulukan
            val link = if (cariEmail(d.teks) != null) null else cariLink(d.teks)
            val tidakBerubah = !linkSaja && link == null && (tampil.isEmpty() || tampil.equals(d.teks, ignoreCase = true))

            val lokal = petakKeLayar(d.kotak, iw, ih, vw, vh)
            // OverlayView memakai koordinat layar, jadi posisi overlay ditambahkan di sini
            val layar = RectF(lokal)
            layar.offset(loc[0].toFloat(), loc[1].toFloat())
            // Kotak yang teksnya tidak berubah tidak digambar (tanpa garis biru), tetapi tetap dicatat di hasil supaya bisa diketuk
            if (!tidakBerubah) {
                val (bg, fg) = if (linkSaja) Pair(WARNA_LINK_BG, WARNA_LINK_FG) else warna[i]
                items.add(OverlayView.Item(layar, if (tampilAsli) d.teks else tampil, bg, fg))
            }
            hasil.add(Terjemahan(d.teks, if (tidakBerubah) d.teks else tampil, lokal, link))
        }
        hasilTerjemahan = hasil
        overlay.setItems(items)
        btnSalinSemua.isEnabled = hasil.isNotEmpty()
        btnSalinAsli.isEnabled = hasil.isNotEmpty()
        btnTanya.isEnabled = hasil.isNotEmpty()
        tampilStatus(
            when {
                hasil.isEmpty() -> I18n.tr(this, "Sudah dalam bahasa tujuan")
                kosong > 0 -> I18n.tr(this, "Sebagian tulisan belum bisa diterjemahkan (model bahasanya belum diunduh)")
                else -> I18n.tr(this, "Ketuk kotak untuk detail atau link")
            }
        )
    }

    /**
     * Mengubah kotak dari koordinat gambar ke koordinat overlay.
     * Di kamera, gambar mengisi layar (fill). Di galeri, kotak tetap dalam koordinat gambar:
     * matriks tampil (muat di layar, zoom, geser) yang mengubahnya saat digambar di OverlayView.
     * Kalau diubah di sini juga, skalanya terhitung dua kali dan kotak meleset dari teks asli.
     */
    private fun petakKeLayar(kotak: RectF, iw: Int, ih: Int, vw: Float, vh: Float): RectF {
        if (mode == MODE_GAMBAR) return RectF(kotak)
        val skala = max(vw / iw, vh / ih)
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

    // ---------- Link, telepon, dan email ----------

    /** Mencari URL di dalam teks. Mengembalikan null kalau tidak ada. */
    private fun cariLink(teks: String): String? {
        val cocok = POLA_LINK.find(teks)?.value ?: return null
        val bersih = cocok.trimEnd('.', ',', ';', ':', ')', '"', '\'')
        return if (bersih.isEmpty()) null else bersih
    }

    /** Mencari alamat email di dalam teks. */
    private fun cariEmail(teks: String): String? = POLA_EMAIL.find(teks)?.value

    /** Mencari nomor telepon (9 sampai 15 digit, boleh diberi spasi, tanda hubung, atau tanda plus). */
    private fun cariTelepon(teks: String): String? {
        for (m in POLA_TELEPON.findAll(teks)) {
            val nomor = m.value.trim()
            val digit = nomor.count { it.isDigit() }
            if (digit in 9..15) return nomor
        }
        return null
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

    /** Membuka aplikasi telepon dengan nomor yang sudah terisi. Nomornya belum ditelepon, pengguna yang menekan tombol hijau. */
    private fun panggilNomor(nomor: String) {
        val bersih = nomor.filter { it.isDigit() || it == '+' }
        try {
            startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$bersih")))
        } catch (e: ActivityNotFoundException) {
            toast(I18n.tr(this, "Tidak ada aplikasi untuk menelepon"))
        }
    }

    private fun kirimEmail(alamat: String) {
        try {
            startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$alamat")))
        } catch (e: ActivityNotFoundException) {
            toast(I18n.tr(this, "Tidak ada aplikasi untuk email"))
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
        val telepon = if (link == null) cariTelepon(kena.asli) else null
        val email = if (link == null && telepon == null) cariEmail(kena.asli) else null

        // Teks yang dipakai saklar diberi tanda, supaya jelas mana yang akan disalin atau dibacakan
        val tandaDipakai = " (" + I18n.tr(this, "dipakai saklar") + ")"
        var pesan = I18n.tr(this, "Asli") + (if (tampilAsli) tandaDipakai else "") + ":\n" + kena.asli + "\n\n" +
            I18n.tr(this, "Terjemahan") + (if (tampilAsli) "" else tandaDipakai) + ":\n" + kena.tampil
        if (link != null) pesan += "\n\n" + I18n.tr(this, "Link") + ": " + link
        if (telepon != null) pesan += "\n\n" + I18n.tr(this, "Telepon") + ": " + telepon
        if (email != null) pesan += "\n\n" + I18n.tr(this, "Email") + ": " + email

        val kotak = AlertDialog.Builder(this)
            .setTitle(I18n.tr(this, "Detail"))
            .setMessage(pesan)
            .setNegativeButton(I18n.tr(this, "Tutup"), null)
        when {
            link != null -> {
                kotak.setPositiveButton(I18n.tr(this, "Buka link")) { _, _ -> bukaLink(link) }
                kotak.setNeutralButton(I18n.tr(this, "Salin link")) { _, _ -> salin(link) }
            }
            telepon != null -> {
                kotak.setPositiveButton(I18n.tr(this, "Telepon")) { _, _ -> panggilNomor(telepon) }
                kotak.setNeutralButton(I18n.tr(this, "Salin nomor")) { _, _ -> salin(telepon) }
            }
            email != null -> {
                kotak.setPositiveButton(I18n.tr(this, "Kirim email")) { _, _ -> kirimEmail(email) }
                kotak.setNeutralButton(I18n.tr(this, "Salin email")) { _, _ -> salin(email) }
            }
            else -> {
                // Tombol Salin dan Bacakan mengikuti saklar: terjemahan atau asli
                val teksDipakai = if (tampilAsli) kena.asli else kena.tampil
                val bahasaDipakai = if (tampilAsli) (if (asal == "auto") tujuan else asal) else tujuan
                kotak.setPositiveButton(I18n.tr(this, if (tampilAsli) "Salin asli" else "Salin terjemahan")) { _, _ -> salin(teksDipakai) }
                kotak.setNeutralButton(I18n.tr(this, "Bacakan")) { _, _ -> bacakan(teksDipakai, bahasaDipakai) }
            }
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

    /** Menyalin teks asli dari semua kotak, satu baris per kotak. */
    private fun salinAsli() {
        if (hasilTerjemahan.isEmpty()) return
        salin(hasilTerjemahan.joinToString("\n") { it.asli })
    }

    /** Mengganti teks yang tampil di gambar antara terjemahan dan asli, lalu menggambar ulang kotaknya. */
    private fun pilihTampilan(asli: Boolean) {
        tampilAsli = asli
        perbaruiSaklar()
        if (terakhirDeteksi.isNotEmpty()) {
            tampilkanTerjemahan(terakhirDeteksi, terakhirTerjemahan, terakhirWarna, terakhirIw, terakhirIh)
        }
    }

    /** Menyorot pilihan yang sedang aktif di saklar Terjemahan dan Asli. */
    private fun perbaruiSaklar() {
        if (!::tvSaklarAsli.isInitialized) return
        val aktifTerjemahan = !tampilAsli
        tvSaklarTerjemahan.setBackgroundColor(if (aktifTerjemahan) Color.parseColor("#E0E0E0") else Color.TRANSPARENT)
        tvSaklarTerjemahan.setTextColor(Color.parseColor(if (aktifTerjemahan) "#111111" else "#BBBBBB"))
        tvSaklarTerjemahan.setTypeface(null, if (aktifTerjemahan) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        tvSaklarAsli.setBackgroundColor(if (tampilAsli) Color.parseColor("#E0E0E0") else Color.TRANSPARENT)
        tvSaklarAsli.setTextColor(Color.parseColor(if (tampilAsli) "#111111" else "#BBBBBB"))
        tvSaklarAsli.setTypeface(null, if (tampilAsli) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    }

    private fun bacakan(teks: String, kode: String) {
        val masalah = Speaker.speak(teks, kode)
        if (masalah != null) toast(masalah)
    }

    private fun bersihkanHasil() {
        hasilTerjemahan = emptyList()
        elemenTerakhir = emptyList()
        terakhirDeteksi = emptyList()
        hapusPilihan()
        overlay.setItems(emptyList())
        btnSalinSemua.isEnabled = false
        btnSalinAsli.isEnabled = false
        btnTanya.isEnabled = false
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

        // Arah seret pada pilihan teks
        private const val ARAH_TIDAK = 0
        private const val ARAH_MULAI = 1
        private const val ARAH_AKHIR = 2
        private const val ARAH_PERLUAS = 3

        // Batas zoom gambar, dan jarak sentuh yang masih dianggap memegang pegangan (dalam koordinat gambar)
        private const val ZOOM_MIN = 1f
        private const val ZOOM_MAKS = 5f
        private const val TOLERANSI_PEGANGAN = 60f
        private const val JARI_PEGANGAN = 10f

        // URL dengan skema, www., atau nama situs dengan akhiran umum (misalnya .com, .co.id, .id)
        private val POLA_LINK = Regex(
            """(?i)(https?://\S+|www\.\S+|[a-z0-9-]+(\.[a-z0-9-]+)*\.(com|co\.id|id|net|org|io|app|dev|me|info|xyz|ac\.id|go\.id|web\.id|sch\.id)(/\S*)?)"""
        )
        private val POLA_EMAIL = Regex("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}""")
        private val POLA_TELEPON = Regex("""\+?\d[\d\s\-()]{7,20}\d""")
        private val WARNA_LINK_BG = Color.rgb(227, 242, 253)
        private val WARNA_LINK_FG = Color.rgb(13, 71, 161)
    }
}
