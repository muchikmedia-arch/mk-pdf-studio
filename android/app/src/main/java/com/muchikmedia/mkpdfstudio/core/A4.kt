package com.muchikmedia.mkpdfstudio.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Hoja A4 con las caras del DNI (o de cualquier carné) a tamaño real o ampliadas. */
object A4 {
    class MmRect(val x: Double, val y: Double, val w: Double, val h: Double)

    enum class Placement(val label: String) {
        ARRIBA("Arriba, una debajo de otra"),
        CENTRO("Al centro de la hoja"),
        LADO("Una al lado de la otra")
    }

    private const val GAP = 12.0

    fun fitsSideBySide(scale: Double) = 2 * DocDetect.CARD_W_MM * scale + GAP <= DocDetect.A4_W_MM - 16

    /** Rectángulos (en mm, desde arriba a la izquierda) donde va cada cara. */
    fun rects(n: Int, scale: Double, placement: Placement): List<MmRect> {
        val cw = DocDetect.CARD_W_MM * scale
        val ch = DocDetect.CARD_H_MM * scale
        val pw = DocDetect.A4_W_MM
        val ph = DocDetect.A4_H_MM
        if (placement == Placement.LADO && n == 2 && fitsSideBySide(scale)) {
            val x0 = (pw - (2 * cw + GAP)) / 2
            val y0 = max(15.0, (ph / 2 - ch) / 2)
            return listOf(MmRect(x0, y0, cw, ch), MmRect(x0 + cw + GAP, y0, cw, ch))
        }
        val total = n * ch + (n - 1) * GAP
        val x0 = (pw - cw) / 2
        val y0 = when {
            placement == Placement.CENTRO -> (ph - total) / 2
            total <= ph / 2 - 20 -> max(12.0, (ph / 2 - total) / 2)
            else -> (ph - total) / 2
        }
        return (0 until n).map { MmRect(x0, y0 + it * (ch + GAP), cw, ch) }
    }

    private fun radiusMm(r: MmRect) = 0.064 * min(r.w, r.h)

    /** Copia la tarjeta con esquinas redondeadas sobre blanco, al tamaño indicado. */
    fun roundedCard(card: Bitmap, wPx: Int, hPx: Int, radiusPx: Float): Bitmap {
        val src = if (card.width >= card.height) card else Images.rotate(card, 90)
        val out = Bitmap.createBitmap(wPx, hPx, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.WHITE)
        val path = Path().apply { addRoundRect(RectF(0f, 0f, wPx.toFloat(), hPx.toFloat()), radiusPx, radiusPx, Path.Direction.CW) }
        c.clipPath(path)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        c.drawBitmap(src, null, RectF(0f, 0f, wPx.toFloat(), hPx.toFloat()), paint)
        return out
    }

    /** Vista previa de la hoja (ancho en píxeles). */
    fun preview(cards: List<Bitmap>, scale: Double, placement: Placement, border: Boolean, widthPx: Int): Bitmap {
        val pxPerMm = widthPx / DocDetect.A4_W_MM
        val hPx = (DocDetect.A4_H_MM * pxPerMm).roundToInt()
        val page = Bitmap.createBitmap(widthPx, hPx, Bitmap.Config.ARGB_8888)
        val c = Canvas(page)
        c.drawColor(Color.WHITE)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; color = Color.rgb(158, 158, 158); strokeWidth = max(1f, (0.25 * pxPerMm).toFloat())
        }
        rects(cards.size, scale, placement).zip(cards).forEach { (r, card) ->
            val x = (r.x * pxPerMm).toFloat(); val y = (r.y * pxPerMm).toFloat()
            val w = max(2, (r.w * pxPerMm).roundToInt()); val h = max(2, (r.h * pxPerMm).roundToInt())
            val rad = (radiusMm(r) * pxPerMm).toFloat()
            val rc = roundedCard(card, w, h, rad)
            c.drawBitmap(rc, x, y, null)
            rc.recycle()
            if (border) c.drawRoundRect(RectF(x, y, x + w, y + h), rad, rad, stroke)
        }
        return page
    }

    /** Guarda la hoja A4 en PDF: cada cara nítida (300 ppp) y el contorno como línea fina. */
    fun savePdf(cards: List<Bitmap>, file: File, scale: Double, placement: Placement, border: Boolean, title: String) {
        val pdf = PdfWriter()
        val page = pdf.addPage()
        rects(cards.size, scale, placement).zip(cards).forEach { (r, card) ->
            val wPx = (r.w / 25.4 * 300).roundToInt()
            val hPx = (r.h / 25.4 * 300).roundToInt()
            val radPx = (radiusMm(r) / 25.4 * 300).toFloat()
            val rc = roundedCard(card, wPx, hPx, radPx)
            val jpg = Images.jpegBytes(rc, 92)
            rc.recycle()
            val mm = PdfWriter.MM
            page.images.add(PdfWriter.Img(jpg, wPx, hPx, r.x * mm, r.y * mm, r.w * mm, r.h * mm))
            if (border) page.outlines.add(PdfWriter.Outline(r.x * mm, r.y * mm, r.w * mm, r.h * mm, radiusMm(r) * mm, 0.62, 0.6))
        }
        pdf.save(file, title)
    }
}
