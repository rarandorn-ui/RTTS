package com.bosmuda.rtts

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View

/**
 * Menggambar hasil terjemahan di atas posisi teks asli.
 * View ini tidak menerima sentuhan, jadi sentuhan tetap diteruskan ke aplikasi di bawahnya.
 * Di halaman Lensa, view ini menerima sentuhan sendiri (lewat OnTouchListener) untuk zoom dan pilih teks.
 */
class OverlayView(context: Context) : View(context) {

    /**
     * [bg] dan [fg] adalah warna kotak dan tulisan, diambil dari warna latar di sekitar teks asli.
     * [garis] berarti hanya garis tepi yang digambar: teksnya tidak berubah, tetapi kotaknya tetap bisa diketuk.
     */
    data class Item(
        val rect: RectF,
        val text: String,
        val bg: Int = Color.WHITE,
        val fg: Int = Color.BLACK,
        val garis: Boolean = false
    )

    private class Fit(val layout: StaticLayout, val size: Float)

    private var items: List<Item> = emptyList()

    /** Zoom dan geser gambar. Null berarti tanpa transformasi, seperti di layanan terjemahan melayang. */
    var matriks: Matrix? = null
        set(value) {
            field = value
            invalidate()
        }

    /** Lapisan tambahan (misalnya sorotan pilihan teks). Digambar dengan matriks yang sama dengan kotak. */
    var lapisanTambahan: ((Canvas) -> Unit)? = null
        set(value) {
            field = value
            invalidate()
        }

    /** Pengali ukuran tulisan (1.0 = normal). */
    var textScale: Float = 1f
        set(value) {
            field = value
            invalidate()
        }

    // Warna kotak diambil per baris dari latar di sekitar teks, jadi tidak selalu putih
    private val bgPaint = Paint().apply {
        style = Paint.Style.FILL
    }

    // Garis tepi untuk kotak yang teksnya tidak berubah
    private val garisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.rgb(33, 150, 243)
    }

    // TextPaint dipakai karena StaticLayout (pembungkus baris) memerlukannya
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)

    fun setItems(newItems: List<Item>) {
        items = newItems
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // Koordinat hasil OCR memakai layar penuh. Kalau jendela overlay ternyata
        // mulai di bawah bilah status, gambar digeser supaya sejajar dengan teks asli.
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val minLeft = loc[0].toFloat()
        val minTop = loc[1].toFloat()
        val screenRight = loc[0] + width.toFloat()
        val screenBottom = loc[1] + height.toFloat()

        canvas.save()
        // Urutan penting: zoom dan geser gambar dihitung dulu dalam koordinat jendela,
        // baru digeser ke posisi layar. Kalau dibalik, kotak akan meleset dari teks asli
        matriks?.let { canvas.concat(it) }
        canvas.translate(-minLeft, -minTop)

        val scale = textScale.coerceAtLeast(0.3f)

        // Kotak yang hanya garis tepi digambar lebih dulu, supaya tidak menutupi kotak terjemahan
        for (item in items) {
            if (item.garis) canvas.drawRect(item.rect, garisPaint)
        }

        // Digambar dari atas ke bawah, supaya kotak di atas bisa dijadikan acuan agar tidak saling menimpa
        val sorted = items.filter { !it.garis }.sortedWith(compareBy({ it.rect.top }, { it.rect.left }))
        val placed = ArrayList<RectF>()
        for ((idx, item) in sorted.withIndex()) {
            // Batas bawah kotak: tepat sebelum baris berikutnya yang sejajar, supaya teks itu tidak tertutup
            var limit = screenBottom - 2f
            for (j in idx + 1 until sorted.size) {
                val other = sorted[j]
                val sejajar = other.rect.left < item.rect.right && other.rect.right > item.rect.left
                if (other.rect.top > item.rect.top + 1f && sejajar) {
                    limit = minOf(limit, other.rect.top - 1f)
                    break
                }
            }
            placed.add(drawItem(canvas, item, scale, minLeft, screenRight, limit, placed))
        }

        lapisanTambahan?.invoke(canvas)

        canvas.restore()
    }

    /** Menggambar satu kotak terjemahan, lalu mengembalikan area kotak itu. */
    private fun drawItem(
        canvas: Canvas,
        item: Item,
        scale: Float,
        minLeft: Float,
        screenRight: Float,
        limit: Float,
        placed: List<RectF>
    ): RectF {
        val rect = item.rect
        val h = rect.height().coerceAtLeast(MIN_BOX_PX)
        val padX = h * 0.15f
        val padY = h * 0.22f

        // Kotak boleh melebar sampai tepi layar, supaya terjemahan panjang bisa dibungkus rapi tanpa huruf jadi kecil
        val left = (rect.left - padX).coerceAtLeast(minLeft)
        val maxW = (screenRight - 2f - left).coerceAtLeast(MIN_BOX_PX)
        // Lebar untuk cek tabrakan dengan kotak lain di atasnya, seperti sebelumnya
        val lebarTabrak = minOf(maxW, maxOf(rect.width() * 1.5f, h * 3f) + 2f * padX)
        val wrapW = (maxW - 2f * TEXT_PAD).toInt().coerceAtLeast(10)

        // Kotak tidak boleh menimpa kotak yang sudah digambar di atasnya
        var top = rect.top - padY
        for (p in placed) {
            if (p.left < left + lebarTabrak && p.right > left && p.top <= top && p.bottom > top) {
                top = p.bottom + 1f
            }
        }

        // Huruf dimulai sama besar dengan tinggi teks asli, dan kotak boleh tumbuh ke bawah sampai batas bawah.
        // Kalau tetap tidak muat, huruf diperkecil, tapi tidak lebih kecil dari 80% tinggi teks asli
        val room = (limit - top).coerceAtLeast(MIN_BOX_PX)
        val fit = fitText(
            item.text,
            wrapW,
            (h * scale).coerceAtLeast(MIN_TEXT_PX),
            (h * 0.8f * scale).coerceAtLeast(MIN_TEXT_PX),
            (room - 2f).coerceAtLeast(MIN_TEXT_PX)
        )
        val layout = fit.layout

        var longest = 0f
        for (i in 0 until layout.lineCount) {
            longest = maxOf(longest, layout.getLineWidth(i))
        }
        val boxW = minOf(maxW, maxOf(rect.width() + 2f * padX, longest + 2f * TEXT_PAD))

        // Kotak hanya tumbuh ke bawah kalau teksnya masih lebih tinggi, dan tidak melewati batas bawah
        val boxH = maxOf(h + 2f * padY, layout.height + 2f * padY)
        val bottom = maxOf(top + MIN_BOX_PX, minOf(top + boxH, limit))

        bgPaint.color = item.bg
        canvas.drawRect(left, top, left + boxW, bottom, bgPaint)

        // Ukuran dan warna harus diatur dulu, karena StaticLayout menggambar memakai paint saat ini
        textPaint.textSize = fit.size
        textPaint.color = item.fg
        canvas.save()
        // Kalau teks lebih tinggi dari kotak, mulai dari atas supaya tidak keluar ke atas
        canvas.translate(left + TEXT_PAD, top + maxOf(0f, (bottom - top - layout.height) / 2f))
        layout.draw(canvas)
        canvas.restore()

        return RectF(left, top, left + boxW, bottom)
    }

    /** Mencari ukuran tulisan yang tingginya muat di [maxH]. Di ukuran terkecil, kotak dibiarkan tumbuh. */
    private fun fitText(text: String, wrapW: Int, startSize: Float, minSize: Float, maxH: Float): Fit {
        var size = startSize
        var layout = buildLayout(text, wrapW, size)
        var tries = 0
        while (layout.height > maxH && size > minSize && tries < 8) {
            val next = minOf(size - 1f, size * maxH / layout.height)
            size = maxOf(minSize, next)
            layout = buildLayout(text, wrapW, size)
            tries++
        }
        return Fit(layout, size)
    }

    private fun buildLayout(text: String, wrapW: Int, size: Float): StaticLayout {
        textPaint.textSize = size
        return StaticLayout.Builder.obtain(text, 0, text.length, textPaint, wrapW)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .build()
    }

    companion object {
        private const val MIN_TEXT_PX = 8f
        private const val MIN_BOX_PX = 12f
        private const val TEXT_PAD = 3f
    }
}
