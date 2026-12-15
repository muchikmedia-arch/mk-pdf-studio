package com.muchikmedia.mkpdfstudio.core

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentAdapter.LayoutResultCallback
import android.print.PrintDocumentAdapter.WriteResultCallback
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Dónde se guardan los PDF, y cómo se comparten, abren, imprimen y copian a «Descargas». */
object Storage {
    fun docsDir(ctx: Context): File = File(ctx.filesDir, "docs").apply { mkdirs() }
    fun tempDir(ctx: Context): File = File(ctx.cacheDir, "fotos").apply { mkdirs() }

    fun listDocs(ctx: Context): List<File> =
        docsDir(ctx).listFiles { f -> f.isFile && f.name.endsWith(".pdf", true) }?.sortedByDescending { it.lastModified() }
            ?: emptyList()

    fun defaultName(prefix: String): String =
        prefix + " " + SimpleDateFormat("yyyy-MM-dd HH.mm", Locale.US).format(Date())

    fun cleanName(name: String): String {
        val n = name.trim().replace(Regex("[\\\\/:*?\"<>|]"), "-").take(80)
        return n.ifEmpty { defaultName("Documento") }
    }

    /** Archivo nuevo en «Mis documentos» (no pisa uno existente). */
    fun newDocFile(ctx: Context, name: String): File {
        val base = cleanName(name).removeSuffix(".pdf")
        var f = File(docsDir(ctx), "$base.pdf")
        var i = 2
        while (f.exists()) { f = File(docsDir(ctx), "$base ($i).pdf"); i++ }
        return f
    }

    fun uriFor(ctx: Context, file: File): Uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".archivos", file)

    fun share(ctx: Context, file: File) {
        val uri = uriFor(ctx, file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.nameWithoutExtension)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(send, "Compartir «${file.nameWithoutExtension}»").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Abre el PDF con el lector que tenga el celular. Devuelve false si no hay ninguno. */
    fun open(ctx: Context, file: File): Boolean {
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uriFor(ctx, file), "application/pdf")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try { ctx.startActivity(view); true } catch (_: Exception) { false }
    }

    /** Copia el PDF a la carpeta «Descargas/MK PDF Studio» para verlo desde el explorador de archivos. */
    fun exportToDownloads(ctx: Context, file: File): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/pdf")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/MK PDF Studio")
                }
                val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
                ctx.contentResolver.openOutputStream(uri)?.use { out -> FileInputStream(file).use { it.copyTo(out) } }
                true
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "MK PDF Studio")
                dir.mkdirs()
                file.copyTo(File(dir, file.name), overwrite = true)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    fun print(ctx: Context, file: File) {
        val pm = ctx.getSystemService(Context.PRINT_SERVICE) as PrintManager
        val attrs = PrintAttributes.Builder()
            .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
            .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
            .build()
        pm.print(file.nameWithoutExtension, PdfPrintAdapter(file), attrs)
    }

    private class PdfPrintAdapter(val file: File) : PrintDocumentAdapter() {
        override fun onLayout(old: PrintAttributes?, new: PrintAttributes?, cancel: CancellationSignal?,
                              callback: LayoutResultCallback, extras: Bundle?) {
            if (cancel?.isCanceled == true) { callback.onLayoutCancelled(); return }
            val info = PrintDocumentInfo.Builder(file.name)
                .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                .build()
            callback.onLayoutFinished(info, true)
        }

        override fun onWrite(pages: Array<out PageRange>?, dest: ParcelFileDescriptor, cancel: CancellationSignal?,
                             callback: WriteResultCallback) {
            try {
                FileInputStream(file).use { input -> FileOutputStream(dest.fileDescriptor).use { input.copyTo(it) } }
                callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
            } catch (e: Exception) {
                callback.onWriteFailed(e.message)
            }
        }
    }

    // ------------------------------------------------------------------ actualizaciones
    class Update(val versionCode: Int, val versionName: String, val url: String, val notes: String)

    private const val UPDATE_URL =
        "https://raw.githubusercontent.com/muchikmedia-arch/mk-pdf-studio/main/android.json"

    /** Consulta si hay una versión nueva (se llama en segundo plano; sin internet, devuelve null). */
    fun checkUpdate(currentCode: Int): Update? {
        return try {
            val c = URL(UPDATE_URL).openConnection() as HttpURLConnection
            c.connectTimeout = 6000
            c.readTimeout = 6000
            c.setRequestProperty("User-Agent", "MKPDFStudio-Android")
            val body = c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            c.disconnect()
            val j = org.json.JSONObject(body)
            val code = j.optInt("versionCode", 0)
            if (code > currentCode) Update(code, j.optString("versionName"), j.optString("apk"), j.optString("notes")) else null
        } catch (_: Exception) {
            null
        }
    }
}
