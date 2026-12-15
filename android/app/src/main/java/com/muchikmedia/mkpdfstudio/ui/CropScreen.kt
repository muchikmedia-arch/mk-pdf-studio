package com.muchikmedia.mkpdfstudio.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.RotateRight
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.muchikmedia.mkpdfstudio.AppModel
import com.muchikmedia.mkpdfstudio.core.DocDetect
import com.muchikmedia.mkpdfstudio.core.Enhance
import com.muchikmedia.mkpdfstudio.core.Filter
import com.muchikmedia.mkpdfstudio.core.Images
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val DISPLAY_SIDE = 1600

/** Foto para mostrar (aclarada, para ver bien las esquinas) y escala respecto a la foto original. */
private class Shown(val bmp: Bitmap, val img: ImageBitmap, val factor: Float)

@Composable
fun CropScreen(m: AppModel) {
    val req = m.crop
    if (req == null) {
        LaunchedEffect(Unit) { m.back() }
        return
    }
    val scope = rememberCoroutineScope()
    var shown by remember { mutableStateOf<Shown?>(null) }
    var quad by remember { mutableStateOf<FloatArray?>(null) }        // en coordenadas de la foto mostrada
    var turns by remember { mutableIntStateOf(0) }
    var dragging by remember { mutableIntStateOf(-1) }
    var busy by remember { mutableStateOf(true) }

    fun prepare(rot: Int, keepQuad: FloatArray?) {
        busy = true
        scope.launch(Dispatchers.Default) {
            val full = Images.loadFile(req.photoPath)
            val fullMax = max(full.width, full.height)
            val disp = Images.rotate(Images.limit(full, DISPLAY_SIDE), 90 * rot)
            val mat = Images.toMat(disp)
            val bright = Enhance.apply(mat, Filter.AUTO)
            mat.release()
            val brightBmp = Images.toBitmap(bright)
            bright.release()
            // factor: píxeles de la foto original (girada) por píxel mostrado
            val factor = fullMax.toFloat() / max(disp.width, disp.height)
            withContext(Dispatchers.Main) {
                shown = Shown(disp, brightBmp.asImageBitmap(), factor)
                quad = keepQuad ?: DocDetect.scaled(req.quad, 1f / factor)
                busy = false
            }
        }
    }
    LaunchedEffect(req) { prepare(0, null) }

    fun rotateQuadCW(q: FloatArray, h: Int): FloatArray {
        // giro horario de 90°: (x, y) -> (h - 1 - y, x)
        val r = FloatArray(8)
        for (i in 0 until 4) { r[i * 2] = h - 1 - q[i * 2 + 1]; r[i * 2 + 1] = q[i * 2] }
        return DocDetect.orderQuad(r)
    }

    Column(Modifier.fillMaxSize().background(Color(0xFF2B3140))) {
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { req.onCancel(); m.crop = null; m.back() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Cancelar", tint = Color.White)
            }
            Text("Ajustar los bordes", color = Color.White, style = MaterialTheme.typography.titleLarge)
        }
        Text(
            "Arrastra los 4 círculos a las esquinas ${if (req.kind == DocDetect.Kind.CARD) "de la tarjeta" else "de la hoja"}. " +
                "Al arrastrar, la lupa te muestra la esquina de cerca.",
            color = Color(0xFFD8DEE9), style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        Box(Modifier.weight(1f).fillMaxWidth().padding(10.dp), contentAlignment = Alignment.Center) {
            val s = shown
            val q = quad
            if (busy || s == null || q == null) {
                CircularProgressIndicator(color = Color.White)
            } else {
                Canvas(
                    Modifier.fillMaxSize().pointerInput(s) {
                        fun geom(): Triple<Float, Float, Float> {
                            val sc = min(size.width.toFloat() / s.bmp.width, size.height.toFloat() / s.bmp.height)
                            return Triple(sc, (size.width - s.bmp.width * sc) / 2f, (size.height - s.bmp.height * sc) / 2f)
                        }
                        detectDragGestures(
                            onDragStart = { pos ->
                                val (sc, ox, oy) = geom()
                                val cur = quad ?: return@detectDragGestures
                                var best = -1
                                var bd = Float.MAX_VALUE
                                for (i in 0 until 4) {
                                    val d = hypot(ox + cur[i * 2] * sc - pos.x, oy + cur[i * 2 + 1] * sc - pos.y)
                                    if (d < bd) { bd = d; best = i }
                                }
                                dragging = if (bd < 60.dp.toPx()) best else -1
                            },
                            onDragEnd = {
                                dragging = -1
                                quad?.let { quad = DocDetect.orderQuad(it) }
                            },
                            onDragCancel = { dragging = -1 },
                            onDrag = { change, amount ->
                                val i = dragging
                                val cur = quad
                                if (i >= 0 && cur != null) {
                                    change.consume()
                                    val (sc, _, _) = geom()
                                    val n = cur.copyOf()
                                    n[i * 2] = (n[i * 2] + amount.x / sc).coerceIn(0f, (s.bmp.width - 1).toFloat())
                                    n[i * 2 + 1] = (n[i * 2 + 1] + amount.y / sc).coerceIn(0f, (s.bmp.height - 1).toFloat())
                                    quad = n
                                }
                            },
                        )
                    },
                ) {
                    val sc = min(size.width / s.bmp.width, size.height / s.bmp.height)
                    val ox = (size.width - s.bmp.width * sc) / 2
                    val oy = (size.height - s.bmp.height * sc) / 2
                    val dw = (s.bmp.width * sc).roundToInt()
                    val dh = (s.bmp.height * sc).roundToInt()
                    drawImage(s.img, srcOffset = IntOffset.Zero, srcSize = IntSize(s.bmp.width, s.bmp.height),
                        dstOffset = IntOffset(ox.roundToInt(), oy.roundToInt()), dstSize = IntSize(dw, dh))
                    fun pt(i: Int) = Offset(ox + q[i * 2] * sc, oy + q[i * 2 + 1] * sc)
                    val poly = Path().apply { moveTo(pt(0).x, pt(0).y); for (i in 1 until 4) lineTo(pt(i).x, pt(i).y); close() }
                    val all = Path().apply { addRect(Rect(ox, oy, ox + dw, oy + dh)) }
                    val outside = Path().apply { op(all, poly, PathOperation.Difference) }
                    drawPath(outside, Color(0x88000000))
                    drawPath(poly, Accent, style = Stroke(width = 3.dp.toPx()))
                    for (i in 0 until 4) {
                        drawCircle(Color.White.copy(alpha = if (i == dragging) 0.5f else 0.85f), 14.dp.toPx(), pt(i))
                        drawCircle(Accent, 14.dp.toPx(), pt(i), style = Stroke(width = 3.dp.toPx()))
                    }
                    // lupa
                    val d = dragging
                    if (d >= 0) {
                        val r = 64.dp.toPx()
                        val zoom = 3f
                        val p = pt(d)
                        val cx = (if (p.x > size.width / 2) p.x - r - 36.dp.toPx() else p.x + r + 36.dp.toPx()).coerceIn(r, size.width - r)
                        val cy = (if (p.y > size.height / 2) p.y - r - 36.dp.toPx() else p.y + r + 36.dp.toPx()).coerceIn(r, size.height - r)
                        val half = r / (sc * zoom)
                        val sx = (q[d * 2] - half).roundToInt()
                        val sy = (q[d * 2 + 1] - half).roundToInt()
                        val sz = (2 * half).roundToInt().coerceAtLeast(2)
                        val circle = Path().apply { addOval(Rect(cx - r, cy - r, cx + r, cy + r)) }
                        clipPath(circle) {
                            drawRect(Color(0xFF2B3140), Offset(cx - r, cy - r), androidx.compose.ui.geometry.Size(2 * r, 2 * r))
                            val x0 = sx.coerceIn(0, s.bmp.width - 1)
                            val y0 = sy.coerceIn(0, s.bmp.height - 1)
                            val w0 = min(sz - (x0 - sx), s.bmp.width - x0).coerceAtLeast(1)
                            val h0 = min(sz - (y0 - sy), s.bmp.height - y0).coerceAtLeast(1)
                            val k = 2 * r / sz
                            drawImage(s.img, srcOffset = IntOffset(x0, y0), srcSize = IntSize(w0, h0),
                                dstOffset = IntOffset((cx - r + (x0 - sx) * k).roundToInt(), (cy - r + (y0 - sy) * k).roundToInt()),
                                dstSize = IntSize((w0 * k).roundToInt(), (h0 * k).roundToInt()))
                        }
                        drawCircle(Color.White, r, Offset(cx, cy), style = Stroke(width = 3.dp.toPx()))
                        drawLine(Accent, Offset(cx - 14, cy), Offset(cx + 14, cy), strokeWidth = 2.dp.toPx())
                        drawLine(Accent, Offset(cx, cy - 14), Offset(cx, cy + 14), strokeWidth = 2.dp.toPx())
                    }
                }
            }
        }
        Column(
            Modifier.fillMaxWidth().background(Color.White).navigationBarsPadding().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                BigButton("Girar", Icons.Filled.RotateRight, {
                    val s = shown ?: return@BigButton
                    val q = quad ?: return@BigButton
                    val nq = rotateQuadCW(q, s.bmp.height)
                    turns = (turns + 1) % 4
                    prepare(turns, nq)
                }, Modifier.weight(1f), enabled = !busy, primary = false)
                BigButton("Detectar", Icons.Filled.AutoFixHigh, {
                    val s = shown ?: return@BigButton
                    busy = true
                    scope.launch(Dispatchers.Default) {
                        val mat = Images.toMat(s.bmp)
                        val r = DocDetect.findQuad(mat, req.kind, thorough = true)
                        mat.release()
                        withContext(Dispatchers.Main) { quad = r.quad; busy = false }
                    }
                }, Modifier.weight(1f), enabled = !busy, primary = false)
                BigButton("Todo", Icons.Filled.Crop, {
                    val s = shown ?: return@BigButton
                    quad = DocDetect.defaultQuad(s.bmp.width, s.bmp.height, 0f)
                }, Modifier.weight(1f), enabled = !busy, primary = false)
            }
            BigButton("Listo", Icons.Filled.Check, {
                val s = shown ?: return@BigButton
                val q = quad ?: return@BigButton
                val full = DocDetect.scaled(DocDetect.orderQuad(q), s.factor)
                val r = req
                m.crop = null
                m.back()
                r.onDone(full, turns)
            }, Modifier.fillMaxWidth(), enabled = !busy)
        }
    }
}
