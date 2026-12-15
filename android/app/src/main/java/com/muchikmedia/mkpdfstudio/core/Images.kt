package com.muchikmedia.mkpdfstudio.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max

/** Conversión entre fotos (Bitmap/archivos) e imágenes de OpenCV. */
object Images {
    const val MAX_SIDE = 3200

    /** Carga una foto (galería, WhatsApp, cámara) derecha según su EXIF y no más grande que [maxSide]. */
    fun load(ctx: Context, uri: Uri, maxSide: Int = MAX_SIDE): Bitmap {
        val cr = ctx.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = cr.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw IllegalArgumentException("No se pudo abrir la foto")
        val orientation = try {
            cr.openInputStream(uri).use { s ->
                if (s == null) ExifInterface.ORIENTATION_NORMAL
                else ExifInterface(s).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        return limit(rotateExif(bmp, orientation), maxSide)
    }

    fun loadFile(path: String, maxSide: Int = MAX_SIDE): Bitmap {
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val bmp = BitmapFactory.decodeFile(path, opts) ?: throw IllegalArgumentException("No se pudo abrir la imagen")
        return limit(bmp, maxSide)
    }

    private fun rotateExif(bmp: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
            else -> return bmp
        }
        val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (r != bmp) bmp.recycle()
        return r
    }

    fun rotate(bmp: Bitmap, degrees: Int): Bitmap {
        if (degrees % 360 == 0) return bmp
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    }

    fun limit(bmp: Bitmap, maxSide: Int): Bitmap {
        val s = max(bmp.width, bmp.height)
        if (s <= maxSide) return bmp
        val f = maxSide.toFloat() / s
        val r = Bitmap.createScaledBitmap(bmp, (bmp.width * f).toInt(), (bmp.height * f).toInt(), true)
        if (r != bmp) bmp.recycle()
        return r
    }

    /** Bitmap -> Mat RGB (CV_8UC3). */
    fun toMat(bmp: Bitmap): Mat {
        val src = if (bmp.config == Bitmap.Config.ARGB_8888) bmp else bmp.copy(Bitmap.Config.ARGB_8888, false)
        val rgba = Mat()
        Utils.bitmapToMat(src, rgba)
        val rgb = Mat()
        Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
        rgba.release()
        return rgb
    }

    /** Mat RGB (CV_8UC3) o gris -> Bitmap. */
    fun toBitmap(m: Mat): Bitmap {
        val bmp = Bitmap.createBitmap(m.cols(), m.rows(), Bitmap.Config.ARGB_8888)
        val rgba = Mat()
        if (m.channels() == 1) Imgproc.cvtColor(m, rgba, Imgproc.COLOR_GRAY2RGBA)
        else Imgproc.cvtColor(m, rgba, Imgproc.COLOR_RGB2RGBA)
        Utils.matToBitmap(rgba, bmp)
        rgba.release()
        return bmp
    }

    fun thumbnail(bmp: Bitmap, side: Int): Bitmap {
        val s = max(bmp.width, bmp.height)
        if (s <= side) return bmp
        val f = side.toFloat() / s
        return Bitmap.createScaledBitmap(bmp, max(1, (bmp.width * f).toInt()), max(1, (bmp.height * f).toInt()), true)
    }

    fun resizeMat(m: Mat, w: Int, h: Int): Mat {
        val r = Mat()
        val interp = if (w < m.cols()) Imgproc.INTER_AREA else Imgproc.INTER_CUBIC
        Imgproc.resize(m, r, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, interp)
        return r
    }

    fun saveJpeg(bmp: Bitmap, file: File, quality: Int = 90): File {
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }
        return file
    }

    fun jpegBytes(bmp: Bitmap, quality: Int = 90): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }
}
