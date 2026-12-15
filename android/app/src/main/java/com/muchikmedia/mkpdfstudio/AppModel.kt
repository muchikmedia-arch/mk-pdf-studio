package com.muchikmedia.mkpdfstudio

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.muchikmedia.mkpdfstudio.core.A4
import com.muchikmedia.mkpdfstudio.core.DocDetect
import com.muchikmedia.mkpdfstudio.core.Enhance
import com.muchikmedia.mkpdfstudio.core.Filter
import com.muchikmedia.mkpdfstudio.core.Images
import com.muchikmedia.mkpdfstudio.core.PdfWriter
import com.muchikmedia.mkpdfstudio.core.Storage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/** Pantallas de la app. */
sealed class Screen {
    data object Home : Screen()
    data class Scanner(val dniSlot: Int = -1) : Screen()      // -1 = escanear hojas
    data object Crop : Screen()
    data object Pages : Screen()
    data object Dni : Screen()
    data object Docs : Screen()
    data class Saved(val path: String) : Screen()
}

/** Una página escaneada (foto original + esquinas + filtro). */
class ScanPage(val id: Long, val photoPath: String, quad: FloatArray, conf: Float) {
    var quad by mutableStateOf(quad)
    var conf by mutableStateOf(conf)
    var rotation by mutableIntStateOf(0)
    var filter by mutableStateOf(Filter.DOCUMENTO)
    var thumb by mutableStateOf<Bitmap?>(null)
    var processedPath: String? = null
    var busy by mutableStateOf(true)
}

/** Una cara del DNI. */
class DniCard(val photoPath: String, quad: FloatArray, conf: Float) {
    var quad by mutableStateOf(quad)
    var conf by mutableStateOf(conf)
    var rotation by mutableIntStateOf(0)
    var flat: Bitmap? = null                 // tarjeta enderezada sin filtro
    var shown by mutableStateOf<Bitmap?>(null)
    var busy by mutableStateOf(true)
}

/** Lo que se está recortando en la pantalla «Ajustar bordes». */
class CropRequest(
    val photoPath: String,
    val kind: DocDetect.Kind,
    val quad: FloatArray,
    val conf: Float,
    val onDone: (FloatArray, Int) -> Unit,     // esquinas, giro extra de la foto (cuartos de vuelta)
    val onCancel: () -> Unit,
)

class AppModel(app: Application) : AndroidViewModel(app) {
    private val ctx get() = getApplication<Application>()
    private val cpu = Mutex()

    var screen by mutableStateOf<Screen>(Screen.Home)
    val backStack = ArrayList<Screen>()
    var message by mutableStateOf<String?>(null)
    var working by mutableStateOf<String?>(null)
    var update by mutableStateOf<Storage.Update?>(null)
    var incoming by mutableStateOf<List<Uri>>(emptyList())

    // escaneo de hojas
    val pages = mutableStateListOf<ScanPage>()
    var pagesFilter by mutableStateOf(Filter.DOCUMENTO)
    var docName by mutableStateOf("")

    // DNI
    val dni = mutableStateListOf<DniCard?>(null, null)
    var dniFilter by mutableStateOf(Filter.AUTO)
    var dniBrightness by mutableIntStateOf(0)
    var dniContrast by mutableIntStateOf(0)
    var dniScale by mutableStateOf(1.0)
    var dniPlacement by mutableStateOf(A4.Placement.ARRIBA)
    var dniBorder by mutableStateOf(true)
    var dniPreview by mutableStateOf<Bitmap?>(null)

    var crop by mutableStateOf<CropRequest?>(null)

    // ------------------------------------------------------------------ navegación
    fun go(s: Screen) {
        backStack.add(screen)
        screen = s
    }

    fun back(): Boolean {
        if (backStack.isEmpty()) return false
        screen = backStack.removeAt(backStack.size - 1)
        return true
    }

    fun home() {
        backStack.clear()
        screen = Screen.Home
    }

    fun checkUpdate() {
        viewModelScope.launch(Dispatchers.IO) {
            val u = Storage.checkUpdate(BuildConfig.VERSION_CODE)
            withContext(Dispatchers.Main) { update = u }
        }
    }

    // ------------------------------------------------------------------ fotos
    private fun savePhoto(bmp: Bitmap): String {
        val f = File(Storage.tempDir(ctx), "foto_${System.nanoTime()}.jpg")
        Images.saveJpeg(bmp, f, 92)
        return f.path
    }

    private suspend fun detect(bmp: Bitmap, kind: DocDetect.Kind): DocDetect.Result = cpu.withLock {
        val m = Images.toMat(bmp)
        try { DocDetect.findQuad(m, kind, thorough = true) } finally { m.release() }
    }

    /** Foto recién tomada o elegida: detecta bordes y abre «Ajustar bordes» (o la agrega directo). */
    fun addPhoto(bmp: Bitmap, dniSlot: Int, review: Boolean, then: () -> Unit = {}) {
        val kind = if (dniSlot >= 0) DocDetect.Kind.CARD else DocDetect.Kind.PAGE
        working = "Buscando los bordes…"
        viewModelScope.launch(Dispatchers.Default) {
            val path = savePhoto(bmp)
            val res = detect(bmp, kind)
            bmp.recycle()
            withContext(Dispatchers.Main) {
                working = null
                if (review || res.conf < 0.45f) {
                    crop = CropRequest(path, kind, res.quad, res.conf,
                        onDone = { q, rot -> applyRotationToPhoto(path, rot); commitPhoto(path, q, 1f, 0, dniSlot); then() },
                        onCancel = { File(path).delete() })
                    go(Screen.Crop)
                } else {
                    commitPhoto(path, res.quad, res.conf, 0, dniSlot)
                    then()
                }
            }
        }
    }

    fun addFromUris(uris: List<Uri>, dniSlot: Int) {
        if (uris.isEmpty()) return
        working = "Abriendo las fotos…"
        viewModelScope.launch(Dispatchers.Default) {
            uris.forEachIndexed { i, uri ->
                try {
                    val bmp = Images.load(ctx, uri)
                    val slot = if (dniSlot >= 0) (dniSlot + i).coerceAtMost(1) else -1
                    val kind = if (slot >= 0) DocDetect.Kind.CARD else DocDetect.Kind.PAGE
                    val path = savePhoto(bmp)
                    val res = detect(bmp, kind)
                    bmp.recycle()
                    withContext(Dispatchers.Main) { commitPhoto(path, res.quad, res.conf, 0, slot) }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) { message = "No se pudo abrir una de las fotos." }
                }
            }
            withContext(Dispatchers.Main) { working = null }
        }
    }

    private fun commitPhoto(path: String, quad: FloatArray, conf: Float, rot: Int, dniSlot: Int) {
        if (dniSlot >= 0) {
            val card = DniCard(path, quad, conf)
            card.rotation = rot
            dni[dniSlot] = card
            processDni(card)
        } else {
            val p = ScanPage(System.nanoTime(), path, quad, conf)
            p.rotation = rot
            p.filter = pagesFilter
            pages.add(p)
            processPage(p)
        }
    }

    // ------------------------------------------------------------------ hojas
    fun processPage(p: ScanPage) {
        p.busy = true
        viewModelScope.launch(Dispatchers.Default) {
            cpu.withLock {
                try {
                    val bmp = Images.loadFile(p.photoPath)
                    val m = Images.toMat(bmp)
                    bmp.recycle()
                    val flat = DocDetect.straighten(m, p.quad, DocDetect.Kind.PAGE)
                    m.release()
                    val rot = DocDetect.rotate(flat, p.rotation)
                    flat.release()
                    val out = Enhance.apply(rot, p.filter)
                    rot.release()
                    val res = Images.toBitmap(out)
                    out.release()
                    val f = File(Storage.tempDir(ctx), "pagina_${p.id}.jpg")
                    Images.saveJpeg(res, f, 88)
                    val th = Images.thumbnail(res, 420)
                    if (th != res) res.recycle()
                    withContext(Dispatchers.Main) {
                        p.processedPath = f.path
                        p.thumb = th
                        p.busy = false
                    }
                } catch (e: Throwable) {
                    withContext(Dispatchers.Main) { p.busy = false; message = "No se pudo procesar la página." }
                }
            }
        }
    }

    fun setPagesFilter(f: Filter) {
        pagesFilter = f
        pages.forEach { it.filter = f; processPage(it) }
    }

    fun rotatePage(p: ScanPage) { p.rotation = (p.rotation + 1) % 4; processPage(p) }

    fun removePage(p: ScanPage) {
        pages.remove(p)
        File(p.photoPath).delete()
        p.processedPath?.let { File(it).delete() }
    }

    fun movePage(p: ScanPage, delta: Int) {
        val i = pages.indexOf(p)
        val j = (i + delta).coerceIn(0, pages.size - 1)
        if (i >= 0 && i != j) { pages.removeAt(i); pages.add(j, p) }
    }

    fun editPageCorners(p: ScanPage) {
        crop = CropRequest(p.photoPath, DocDetect.Kind.PAGE, p.quad, p.conf,
            onDone = { q, rot -> applyRotationToPhoto(p.photoPath, rot); p.quad = q; p.conf = 1f; processPage(p) },
            onCancel = {})
        go(Screen.Crop)
    }

    /** Si en «Ajustar bordes» se giró la foto, se guarda girada para no perder el giro. */
    private fun applyRotationToPhoto(path: String, rot: Int) {
        if (rot % 4 == 0) return
        val bmp = Images.loadFile(path)
        val r = Images.rotate(bmp, 90 * rot)
        Images.saveJpeg(r, File(path), 92)
        if (r != bmp) r.recycle()
        bmp.recycle()
    }

    fun clearPages() {
        pages.forEach { File(it.photoPath).delete(); it.processedPath?.let { p -> File(p).delete() } }
        pages.clear()
        docName = ""
    }

    fun savePages(onSaved: (File) -> Unit) {
        if (pages.isEmpty() || pages.any { it.busy || it.processedPath == null }) {
            message = "Espera a que terminen de prepararse las páginas."
            return
        }
        working = "Guardando el PDF…"
        val list = pages.toList()
        val name = docName.ifBlank { Storage.defaultName("Escaneo") }
        viewModelScope.launch(Dispatchers.Default) {
            try {
                val pdf = PdfWriter()
                for (p in list) {
                    val bmp = Images.loadFile(p.processedPath!!, 3508)
                    // la hoja se pone en una página del mismo tamaño (A4 si es A4), ancho máx. A4
                    val portrait = bmp.height >= bmp.width
                    val pw = if (portrait) PdfWriter.A4_W_PT else PdfWriter.A4_H_PT
                    val ph = pw * bmp.height / bmp.width
                    // ~200 ppp para que el archivo sea liviano y nítido
                    val targetW = (pw / 72.0 * 200).roundToInt()
                    val scaled = if (bmp.width > targetW) Bitmap.createScaledBitmap(bmp, targetW,
                        max(1, (bmp.height * targetW.toDouble() / bmp.width).roundToInt()), true) else bmp
                    val jpg = Images.jpegBytes(scaled, if (p.filter == Filter.BN) 80 else 85)
                    val page = pdf.addPage(pw, ph)
                    page.images.add(PdfWriter.Img(jpg, scaled.width, scaled.height, 0.0, 0.0, pw, ph))
                    if (scaled != bmp) scaled.recycle()
                    bmp.recycle()
                }
                val file = Storage.newDocFile(ctx, name)
                pdf.save(file, name)
                Storage.exportToDownloads(ctx, file)
                withContext(Dispatchers.Main) { working = null; onSaved(file) }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) { working = null; message = "No se pudo guardar el PDF: ${e.message}" }
            }
        }
    }

    // ------------------------------------------------------------------ DNI
    fun processDni(card: DniCard, refreshFlat: Boolean = true) {
        card.busy = true
        viewModelScope.launch(Dispatchers.Default) {
            cpu.withLock {
                try {
                    if (refreshFlat || card.flat == null) {
                        val bmp = Images.loadFile(card.photoPath)
                        val m = Images.toMat(bmp)
                        bmp.recycle()
                        val flat = DocDetect.straighten(m, card.quad, DocDetect.Kind.CARD)
                        m.release()
                        card.flat?.recycle()
                        card.flat = Images.toBitmap(flat)
                        flat.release()
                    }
                    val shown = renderCard(card)
                    withContext(Dispatchers.Main) {
                        card.shown = shown
                        card.busy = false
                        refreshDniPreview()
                    }
                } catch (e: Throwable) {
                    withContext(Dispatchers.Main) { card.busy = false; message = "No se pudo procesar la foto." }
                }
            }
        }
    }

    private fun renderCard(card: DniCard): Bitmap {
        val m = Images.toMat(card.flat!!)
        val r = DocDetect.rotate(m, card.rotation)
        m.release()
        val e = Enhance.apply(r, dniFilter, dniBrightness, dniContrast)
        r.release()
        var bmp = Images.toBitmap(e)
        e.release()
        if (bmp.height > bmp.width) bmp = Images.rotate(bmp, 90)
        return bmp
    }

    /** Cambiaron los ajustes (filtro, brillo…): se vuelven a preparar las dos caras. */
    fun dniOptionsChanged() {
        dni.filterNotNull().forEach { processDni(it, refreshFlat = false) }
        refreshDniPreview()
    }

    fun refreshDniPreview() {
        val cards = dni.filterNotNull().mapNotNull { it.shown }
        if (cards.isEmpty()) { dniPreview = null; return }
        val scale = dniScale; val pl = dniPlacement; val border = dniBorder
        viewModelScope.launch(Dispatchers.Default) {
            val prev = A4.preview(cards, scale, pl, border, 700)
            withContext(Dispatchers.Main) { dniPreview = prev }
        }
    }

    fun rotateDni(i: Int) {
        val c = dni[i] ?: return
        c.rotation = (c.rotation + 1) % 4
        processDni(c, refreshFlat = false)
    }

    fun removeDni(i: Int) {
        dni[i]?.let { File(it.photoPath).delete(); it.flat?.recycle() }
        dni[i] = null
        refreshDniPreview()
    }

    fun editDniCorners(i: Int) {
        val c = dni[i] ?: return
        crop = CropRequest(c.photoPath, DocDetect.Kind.CARD, c.quad, c.conf,
            onDone = { q, rot -> applyRotationToPhoto(c.photoPath, rot); c.quad = q; c.conf = 1f; processDni(c) },
            onCancel = {})
        go(Screen.Crop)
    }

    fun clearDni() {
        for (i in 0..1) removeDni(i)
    }

    fun saveDni(onSaved: (File) -> Unit) {
        val cards = dni.filterNotNull()
        if (cards.isEmpty() || cards.any { it.busy || it.shown == null }) {
            message = "Espera a que terminen de prepararse las fotos."
            return
        }
        working = "Guardando el PDF…"
        val bmps = cards.map { it.shown!! }
        viewModelScope.launch(Dispatchers.Default) {
            try {
                val name = Storage.defaultName("DNI")
                val file = Storage.newDocFile(ctx, name)
                A4.savePdf(bmps, file, dniScale, dniPlacement, dniBorder, name)
                Storage.exportToDownloads(ctx, file)
                withContext(Dispatchers.Main) { working = null; onSaved(file) }
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) { working = null; message = "No se pudo guardar el PDF: ${e.message}" }
            }
        }
    }
}
