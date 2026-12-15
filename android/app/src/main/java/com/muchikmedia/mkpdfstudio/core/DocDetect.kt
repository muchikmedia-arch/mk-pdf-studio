package com.muchikmedia.mkpdfstudio.core

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.core.TermCriteria
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Detección de documentos en fotos: hojas y tarjetas (DNI). Misma lógica que la versión de
 * Windows (mkpdf/core/docdetect.py): se proponen cuadriláteros con varios métodos y se elige el
 * de mejor puntaje (bordes, contraste dentro/fuera, color del fondo, proporción y tamaño).
 *
 * Un cuadrilátero es un FloatArray(8): x0,y0 (arriba-izq), x1,y1 (arriba-der), x2,y2 (abajo-der), x3,y3.
 */
object DocDetect {
    const val CARD_W_MM = 85.6
    const val CARD_H_MM = 53.98
    const val CARD_RATIO = CARD_W_MM / CARD_H_MM
    const val A4_W_MM = 210.0
    const val A4_H_MM = 297.0

    enum class Kind { CARD, PAGE }

    class Result(val quad: FloatArray, val conf: Float)

    // ------------------------------------------------------------------ geometría
    fun orderQuad(p: FloatArray): FloatArray {
        val cx = (p[0] + p[2] + p[4] + p[6]) / 4f
        val cy = (p[1] + p[3] + p[5] + p[7]) / 4f
        val idx = (0 until 4).sortedBy { atan2((p[it * 2 + 1] - cy).toDouble(), (p[it * 2] - cx).toDouble()) }
        val s = idx.map { p[it * 2] + p[it * 2 + 1] }
        val k = s.indices.minByOrNull { s[it] } ?: 0
        val out = FloatArray(8)
        for (i in 0 until 4) {
            val j = idx[(k + i) % 4]
            out[i * 2] = p[j * 2]
            out[i * 2 + 1] = p[j * 2 + 1]
        }
        return out
    }

    fun defaultQuad(w: Int, h: Int, margin: Float = 0.08f): FloatArray {
        val mx = w * margin
        val my = h * margin
        return floatArrayOf(mx, my, w - mx, my, w - mx, h - my, mx, h - my)
    }

    private fun side(q: FloatArray, i: Int): Float {
        val j = (i + 1) % 4
        return hypot(q[j * 2] - q[i * 2], q[j * 2 + 1] - q[i * 2 + 1])
    }

    fun scaled(q: FloatArray, f: Float) = FloatArray(8) { q[it] * f }

    fun shrink(q: FloatArray, frac: Float): FloatArray {
        val o = orderQuad(q)
        val cx = (o[0] + o[2] + o[4] + o[6]) / 4f
        val cy = (o[1] + o[3] + o[5] + o[7]) / 4f
        return FloatArray(8) { i -> if (i % 2 == 0) cx + (o[i] - cx) * (1 - frac) else cy + (o[i] - cy) * (1 - frac) }
    }

    // ------------------------------------------------------------------ mapas para el puntaje
    private class Maps(
        val w: Int, val h: Int,
        val gx: FloatArray, val gy: FloatArray,       // gradiente (imagen suavizada)
        val rgx: FloatArray, val rgy: FloatArray,     // gradiente sin suavizar (para afinar)
        val lab: FloatArray,                          // Lab suavizado, 3 por píxel
        val thr: Float,
        val bgDist: FloatArray, val tau: Float,
    )

    private fun floats(m: Mat): FloatArray {
        val a = FloatArray((m.total() * m.channels()).toInt())
        m.get(0, 0, a)
        return a
    }

    private fun percentile(values: FloatArray, p: Float, step: Int = 1): Float {
        val n = (values.size + step - 1) / step
        val s = FloatArray(n) { values[min(values.size - 1, it * step)] }
        s.sort()
        val k = ((s.size - 1) * p / 100f).roundToInt().coerceIn(0, s.size - 1)
        return s[k]
    }

    private fun makeMaps(small: Mat): Maps {
        val w = small.cols()
        val h = small.rows()
        val gray = Mat()
        Imgproc.cvtColor(small, gray, Imgproc.COLOR_RGB2GRAY)
        val g = Mat()
        Imgproc.GaussianBlur(gray, g, Size(3.0, 3.0), 0.0)
        val gf = Mat()
        g.convertTo(gf, CvType.CV_32F)
        val gxm = Mat()
        val gym = Mat()
        Imgproc.Sobel(gf, gxm, CvType.CV_32F, 1, 0, 3)
        Imgproc.Sobel(gf, gym, CvType.CV_32F, 0, 1, 3)
        val rgxm = Mat()
        val rgym = Mat()
        Imgproc.Sobel(gray, rgxm, CvType.CV_32F, 1, 0, 3)
        Imgproc.Sobel(gray, rgym, CvType.CV_32F, 0, 1, 3)
        val labm = Mat()
        Imgproc.cvtColor(small, labm, Imgproc.COLOR_RGB2Lab)
        Imgproc.GaussianBlur(labm, labm, Size(5.0, 5.0), 0.0)
        val labf = Mat()
        labm.convertTo(labf, CvType.CV_32FC3)
        val gx = floats(gxm)
        val gy = floats(gym)
        val lab = floats(labf)
        val mag = FloatArray(gx.size) { hypot(gx[it], gy[it]) }
        val thr = max(10f, percentile(mag, 92f, 3) * 0.45f)

        // modelo de colores del fondo (franja junto al borde de la foto)
        val m = max(4, (0.035 * min(w, h)).toInt())
        val strip = ArrayList<Int>()
        for (y in 0 until h) for (x in 0 until w) {
            if (y < m || y >= h - m || x < m || x >= w - m) strip.add(y * w + x)
        }
        val stride = max(1, strip.size / 4000)
        val sel = strip.filterIndexed { i, _ -> i % stride == 0 }
        val data = Mat(sel.size, 3, CvType.CV_32F)
        val buf = FloatArray(sel.size * 3)
        sel.forEachIndexed { i, p ->
            buf[i * 3] = lab[p * 3]; buf[i * 3 + 1] = lab[p * 3 + 1]; buf[i * 3 + 2] = lab[p * 3 + 2]
        }
        data.put(0, 0, buf)
        val labels = Mat()
        val centersM = Mat()
        val k = 5
        Core.kmeans(data, k, labels, TermCriteria(TermCriteria.EPS + TermCriteria.MAX_ITER, 20, 0.5), 2,
            Core.KMEANS_PP_CENTERS, centersM)
        val centers = FloatArray(k * 3)
        centersM.get(0, 0, centers)
        fun nearest(l: Float, a: Float, b: Float): Float {
            var best = Float.MAX_VALUE
            for (c in 0 until k) {
                val dl = l - centers[c * 3]; val da = a - centers[c * 3 + 1]; val db = b - centers[c * 3 + 2]
                val d = dl * dl + da * da + db * db
                if (d < best) best = d
            }
            return sqrt(best)
        }
        val sdist = FloatArray(sel.size) { nearest(buf[it * 3], buf[it * 3 + 1], buf[it * 3 + 2]) }
        val tau = (percentile(sdist, 80f) * 2f).coerceIn(7f, 22f)
        val bgDist = FloatArray(w * h) { nearest(lab[it * 3], lab[it * 3 + 1], lab[it * 3 + 2]) }
        listOf(gray, g, gf, gxm, gym, labm, labf, data, labels, centersM).forEach { it.release() }
        val rgx = floats(rgxm)
        val rgy = floats(rgym)
        rgxm.release(); rgym.release()
        return Maps(w, h, gx, gy, rgx, rgy, lab, thr, bgDist, tau)
    }

    // ------------------------------------------------------------------ puntaje
    private fun score(q: FloatArray, mp: Maps, kind: Kind): Float {
        val w = mp.w
        val h = mp.h
        // área
        var a2 = 0f
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            a2 += q[i * 2] * q[j * 2 + 1] - q[j * 2] * q[i * 2 + 1]
        }
        val area = abs(a2) / 2f / (w.toFloat() * h)
        if (area <= (if (kind == Kind.CARD) 0.035f else 0.1f) || area >= 0.995f) return -1f
        // ángulos entre ~50° y ~130° y convexo
        var pos = 0
        var neg = 0
        for (i in 0 until 4) {
            val p = (i + 3) % 4
            val n = (i + 1) % 4
            val v1x = q[p * 2] - q[i * 2]; val v1y = q[p * 2 + 1] - q[i * 2 + 1]
            val v2x = q[n * 2] - q[i * 2]; val v2y = q[n * 2 + 1] - q[i * 2 + 1]
            val c = (v1x * v2x + v1y * v2y) / (hypot(v1x, v1y) * hypot(v2x, v2y) + 1e-6f)
            if (abs(c) >= 0.64f) return -1f
            val dx = q[n * 2] - q[i * 2]; val dy = q[n * 2 + 1] - q[i * 2 + 1]
            val nn = (n + 1) % 4
            val ex = q[nn * 2] - q[n * 2]; val ey = q[nn * 2 + 1] - q[n * 2 + 1]
            if (dx * ey - dy * ex > 0) pos++ else neg++
        }
        if (pos != 4 && neg != 4) return -1f

        val cx = (q[0] + q[2] + q[4] + q[6]) / 4f
        val cy = (q[1] + q[3] + q[5] + q[7]) / 4f
        val T = 28
        val off = max(3f, 0.006f * max(w, h))
        val band = max(6f, 0.035f * min(w, h))
        val support = FloatArray(4)
        val contrast = FloatArray(4)
        val bscore = FloatArray(4)
        val bgfit = FloatArray(4)
        val near = FloatArray(T)
        val lens = FloatArray(4)
        for (s in 0 until 4) {
            val ax = q[s * 2]; val ay = q[s * 2 + 1]
            val bx = q[((s + 1) % 4) * 2]; val by = q[((s + 1) % 4) * 2 + 1]
            val dx = bx - ax; val dy = by - ay
            val len = hypot(dx, dy) + 1e-6f
            lens[s] = len
            var nx = -dy / len
            var ny = dx / len
            val mx = (ax + bx) / 2; val my = (ay + by) / 2
            if ((cx - mx) * nx + (cy - my) * ny < 0) { nx = -nx; ny = -ny }   // hacia adentro
            var sup = 0
            var outside = 0
            var bandOut = 0
            var outBg = 0
            var inFg = 0
            val sin3 = FloatArray(3)
            val sout3 = FloatArray(3)
            for (t in 0 until T) {
                val tt = 0.08f + 0.84f * t / (T - 1)
                val px = ax + dx * tt
                val py = ay + dy * tt
                var best = 0f
                for (o in -2..2) {
                    val i = idx(px + nx * o, py + ny * o, w, h)
                    val gv = abs(mp.gx[i] * nx + mp.gy[i] * ny)
                    if (gv > best) best = gv
                }
                if (best >= mp.thr) sup++
                val ii = idx(px + nx * off, py + ny * off, w, h)
                val ox = px - nx * off; val oy = py - ny * off
                if (ox < 0 || ox > w - 1 || oy < 0 || oy > h - 1) outside++
                val oi = idx(ox, oy, w, h)
                near[t] = labDist(mp.lab, ii, oi)
                val bix = px + nx * band; val biy = py + ny * band
                val box = px - nx * band; val boy = py - ny * band
                if (box < 0 || box > w - 1 || boy < 0 || boy > h - 1) bandOut++
                val bi = idx(bix, biy, w, h)
                val bo = idx(box, boy, w, h)
                for (c in 0 until 3) { sin3[c] += mp.lab[bi * 3 + c]; sout3[c] += mp.lab[bo * 3 + c] }
                if (mp.bgDist[bo] < mp.tau) outBg++
                if (mp.bgDist[bi] >= mp.tau) inFg++
            }
            near.sort()
            val onBorder = outside > T / 2
            val bandOutside = bandOut > T / 2
            support[s] = if (onBorder) 0.55f else sup.toFloat() / T
            contrast[s] = if (onBorder) 0.55f else (near[T / 2] / 22f).coerceIn(0f, 1f)
            val bd = sqrt((0 until 3).sumOf { c -> ((sin3[c] - sout3[c]) / T).toDouble().let { it * it } }).toFloat()
            bscore[s] = if (onBorder || bandOutside) 0.55f else (bd / 18f).coerceIn(0f, 1f)
            bgfit[s] = if (onBorder || bandOutside) 0.5f
            else (outBg.toFloat() / T) * (0.4f + 0.6f * inFg.toFloat() / T)
        }
        fun mm(a: FloatArray, wm: Float) = wm * a.average().toFloat() + (1 - wm) * a.min()
        val esup = mm(support, 0.65f)
        val ecol = 0.5f * mm(contrast, 0.65f) + 0.5f * mm(bscore, 0.6f)
        val ebg = mm(bgfit, 0.4f)
        val aa = (lens[0] + lens[2]) / 2
        val bb = (lens[1] + lens[3]) / 2
        val ratio = max(aa, bb) / max(1f, min(aa, bb))
        val rscore = if (kind == Kind.CARD) {
            val z = ((ratio - CARD_RATIO) / 0.2).toFloat(); kotlin.math.exp(-z * z)
        } else {
            val z = ((ratio - 297.0 / 210.0) / 0.3).toFloat(); 0.35f + 0.65f * kotlin.math.exp(-z * z)
        }
        val ascore = sqrt(min(1f, area / (if (kind == Kind.CARD) 0.35f else 0.6f)))
        return 0.22f * esup + 0.23f * ecol + 0.25f * ebg + 0.15f * rscore + 0.15f * ascore
    }

    private fun idx(x: Float, y: Float, w: Int, h: Int): Int {
        val xi = x.roundToInt().coerceIn(0, w - 1)
        val yi = y.roundToInt().coerceIn(0, h - 1)
        return yi * w + xi
    }

    private fun labDist(lab: FloatArray, i: Int, j: Int): Float {
        val a = lab[i * 3] - lab[j * 3]; val b = lab[i * 3 + 1] - lab[j * 3 + 1]; val c = lab[i * 3 + 2] - lab[j * 3 + 2]
        return sqrt(a * a + b * b + c * c)
    }

    // ------------------------------------------------------------------ candidatos
    private fun autoCanny(src: Mat, sigma: Double): Mat {
        val hist = IntArray(256)
        val b = ByteArray(src.total().toInt())
        src.get(0, 0, b)
        for (v in b) hist[v.toInt() and 0xFF]++
        var acc = 0
        var med = 0
        for (i in 0 until 256) { acc += hist[i]; if (acc >= b.size / 2) { med = i; break } }
        val lo = max(5.0, (1.0 - sigma) * med)
        val hi = min(255.0, max(lo + 20, (1.0 + sigma) * med))
        val e = Mat()
        Imgproc.Canny(src, e, lo, hi)
        return e
    }

    private fun quadFromContour(cnt: MatOfPoint): FloatArray? {
        val hullIdx = MatOfInt()
        Imgproc.convexHull(cnt, hullIdx)
        val pts = cnt.toArray()
        val hullPts = hullIdx.toArray().map { pts[it] }
        hullIdx.release()
        if (hullPts.size < 3) return null
        val hull = MatOfPoint2f(*hullPts.toTypedArray())
        val peri = Imgproc.arcLength(hull, true)
        if (peri < 40) { hull.release(); return null }
        for (eps in doubleArrayOf(0.01, 0.015, 0.02, 0.03, 0.04, 0.05, 0.07, 0.09)) {
            val ap = MatOfPoint2f()
            Imgproc.approxPolyDP(hull, ap, eps * peri, true)
            val n = ap.rows()
            if (n == 4) {
                val a = ap.toArray()
                ap.release(); hull.release()
                return orderQuad(FloatArray(8) { if (it % 2 == 0) a[it / 2].x.toFloat() else a[it / 2].y.toFloat() })
            }
            ap.release()
            if (n < 4) break
        }
        val rr = Imgproc.minAreaRect(hull)
        hull.release()
        val box = arrayOfNulls<Point>(4)
        rr.points(box)
        return orderQuad(FloatArray(8) { if (it % 2 == 0) box[it / 2]!!.x.toFloat() else box[it / 2]!!.y.toFloat() })
    }

    private fun contoursOf(mask: Mat, mode: Int): List<MatOfPoint> {
        val list = ArrayList<MatOfPoint>()
        val hier = Mat()
        Imgproc.findContours(mask, list, hier, mode, Imgproc.CHAIN_APPROX_SIMPLE)
        hier.release()
        return list
    }

    private fun hullArea(c: MatOfPoint): Double {
        val hi = MatOfInt()
        Imgproc.convexHull(c, hi)
        val pts = c.toArray()
        val hp = MatOfPoint(*hi.toArray().map { pts[it] }.toTypedArray())
        val a = Imgproc.contourArea(hp)
        hi.release(); hp.release()
        return a
    }

    private fun candidates(small: Mat, kind: Kind, thorough: Boolean): List<FloatArray> {
        val w = small.cols()
        val h = small.rows()
        val minArea = (if (kind == Kind.CARD) 0.04 else 0.1) * w * h
        val out = ArrayList<FloatArray>()
        val k5 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))
        val k3 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
        val gray = Mat()
        Imgproc.cvtColor(small, gray, Imgproc.COLOR_RGB2GRAY)

        // 0) bordes con umbrales fijos
        val gb = Mat()
        Imgproc.GaussianBlur(gray, gb, Size(5.0, 5.0), 0.0)
        for ((lo, hi) in listOf(30.0 to 120.0, 50.0 to 150.0, 75.0 to 200.0)) {
            val e = Mat()
            Imgproc.Canny(gb, e, lo, hi)
            Imgproc.morphologyEx(e, e, Imgproc.MORPH_CLOSE, k5)
            Imgproc.dilate(e, e, k3)
            contoursOf(e, Imgproc.RETR_EXTERNAL).sortedByDescending { Imgproc.contourArea(it) }.take(6).forEach { c ->
                if (Imgproc.contourArea(c) >= minArea) quadFromContour(c)?.let { out.add(it) }
            }
            e.release()
        }
        gb.release()

        // 1) y 2) por canal: bordes automáticos y umbral de Otsu
        val chans = ArrayList<Mat>()
        chans.add(gray)
        if (thorough) {
            val lab = Mat(); Imgproc.cvtColor(small, lab, Imgproc.COLOR_RGB2Lab)
            val hsv = Mat(); Imgproc.cvtColor(small, hsv, Imgproc.COLOR_RGB2HSV)
            val labC = ArrayList<Mat>(); Core.split(lab, labC)
            val hsvC = ArrayList<Mat>(); Core.split(hsv, hsvC)
            chans.add(labC[0]); chans.add(hsvC[1]); chans.add(labC[1]); chans.add(labC[2])
            lab.release(); hsv.release(); hsvC[0].release(); hsvC[2].release()
        }
        for (ch in chans) {
            if (thorough) {
                val b = Mat()
                Imgproc.bilateralFilter(ch, b, 7, 40.0, 7.0)
                for (sig in doubleArrayOf(0.33, 0.6)) {
                    val e = autoCanny(b, sig)
                    Imgproc.morphologyEx(e, e, Imgproc.MORPH_CLOSE, k5, Point(-1.0, -1.0), 2)
                    contoursOf(e, Imgproc.RETR_LIST).sortedByDescending { Imgproc.contourArea(it) }.take(8).forEach { c ->
                        if (hullArea(c) >= minArea) quadFromContour(c)?.let { out.add(it) }
                    }
                    e.release()
                }
                b.release()
            }
            val bl = Mat()
            Imgproc.GaussianBlur(ch, bl, Size(7.0, 7.0), 0.0)
            val t = Mat()
            Imgproc.threshold(bl, t, 0.0, 255.0, Imgproc.THRESH_BINARY or Imgproc.THRESH_OTSU)
            val inv = Mat()
            Core.bitwise_not(t, inv)
            for (mk in listOf(t, inv)) {
                Imgproc.morphologyEx(mk, mk, Imgproc.MORPH_OPEN, k5, Point(-1.0, -1.0), 2)
                Imgproc.morphologyEx(mk, mk, Imgproc.MORPH_CLOSE, k5, Point(-1.0, -1.0), 3)
                contoursOf(mk, Imgproc.RETR_EXTERNAL).sortedByDescending { Imgproc.contourArea(it) }.take(3).forEach { c ->
                    if (Imgproc.contourArea(c) >= minArea) quadFromContour(c)?.let { out.add(it) }
                }
            }
            bl.release(); t.release(); inv.release()
        }
        chans.forEach { it.release() }

        // 3) GrabCut desde el centro (fondos con textura: tela, cuaderno)
        if (thorough) {
            try {
                val g = Mat()
                Imgproc.resize(small, g, Size((w / 2).toDouble(), (h / 2).toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
                val mask = Mat()
                val gw = g.cols(); val gh = g.rows()
                val rect = Rect((gw * 0.06).toInt(), (gh * 0.06).toInt(), (gw * 0.88).toInt(), (gh * 0.88).toInt())
                val bgd = Mat(); val fgd = Mat()
                Imgproc.grabCut(g, mask, rect, bgd, fgd, 4, Imgproc.GC_INIT_WITH_RECT)
                val mb = ByteArray(gw * gh)
                mask.get(0, 0, mb)
                for (i in mb.indices) {
                    val v = mb[i].toInt()
                    mb[i] = if (v == Imgproc.GC_FGD || v == Imgproc.GC_PR_FGD) 255.toByte() else 0.toByte()
                }
                val fg = Mat(gh, gw, CvType.CV_8U)
                fg.put(0, 0, mb)
                Imgproc.morphologyEx(fg, fg, Imgproc.MORPH_OPEN, k5)
                val cs = contoursOf(fg, Imgproc.RETR_EXTERNAL)
                cs.maxByOrNull { Imgproc.contourArea(it) }?.let { c ->
                    if (Imgproc.contourArea(c) >= minArea / 4) quadFromContour(c)?.let { out.add(scaled(it, 2f)) }
                }
                listOf(g, mask, bgd, fgd, fg).forEach { it.release() }
            } catch (_: Throwable) {
            }
        }
        k5.release(); k3.release()
        return out
    }

    // ------------------------------------------------------------------ búsqueda local y ajuste fino
    private fun intersect(l1: FloatArray, l2: FloatArray): FloatArray? {
        // recta: (vx, vy, x0, y0)
        val den = l1[0] * l2[1] - l1[1] * l2[0]
        if (abs(den) < 1e-6f) return null
        val t = ((l2[2] - l1[2]) * l2[1] - (l2[3] - l1[3]) * l2[0]) / den
        return floatArrayOf(l1[2] + l1[0] * t, l1[3] + l1[1] * t)
    }

    private fun lineOf(ax: Float, ay: Float, bx: Float, by: Float): FloatArray {
        val l = hypot(bx - ax, by - ay) + 1e-6f
        return floatArrayOf((bx - ax) / l, (by - ay) / l, ax, ay)
    }

    private fun adjustSides(q0: FloatArray, mp: Maps, kind: Kind, rounds: Int = 3): FloatArray {
        var q = orderQuad(q0)
        val loX = -0.03f * mp.w; val hiX = 1.03f * mp.w; val loY = -0.03f * mp.h; val hiY = 1.03f * mp.h
        var cur = score(q, mp, kind)
        for (rnd in 0..rounds) {
            val fine = rnd == rounds
            for (i in 0 until 4) {
                val n1 = (i + 1) % 4
                val ax = q[i * 2]; val ay = q[i * 2 + 1]; val bx = q[n1 * 2]; val by = q[n1 * 2 + 1]
                val pi = (i + 3) % 4; val n2 = (i + 2) % 4
                val prevL = lineOf(q[pi * 2], q[pi * 2 + 1], ax, ay)
                val nextL = lineOf(bx, by, q[n2 * 2], q[n2 * 2 + 1])
                val mx = (ax + bx) / 2; val my = (ay + by) / 2
                val len = hypot(bx - ax, by - ay) + 1e-6f
                val d0x = (bx - ax) / len; val d0y = (by - ay) / len
                var nx = -d0y; var ny = d0x
                val cx = (q[0] + q[2] + q[4] + q[6]) / 4; val cy = (q[1] + q[3] + q[5] + q[7]) / 4
                if ((cx - mx) * nx + (cy - my) * ny > 0) { nx = -nx; ny = -ny }   // hacia afuera
                val om = floatArrayOf((q[n2 * 2] + q[((i + 3) % 4) * 2]) / 2, (q[n2 * 2 + 1] + q[((i + 3) % 4) * 2 + 1]) / 2)
                val depth = abs((mx - om[0]) * nx + (my - om[1]) * ny)
                val offs: List<Float>
                val rots: List<Double>
                if (fine) {
                    offs = (0..12).map { -0.03f * depth + 0.06f * depth * it / 12f }
                    rots = listOf(-1.5, -0.75, 0.0, 0.75, 1.5)
                } else {
                    val reach = if (kind == Kind.CARD) max(0.3f * depth, 0.75f * len) else 0.3f * depth
                    offs = (0..6).map { -0.15f * depth + 0.15f * depth * it / 6f } + (1..29).map { reach * it / 29f }
                    rots = listOf(-6.0, -3.0, 0.0, 3.0, 6.0)
                }
                var bestQ: FloatArray? = null
                var bestS = cur
                for (r in rots) {
                    val rad = Math.toRadians(r)
                    val c = cos(rad).toFloat(); val s = sin(rad).toFloat()
                    val dx = d0x * c - d0y * s; val dy = d0x * s + d0y * c
                    for (o in offs) {
                        val line = floatArrayOf(dx, dy, mx + nx * o, my + ny * o)
                        val p1 = intersect(prevL, line) ?: continue
                        val p2 = intersect(line, nextL) ?: continue
                        if (p1[0] < loX || p1[0] > hiX || p2[0] < loX || p2[0] > hiX ||
                            p1[1] < loY || p1[1] > hiY || p2[1] < loY || p2[1] > hiY) continue
                        val nq = q.copyOf()
                        nq[i * 2] = p1[0]; nq[i * 2 + 1] = p1[1]; nq[n1 * 2] = p2[0]; nq[n1 * 2 + 1] = p2[1]
                        val sc = score(nq, mp, kind)
                        if (sc > bestS + 1e-4f) { bestS = sc; bestQ = nq }
                    }
                }
                if (bestQ != null) { q = orderQuad(bestQ); cur = bestS }
            }
        }
        return q
    }

    /** Ajusta cada lado a la línea de borde real más cercana (esquinas en el cruce de los lados). */
    private fun refine(q: FloatArray, mp: Maps): FloatArray {
        val w = mp.w; val h = mp.h
        val lines = ArrayList<FloatArray>()
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            val ax = q[i * 2]; val ay = q[i * 2 + 1]; val bx = q[j * 2]; val by = q[j * 2 + 1]
            val len = hypot(bx - ax, by - ay)
            val dx = (bx - ax) / (len + 1e-6f); val dy = (by - ay) / (len + 1e-6f)
            val nx = -dy; val ny = dx
            val band = max(4, (0.025f * max(w, h)).toInt())
            val n = max(16, (len / 4).toInt())
            val pts = ArrayList<Point>()
            for (k in 0 until n) {
                val t = 0.12f + 0.76f * k / (n - 1)
                val px = ax + (bx - ax) * t; val py = ay + (by - ay) * t
                var best = 0f; var bxp = 0f; var byp = 0f; var found = false
                for (o in -band..band) {
                    val x = px + nx * o; val y = py + ny * o
                    val xi = x.roundToInt(); val yi = y.roundToInt()
                    if (xi < 0 || xi >= w || yi < 0 || yi >= h) continue
                    val id = yi * w + xi
                    val proj = abs(mp.rgx[id] * nx + mp.rgy[id] * ny)
                    if (proj > best) { best = proj; bxp = x; byp = y; found = true }
                }
                if (found && best > 15f) pts.add(Point(bxp.toDouble(), byp.toDouble()))
            }
            if (pts.size >= 8) {
                val mpts = MatOfPoint2f(*pts.toTypedArray())
                val line = Mat()
                Imgproc.fitLine(mpts, line, Imgproc.DIST_HUBER, 0.0, 0.01, 0.01)
                val l = FloatArray(4)
                line.get(0, 0, l)
                lines.add(l)
                mpts.release(); line.release()
            } else {
                lines.add(floatArrayOf(dx, dy, ax, ay))
            }
        }
        val out = FloatArray(8)
        for (i in 0 until 4) {
            val p = intersect(lines[(i + 3) % 4], lines[i])
            out[i * 2] = p?.get(0) ?: q[i * 2]
            out[i * 2 + 1] = p?.get(1) ?: q[i * 2 + 1]
        }
        for (i in 0 until 4) {
            if (hypot(out[i * 2] - q[i * 2], out[i * 2 + 1] - q[i * 2 + 1]) > 0.08f * max(w, h)) return q
        }
        return out
    }

    // ------------------------------------------------------------------ entrada principal
    /**
     * Busca la tarjeta o la hoja en una imagen RGB (CV_8UC3).
     * thorough=false es la versión rápida para la vista en vivo de la cámara.
     * Confianza < 0.45: conviene que el usuario ajuste las esquinas a mano.
     */
    fun findQuad(rgb: Mat, kind: Kind, thorough: Boolean = true): Result {
        val w = rgb.cols(); val h = rgb.rows()
        val work = if (thorough) 900.0 else 480.0
        val f = min(1.0, work / max(w, h))
        val small = Mat()
        if (f < 1.0) Imgproc.resize(rgb, small, Size(w * f, h * f), 0.0, 0.0, Imgproc.INTER_AREA) else rgb.copyTo(small)
        try {
            val mp = makeMaps(small)
            val cands = candidates(small, kind, thorough).map { orderQuad(it) }
            if (cands.isEmpty()) return Result(defaultQuad(w, h), 0f)
            val scored = cands.map { it to score(it, mp, kind) }.filter { it.second > 0 }.sortedByDescending { it.second }
            if (scored.isEmpty()) return Result(defaultQuad(w, h), 0f)
            var best: FloatArray? = null
            var bestS = -1f
            for ((q, s0) in scored.take(if (thorough) 6 else 2)) {
                val adj = if (thorough) adjustSides(q, mp, kind) else q
                val sAdj = if (thorough) score(adj, mp, kind) else s0
                var r = orderQuad(refine(adj, mp))
                for (i in 0 until 4) {
                    r[i * 2] = r[i * 2].coerceIn(0f, (mp.w - 1).toFloat())
                    r[i * 2 + 1] = r[i * 2 + 1].coerceIn(0f, (mp.h - 1).toFloat())
                }
                var s2 = score(r, mp, kind)
                if (s2 < sAdj) { r = adj; s2 = sAdj }
                if (s2 > bestS) { bestS = s2; best = r }
            }
            val b = best ?: return Result(defaultQuad(w, h), 0f)
            val conf = ((bestS - 0.4f) / 0.4f).coerceIn(0f, 1f)
            return Result(orderQuad(scaled(b, (1.0 / f).toFloat())), conf)
        } finally {
            small.release()
        }
    }

    // ------------------------------------------------------------------ enderezar
    /** Tamaño (ancho, alto) del recorte enderezado. */
    fun outputSize(quad: FloatArray, kind: Kind): Pair<Int, Int> {
        val q = orderQuad(quad)
        val wq = (side(q, 0) + side(q, 2)) / 2
        val hq = (side(q, 1) + side(q, 3)) / 2
        return if (kind == Kind.CARD) {
            val long = min(2000f, max(1000f, max(wq, hq))).toInt()
            val short = (long / CARD_RATIO).roundToInt()
            if (wq >= hq) long to short else short to long
        } else {
            var ratio = max(wq, hq) / max(1f, min(wq, hq))
            if (abs(ratio - 297f / 210f) < 0.08f) ratio = 297f / 210f
            val long = min(3508f, max(1600f, max(wq, hq) * 1.1f)).toInt()
            val short = (long / ratio).roundToInt()
            if (hq >= wq) short to long else long to short
        }
    }

    fun warp(rgb: Mat, quad: FloatArray, outW: Int, outH: Int): Mat {
        val q = orderQuad(quad)
        val src = MatOfPoint2f(Point(q[0].toDouble(), q[1].toDouble()), Point(q[2].toDouble(), q[3].toDouble()),
            Point(q[4].toDouble(), q[5].toDouble()), Point(q[6].toDouble(), q[7].toDouble()))
        val dst = MatOfPoint2f(Point(0.0, 0.0), Point(outW - 1.0, 0.0), Point(outW - 1.0, outH - 1.0), Point(0.0, outH - 1.0))
        val m = Imgproc.getPerspectiveTransform(src, dst)
        val out = Mat()
        Imgproc.warpPerspective(rgb, out, m, Size(outW.toDouble(), outH.toDouble()), Imgproc.INTER_CUBIC, Core.BORDER_REPLICATE)
        src.release(); dst.release(); m.release()
        return out
    }

    /** Recorta y endereza; las tarjetas quedan siempre horizontales. */
    fun straighten(rgb: Mat, quad: FloatArray, kind: Kind): Mat {
        val (w, h) = outputSize(quad, kind)
        val out = warp(rgb, shrink(quad, if (kind == Kind.CARD) 0.012f else 0.004f), w, h)
        if (kind == Kind.CARD && h > w) {
            val r = Mat()
            Core.rotate(out, r, Core.ROTATE_90_CLOCKWISE)
            out.release()
            return r
        }
        return out
    }

    fun rotate(m: Mat, quarterTurns: Int): Mat {
        val r = Mat()
        when (((quarterTurns % 4) + 4) % 4) {
            1 -> Core.rotate(m, r, Core.ROTATE_90_CLOCKWISE)
            2 -> Core.rotate(m, r, Core.ROTATE_180)
            3 -> Core.rotate(m, r, Core.ROTATE_90_COUNTERCLOCKWISE)
            else -> m.copyTo(r)
        }
        return r
    }

    /** Ángulo (grados) de un cuadrilátero, solo para mostrar. */
    fun angleOf(q: FloatArray): Double = Math.toDegrees(atan2((q[3] - q[1]).toDouble(), (q[2] - q[0]).toDouble()))

    @Suppress("unused")
    private fun angles(q: FloatArray): List<Double> = (0 until 4).map { i ->
        val p = (i + 3) % 4; val n = (i + 1) % 4
        val v1x = q[p * 2] - q[i * 2]; val v1y = q[p * 2 + 1] - q[i * 2 + 1]
        val v2x = q[n * 2] - q[i * 2]; val v2y = q[n * 2 + 1] - q[i * 2 + 1]
        Math.toDegrees(acos(((v1x * v2x + v1y * v2y) / (hypot(v1x, v1y) * hypot(v2x, v2y) + 1e-6f)).toDouble().coerceIn(-1.0, 1.0)))
    }
}
