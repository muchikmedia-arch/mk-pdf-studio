package com.muchikmedia.mkpdfstudio.core

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Escribe PDFs con fotos en JPEG (archivos livianos, a diferencia de PdfDocument de Android, que
 * guarda las fotos sin comprimir). Medidas en puntos PDF (1 pt = 1/72 pulgada; A4 = 595,28 × 841,89).
 */
class PdfWriter {
    class Img(val jpeg: ByteArray, val pxW: Int, val pxH: Int, val x: Double, val y: Double, val w: Double, val h: Double)
    class Outline(val x: Double, val y: Double, val w: Double, val h: Double, val radius: Double, val gray: Double, val width: Double)
    class Page(val w: Double, val h: Double) {
        val images = ArrayList<Img>()
        val outlines = ArrayList<Outline>()
    }

    val pages = ArrayList<Page>()

    fun addPage(w: Double = A4_W_PT, h: Double = A4_H_PT): Page = Page(w, h).also { pages.add(it) }

    private class Counter(val out: OutputStream) : OutputStream() {
        var n = 0L
        override fun write(b: Int) { out.write(b); n++ }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); n += len }
    }

    fun save(file: File, title: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        FileOutputStream(tmp).use { fos -> write(fos.buffered(), title) }
        if (file.exists()) file.delete()
        tmp.renameTo(file)
    }

    private fun num(v: Double): String = String.format(Locale.US, "%.2f", v)

    private fun write(raw: OutputStream, title: String) {
        val out = Counter(raw)
        val offsets = ArrayList<Long>()
        fun text(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))
        fun beginObj(): Int { offsets.add(out.n); val id = offsets.size; text("$id 0 obj\n"); return id }

        // Numeración: 1 catálogo, 2 páginas, 3 información; luego por página: página, contenido, imágenes
        var next = 4
        val pageIds = ArrayList<Int>()
        val plan = pages.map { pg ->
            val pid = next++
            val cid = next++
            val iids = pg.images.map { next++ }
            pageIds.add(pid)
            Triple(pid, cid, iids)
        }
        text("%PDF-1.4\n%âãÏÓ\n")
        beginObj(); text("<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")
        beginObj(); text("<< /Type /Pages /Kids [${pageIds.joinToString(" ") { "$it 0 R" }}] /Count ${pages.size} >>\nendobj\n")
        val date = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).format(Date())
        beginObj(); text("<< /Title (${escape(title)}) /Creator (MK PDF Studio - Muchik Media | Apps) /Producer (MK PDF Studio Android) /CreationDate (D:$date) >>\nendobj\n")
        pages.forEachIndexed { i, pg ->
            val (pid, cid, iids) = plan[i]
            beginObj()
            val xo = iids.mapIndexed { k, id -> "/Im${k + 1} $id 0 R" }.joinToString(" ")
            text("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${num(pg.w)} ${num(pg.h)}] " +
                "/Resources << /XObject << $xo >> >> /Contents $cid 0 R >>\nendobj\n")
            val sb = StringBuilder()
            pg.images.forEachIndexed { k, im ->
                // en PDF el origen está abajo a la izquierda
                val y = pg.h - im.y - im.h
                sb.append("q ${num(im.w)} 0 0 ${num(im.h)} ${num(im.x)} ${num(y)} cm /Im${k + 1} Do Q\n")
            }
            for (o in pg.outlines) sb.append(roundedRect(o, pg.h))
            val content = sb.toString().toByteArray(Charsets.ISO_8859_1)
            beginObj(); text("<< /Length ${content.size} >>\nstream\n"); out.write(content); text("\nendstream\nendobj\n")
            pg.images.forEachIndexed { k, im ->
                beginObj()
                text("<< /Type /XObject /Subtype /Image /Width ${im.pxW} /Height ${im.pxH} /ColorSpace /DeviceRGB " +
                    "/BitsPerComponent 8 /Filter /DCTDecode /Length ${im.jpeg.size} >>\nstream\n")
                out.write(im.jpeg)
                text("\nendstream\nendobj\n")
            }
        }
        val xref = out.n
        text("xref\n0 ${offsets.size + 1}\n0000000000 65535 f \n")
        for (o in offsets) text(String.format(Locale.US, "%010d 00000 n \n", o))
        text("trailer\n<< /Size ${offsets.size + 1} /Root 1 0 R /Info 3 0 R >>\nstartxref\n$xref\n%%EOF\n")
        out.flush()
        raw.flush()
    }

    private fun roundedRect(o: Outline, pageH: Double): String {
        val x = o.x; val y = pageH - o.y - o.h; val w = o.w; val h = o.h
        val r = minOf(o.radius, w / 2, h / 2)
        val k = 0.5523 * r
        val sb = StringBuilder()
        sb.append("q ${num(o.gray)} G ${num(o.width)} w\n")
        sb.append("${num(x + r)} ${num(y)} m\n")
        sb.append("${num(x + w - r)} ${num(y)} l\n")
        sb.append("${num(x + w - r + k)} ${num(y)} ${num(x + w)} ${num(y + r - k)} ${num(x + w)} ${num(y + r)} c\n")
        sb.append("${num(x + w)} ${num(y + h - r)} l\n")
        sb.append("${num(x + w)} ${num(y + h - r + k)} ${num(x + w - r + k)} ${num(y + h)} ${num(x + w - r)} ${num(y + h)} c\n")
        sb.append("${num(x + r)} ${num(y + h)} l\n")
        sb.append("${num(x + r - k)} ${num(y + h)} ${num(x)} ${num(y + h - r + k)} ${num(x)} ${num(y + h - r)} c\n")
        sb.append("${num(x)} ${num(y + r)} l\n")
        sb.append("${num(x)} ${num(y + r - k)} ${num(x + r - k)} ${num(y)} ${num(x + r)} ${num(y)} c\n")
        sb.append("h S Q\n")
        return sb.toString()
    }

    private fun escape(s: String): String {
        val sb = StringBuilder()
        for (ch in s) {
            when {
                ch == '(' || ch == ')' || ch == '\\' -> sb.append('\\').append(ch)
                ch.code in 32..126 -> sb.append(ch)
                ch.code in 160..255 -> sb.append(String.format(Locale.US, "\\%03o", ch.code))
                else -> sb.append('_')
            }
        }
        return sb.toString()
    }

    companion object {
        const val A4_W_PT = 595.28
        const val A4_H_PT = 841.89
        const val MM = 72.0 / 25.4
    }
}
