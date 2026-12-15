package com.muchikmedia.mkpdfstudio.core

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Mejoras de imagen (igual que la versión de Windows):
 *  - AUTO: aclara fotos oscuras u opacas, corrige el tinte amarillo y da contraste (DNI, fotos).
 *  - DOCUMENTO: fondo blanco parejo, sin sombras (hojas).
 *  - GRIS, BN (blanco y negro tipo fotocopia), ORIGINAL.
 */
enum class Filter(val label: String) {
    AUTO("Aclarar automáticamente"),
    DOCUMENTO("Documento (fondo blanco)"),
    ORIGINAL("Color original"),
    GRIS("Escala de grises"),
    BN("Blanco y negro");
}

object Enhance {

    /** rgb: CV_8UC3. brightness y contrast: -100 a 100. Devuelve una imagen nueva. */
    fun apply(rgb: Mat, filter: Filter, brightness: Int = 0, contrast: Int = 0): Mat {
        var img = Mat()
        rgb.copyTo(img)
        when (filter) {
            Filter.AUTO -> {
                val b = Mat()
                Imgproc.bilateralFilter(img, b, 5, 28.0, 5.0)
                img.release(); img = b
                whiteBalance(img)
                levels(img, 0.5, 99.6)
                gammaLift(img, 0.58)
                clahe(img, 1.6)
                saturate(img, 1.12)
                sharpen(img, 0.55, 1.1)
            }
            Filter.DOCUMENTO -> {
                flattenBackground(img)
                levels(img, 1.5, 99.0)
                saturate(img, 1.15)
            }
            Filter.GRIS -> {
                flattenBackground(img)
                val g = Mat()
                Imgproc.cvtColor(img, g, Imgproc.COLOR_RGB2GRAY)
                Imgproc.cvtColor(g, img, Imgproc.COLOR_GRAY2RGB)
                g.release()
                levels(img, 1.0, 99.0)
            }
            Filter.BN -> {
                flattenBackground(img)
                val g = Mat()
                Imgproc.cvtColor(img, g, Imgproc.COLOR_RGB2GRAY)
                val block = max(15, (min(g.rows(), g.cols()) / 40) or 1)
                Imgproc.adaptiveThreshold(g, g, 255.0, Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C, Imgproc.THRESH_BINARY, block, 12.0)
                Imgproc.cvtColor(g, img, Imgproc.COLOR_GRAY2RGB)
                g.release()
            }
            Filter.ORIGINAL -> {}
        }
        if (brightness != 0 || contrast != 0) {
            val c = 1.0 + contrast / 100.0
            val b = brightness * 1.2
            img.convertTo(img, -1, c, 128.0 - 128.0 * c + b)
        }
        return img
    }

    private fun lumHistogram(img: Mat): IntArray {
        val g = Mat()
        Imgproc.cvtColor(img, g, Imgproc.COLOR_RGB2GRAY)
        val b = ByteArray(g.total().toInt())
        g.get(0, 0, b)
        g.release()
        val hist = IntArray(256)
        for (v in b) hist[v.toInt() and 0xFF]++
        return hist
    }

    private fun pct(hist: IntArray, p: Double): Int {
        val total = hist.sum()
        val target = total * p / 100.0
        var acc = 0
        for (i in 0 until 256) {
            acc += hist[i]
            if (acc >= target) return i
        }
        return 255
    }

    /** Corrige el tinte usando las zonas más claras (luz de foco amarilla, sombra azulada). */
    private fun whiteBalance(img: Mat) {
        val hist = lumHistogram(img)
        val thr = pct(hist, 90.0)
        val g = Mat()
        Imgproc.cvtColor(img, g, Imgproc.COLOR_RGB2GRAY)
        val mask = Mat()
        Imgproc.threshold(g, mask, thr - 0.5, 255.0, Imgproc.THRESH_BINARY)
        if (Core.countNonZero(mask) < 50) { g.release(); mask.release(); return }
        val mean = Core.mean(img, mask)
        g.release(); mask.release()
        val avg = (mean.`val`[0] + mean.`val`[1] + mean.`val`[2]) / 3.0
        val ch = ArrayList<Mat>()
        Core.split(img, ch)
        for (i in 0 until 3) {
            val gain = (avg / max(1.0, mean.`val`[i])).coerceIn(0.75, 1.35)
            ch[i].convertTo(ch[i], -1, gain, 0.0)
        }
        Core.merge(ch, img)
        ch.forEach { it.release() }
    }

    private fun levels(img: Mat, loP: Double, hiP: Double) {
        val hist = lumHistogram(img)
        val lo = pct(hist, loP).toDouble()
        val hi = pct(hist, hiP).toDouble()
        if (hi - lo < 10) return
        val a = 255.0 / (hi - lo)
        img.convertTo(img, -1, a, -lo * a)
    }

    /** Si quedó oscura, la aclara con una curva suave (sin quemar los blancos). */
    private fun gammaLift(img: Mat, target: Double) {
        val hist = lumHistogram(img)
        val m = pct(hist, 50.0) / 255.0
        if (m <= 0.02 || m >= target) return
        val gm = (ln(target) / ln(m)).coerceIn(0.45, 1.0)
        val lut = Mat(1, 256, CvType.CV_8U)
        val t = ByteArray(256) { i -> (255.0 * (i / 255.0).pow(gm)).toInt().coerceIn(0, 255).toByte() }
        lut.put(0, 0, t)
        Core.LUT(img, lut, img)
        lut.release()
    }

    private fun clahe(img: Mat, clip: Double) {
        val lab = Mat()
        Imgproc.cvtColor(img, lab, Imgproc.COLOR_RGB2Lab)
        val ch = ArrayList<Mat>()
        Core.split(lab, ch)
        val c = Imgproc.createCLAHE(clip, Size(8.0, 8.0))
        c.apply(ch[0], ch[0])
        Core.merge(ch, lab)
        Imgproc.cvtColor(lab, img, Imgproc.COLOR_Lab2RGB)
        lab.release(); ch.forEach { it.release() }
    }

    private fun saturate(img: Mat, k: Double) {
        val hsv = Mat()
        Imgproc.cvtColor(img, hsv, Imgproc.COLOR_RGB2HSV)
        val ch = ArrayList<Mat>()
        Core.split(hsv, ch)
        ch[1].convertTo(ch[1], -1, k, 0.0)
        Core.merge(ch, hsv)
        Imgproc.cvtColor(hsv, img, Imgproc.COLOR_HSV2RGB)
        hsv.release(); ch.forEach { it.release() }
    }

    private fun sharpen(img: Mat, amount: Double, sigma: Double) {
        val blur = Mat()
        Imgproc.GaussianBlur(img, blur, Size(0.0, 0.0), sigma)
        Core.addWeighted(img, 1.0 + amount, blur, -amount, 0.0, img)
        blur.release()
    }

    /** Divide por la iluminación del papel: quita sombras y deja el fondo blanco parejo. */
    private fun flattenBackground(img: Mat) {
        val h = img.rows(); val w = img.cols()
        val k = max(15, (min(h, w) / 25) or 1)
        val small = Mat()
        Imgproc.resize(img, small, Size(max(1, w / 4).toDouble(), max(1, h / 4).toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        val kk = max(3, (k / 4) or 1)
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(kk.toDouble(), kk.toDouble()))
        Imgproc.morphologyEx(small, small, Imgproc.MORPH_CLOSE, kernel)
        Imgproc.GaussianBlur(small, small, Size(0.0, 0.0), kk / 2.0)
        val bg = Mat()
        Imgproc.resize(small, bg, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
        Core.divide(img, bg, img, 245.0)
        small.release(); bg.release(); kernel.release()
    }
}
