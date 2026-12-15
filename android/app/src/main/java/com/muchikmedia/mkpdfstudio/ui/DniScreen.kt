package com.muchikmedia.mkpdfstudio.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.RotateRight
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.muchikmedia.mkpdfstudio.AppModel
import com.muchikmedia.mkpdfstudio.Screen
import com.muchikmedia.mkpdfstudio.core.A4
import com.muchikmedia.mkpdfstudio.core.DocDetect
import com.muchikmedia.mkpdfstudio.core.Filter
import java.util.Locale

private val SIDE_NAMES = listOf("Adelante", "Atrás")
private val SIZES = listOf(1.0 to "Real", 1.25 to "125 %", 1.5 to "150 %", 2.0 to "200 %")

/** DNI (o carné) en una hoja A4. */
@Composable
fun DniScreen(m: AppModel) {
    var pickFor by remember { mutableIntStateOf(0) }
    val pickOne = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri != null) m.addFromUris(listOf(uri), pickFor)
    }
    val pickTwo = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(2)) { uris: List<Uri> ->
        if (uris.isNotEmpty()) m.addFromUris(uris.take(2), 0)
    }
    val hasCards = m.dni.any { it != null }

    Column(Modifier.fillMaxSize().background(Bg)) {
        Row(
            Modifier.fillMaxWidth().background(Color.White).statusBarsPadding().padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { m.home() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Volver") }
            Text("DNI en una hoja A4", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            if (hasCards) TextButton(onClick = { m.clearDni() }) { Text("Empezar de nuevo") }
        }
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "Las fotos pueden venir sobre una mesa, tela o cuaderno, chuecas u oscuras: se recorta la tarjeta, " +
                    "se endereza, se aclara y las dos caras quedan en una hoja A4 a su tamaño real.",
                color = Muted, style = MaterialTheme.typography.bodyMedium,
            )
            if (!hasCards) {
                BigButton("Elegir las 2 fotos de la galería", Icons.Filled.PhotoLibrary, {
                    pickTwo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }, Modifier.fillMaxWidth())
            }
            StepTitle(1, "Las dos caras")
            for (i in 0..1) {
                CardSlot(m, i,
                    onCamera = { m.go(Screen.Scanner(dniSlot = i)) },
                    onGallery = { pickFor = i; pickOne.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) })
            }
            if (hasCards) {
                StepTitle(2, "Aclarar y tamaño")
                Panel {
                    Text("Imagen", style = MaterialTheme.typography.titleMedium)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(Filter.AUTO to "Aclarar (recomendado)", Filter.ORIGINAL to "Sin cambios",
                            Filter.GRIS to "Gris", Filter.BN to "Blanco y negro").forEach { (f, t) ->
                            FilterChip(selected = m.dniFilter == f, onClick = { m.dniFilter = f; m.dniOptionsChanged() },
                                label = { Text(t) })
                        }
                    }
                    Text("Brillo", style = MaterialTheme.typography.bodyMedium)
                    Slider(value = m.dniBrightness.toFloat(), onValueChange = { m.dniBrightness = it.toInt() },
                        onValueChangeFinished = { m.dniOptionsChanged() }, valueRange = -50f..50f)
                    Text("Contraste", style = MaterialTheme.typography.bodyMedium)
                    Slider(value = m.dniContrast.toFloat(), onValueChange = { m.dniContrast = it.toInt() },
                        onValueChangeFinished = { m.dniOptionsChanged() }, valueRange = -50f..50f)
                    Text("Tamaño en la hoja", style = MaterialTheme.typography.titleMedium)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SIZES.forEach { (v, t) ->
                            FilterChip(selected = m.dniScale == v, onClick = { m.dniScale = v; m.refreshDniPreview() },
                                label = { Text(t) })
                        }
                    }
                    val w = DocDetect.CARD_W_MM * m.dniScale / 10
                    val h = DocDetect.CARD_H_MM * m.dniScale / 10
                    Text(String.format(Locale("es", "PE"), "Cada cara medirá %.1f × %.1f cm", w, h),
                        color = Muted, style = MaterialTheme.typography.bodySmall)
                    Text("Ubicación", style = MaterialTheme.typography.titleMedium)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        A4.Placement.entries.forEach { p ->
                            FilterChip(selected = m.dniPlacement == p, onClick = { m.dniPlacement = p; m.refreshDniPreview() },
                                label = { Text(p.label) })
                        }
                    }
                    if (m.dniPlacement == A4.Placement.LADO && !A4.fitsSideBySide(m.dniScale)) {
                        Text("A este tamaño no entran lado a lado: irán una debajo de otra.", color = Muted,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Contorno fino (guía para recortar)", modifier = Modifier.weight(1f))
                        Switch(checked = m.dniBorder, onCheckedChange = { m.dniBorder = it; m.refreshDniPreview() })
                    }
                }
                StepTitle(3, "Así quedará la hoja")
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    val prev = m.dniPreview
                    Box(
                        Modifier.fillMaxWidth(0.82f).aspectRatio(210f / 297f).background(Color.White)
                            .border(1.dp, Color(0xFFCBD5E6)),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (prev != null) Image(prev.asImageBitmap(), "Vista previa de la hoja A4",
                            contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                        else CircularProgressIndicator()
                    }
                }
            }
        }
        if (hasCards) {
            Column(Modifier.fillMaxWidth().background(Color.White).navigationBarsPadding().padding(14.dp)) {
                BigButton("Guardar PDF", Icons.Filled.PictureAsPdf, {
                    m.saveDni { f -> m.backStack.clear(); m.backStack.add(Screen.Home); m.screen = Screen.Saved(f.path) }
                }, Modifier.fillMaxWidth(), enabled = m.working == null)
            }
        }
    }
}

@Composable
private fun CardSlot(m: AppModel, i: Int, onCamera: () -> Unit, onGallery: () -> Unit) {
    val card = m.dni[i]
    Panel {
        Text("${SIDE_NAMES[i]} (lado ${i + 1})", style = MaterialTheme.typography.titleMedium)
        if (card == null) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                BigButton("Cámara", Icons.Filled.CameraAlt, onCamera, Modifier.weight(1f), primary = false)
                BigButton("Galería", Icons.Filled.PhotoLibrary, onGallery, Modifier.weight(1f), primary = false)
            }
        } else {
            Box(
                Modifier.fillMaxWidth().aspectRatio(DocDetect.CARD_RATIO.toFloat()).clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFFE8ECF3)),
                contentAlignment = Alignment.Center,
            ) {
                val b = card.shown
                if (b != null) Image(b.asImageBitmap(), null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                if (card.busy) CircularProgressIndicator()
            }
            if (card.conf < 0.45f) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Warning, null, tint = Danger, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("No se encontraron bien los bordes: toca «Bordes» y marca las esquinas.", color = Danger,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                BigButton("Bordes", Icons.Filled.Crop, { m.editDniCorners(i) }, Modifier.weight(1f), primary = false)
                BigButton("Girar", Icons.Filled.RotateRight, { m.rotateDni(i) }, Modifier.weight(1f), primary = false)
                IconButton(onClick = { m.removeDni(i) }) { Icon(Icons.Filled.Delete, "Quitar", tint = Danger) }
            }
        }
    }
}
