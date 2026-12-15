package com.muchikmedia.mkpdfstudio.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.muchikmedia.mkpdfstudio.AppModel
import com.muchikmedia.mkpdfstudio.Screen
import com.muchikmedia.mkpdfstudio.core.DocDetect
import com.muchikmedia.mkpdfstudio.core.Images
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.min

/** Lo que encontró el análisis en vivo, en coordenadas 0–1 de la imagen ya girada. */
private class LiveQuad(val q: FloatArray, val conf: Float, val imgW: Int, val imgH: Int)

@Composable
fun ScannerScreen(m: AppModel, dniSlot: Int) {
    val ctx = LocalContext.current
    val isCard = dniSlot >= 0
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) ask.launch(Manifest.permission.CAMERA) }

    if (!granted) {
        Column(Modifier.fillMaxSize().background(Bg).statusBarsPadding().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Se necesita permiso para usar la cámara", style = MaterialTheme.typography.titleLarge)
            Text("La cámara solo se usa para tomar las fotos de tus documentos. Nada sale de tu celular.",
                color = Muted)
            BigButton("Dar permiso", null, { ask.launch(Manifest.permission.CAMERA) })
            BigButton("Volver", Icons.AutoMirrored.Filled.ArrowBack, { m.back() }, primary = false)
        }
        return
    }

    val lifecycle = LocalLifecycleOwner.current
    val analysisExec = remember { Executors.newSingleThreadExecutor() }
    val busy = remember { AtomicBoolean(false) }
    var live by remember { mutableStateOf<LiveQuad?>(null) }
    var torch by remember { mutableStateOf(false) }
    var auto by remember { mutableStateOf(!isCard) }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var capturing by remember { mutableStateOf(false) }
    var stableSince by remember { mutableLongStateOf(0L) }
    var lastQuad by remember { mutableStateOf<FloatArray?>(null) }
    var lastFrame by remember { mutableLongStateOf(0L) }
    val captureExec = remember { Executors.newSingleThreadExecutor() }
    val capture = remember {
        ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setResolutionSelector(ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                // ~8 megapíxeles bastan para un documento y no llenan la memoria de celulares modestos
                .setResolutionStrategy(ResolutionStrategy(android.util.Size(3264, 2448),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                .build())
            .build()
    }
    val previewView = remember { PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FIT_CENTER } }

    fun takePicture() {
        if (capturing) return
        capturing = true
        // la foto se prepara en segundo plano (girar y achicar una foto grande toma un momento)
        capture.takePicture(captureExec, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val rot = image.imageInfo.rotationDegrees
                val bmp = try { image.toBitmap() } catch (e: Throwable) { null }
                image.close()
                if (bmp == null) { capturing = false; m.message = "No se pudo tomar la foto."; return }
                val rotated = Images.rotate(bmp, rot)
                if (rotated != bmp) bmp.recycle()
                val upright = Images.limit(rotated, Images.MAX_SIDE)
                ContextCompat.getMainExecutor(ctx).execute {
                    if (isCard) {
                        m.addPhoto(upright, dniSlot, review = true) {
                            m.screen = Screen.Dni; m.backStack.clear(); m.backStack.add(Screen.Home)
                        }
                    } else {
                        m.addPhoto(upright, -1, review = !auto)
                    }
                    capturing = false
                    stableSince = 0L
                }
            }

            override fun onError(exception: ImageCaptureException) {
                capturing = false
                m.message = "No se pudo tomar la foto: ${exception.message}"
            }
        })
    }

    DisposableEffect(lifecycle) {
        val future = ProcessCameraProvider.getInstance(ctx)
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder()
                .setResolutionSelector(ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY).build())
                .build()
            preview.setSurfaceProvider(previewView.surfaceProvider)
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY).build())
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
            analysis.setAnalyzer(analysisExec) { image ->
                val now = System.currentTimeMillis()
                if (busy.get() || now - lastFrame < 180) { image.close(); return@setAnalyzer }
                busy.set(true)
                lastFrame = now
                try {
                    val rot = image.imageInfo.rotationDegrees
                    val raw = image.toBitmap()
                    image.close()
                    val small = Images.rotate(Images.thumbnail(raw, 480), rot)
                    val mat = Images.toMat(small)
                    val res = DocDetect.findQuad(mat, if (isCard) DocDetect.Kind.CARD else DocDetect.Kind.PAGE, thorough = false)
                    mat.release()
                    val w = small.width; val h = small.height
                    val norm = FloatArray(8) { if (it % 2 == 0) res.quad[it] / w else res.quad[it] / h }
                    live = if (res.conf > 0.25f) LiveQuad(norm, res.conf, w, h) else null
                } catch (_: Throwable) {
                    try { image.close() } catch (_: Throwable) {}
                } finally {
                    busy.set(false)
                }
            }
            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(lifecycle, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis, capture)
            } catch (e: Exception) {
                m.message = "No se pudo abrir la cámara: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(ctx))
        onDispose {
            try { future.get().unbindAll() } catch (_: Exception) {}
            analysisExec.shutdown()
            captureExec.shutdown()
        }
    }

    // captura automática: el documento quieto y bien encontrado durante ~1,3 s
    LaunchedEffect(live) {
        val l = live
        val prev = lastQuad
        if (l == null || l.conf < 0.55f) { stableSince = 0L; lastQuad = null; return@LaunchedEffect }
        val moved = prev == null || (0 until 8).any { abs(l.q[it] - prev[it]) > 0.02f }
        lastQuad = l.q
        val now = System.currentTimeMillis()
        if (moved) stableSince = now
        else if (auto && !capturing && m.working == null && stableSince > 0 && now - stableSince > 1300) takePicture()
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView({ previewView }, modifier = Modifier.fillMaxSize())
        // recuadro de lo detectado
        Canvas(Modifier.fillMaxSize()) {
            val l = live ?: return@Canvas
            val s = min(size.width / l.imgW, size.height / l.imgH)
            val ox = (size.width - l.imgW * s) / 2
            val oy = (size.height - l.imgH * s) / 2
            val p = Path()
            for (i in 0 until 4) {
                val x = ox + l.q[i * 2] * l.imgW * s
                val y = oy + l.q[i * 2 + 1] * l.imgH * s
                if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
            }
            p.close()
            val good = l.conf >= 0.55f
            val c = if (good) Color(0xFF34C759) else Color(0xFFFFC107)
            drawPath(p, c.copy(alpha = 0.18f))
            drawPath(p, c, style = Stroke(width = 4.dp.toPx()))
            for (i in 0 until 4) {
                drawCircle(Color.White, 7.dp.toPx(), Offset(ox + l.q[i * 2] * l.imgW * s, oy + l.q[i * 2 + 1] * l.imgH * s))
            }
        }
        // barra superior
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().background(Color(0x88000000)).padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { m.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Volver", tint = Color.White) }
            Text(
                if (isCard) "Foto del DNI: ${if (dniSlot == 0) "adelante" else "atrás"}" else "Escanear documento",
                color = Color.White, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { torch = !torch; camera?.cameraControl?.enableTorch(torch) }) {
                Icon(if (torch) Icons.Filled.FlashOn else Icons.Filled.FlashOff, "Linterna", tint = Color.White)
            }
        }
        // ayuda
        val hint = when {
            m.working != null -> m.working!!
            live == null -> if (isCard) "Pon el DNI sobre una mesa y enfócalo completo" else "Enfoca la hoja completa"
            (live?.conf ?: 0f) < 0.55f -> "Acércate un poco o pon la hoja sobre un fondo más oscuro"
            auto && !isCard -> "Quieto… se tomará la foto sola"
            else -> "Listo: toca el botón para tomar la foto"
        }
        Text(
            hint, color = Color.White, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.align(Alignment.Center).clip(RoundedCornerShape(12.dp)).background(Color(0x99000000))
                .padding(horizontal = 14.dp, vertical = 8.dp),
        )
        // barra inferior
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color(0x99000000)).navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            if (!isCard) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = auto, onCheckedChange = { auto = it },
                        colors = SwitchDefaults.colors(checkedTrackColor = Accent))
                    Spacer(Modifier.width(8.dp))
                    Text("Tomar la foto sola cuando la hoja esté quieta", color = Color.White,
                        style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(10.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                // miniatura de la última página
                Box(Modifier.size(64.dp), contentAlignment = Alignment.Center) {
                    val last = m.pages.lastOrNull()?.thumb
                    if (!isCard && last != null) {
                        Image(last.asImageBitmap(), null, contentScale = ContentScale.Crop,
                            modifier = Modifier.size(56.dp).clip(RoundedCornerShape(8.dp)).border(2.dp, Color.White, RoundedCornerShape(8.dp))
                                .clickable { m.go(Screen.Pages) })
                    }
                }
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier.size(78.dp).clip(CircleShape).background(Color.White).border(5.dp, Accent, CircleShape)
                        .clickable(enabled = !capturing && m.working == null) { takePicture() },
                )
                Spacer(Modifier.weight(1f))
                Box(Modifier.size(width = 96.dp, height = 64.dp), contentAlignment = Alignment.Center) {
                    if (!isCard && m.pages.isNotEmpty()) {
                        Row(
                            Modifier.clip(RoundedCornerShape(14.dp)).background(Accent).clickable { m.go(Screen.Pages) }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Filled.Check, null, tint = Color.White)
                            Spacer(Modifier.width(4.dp))
                            Text("${m.pages.size}", color = Color.White, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}
