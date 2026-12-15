package com.muchikmedia.mkpdfstudio.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AddAPhoto
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.RotateRight
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import com.muchikmedia.mkpdfstudio.ScanPage
import com.muchikmedia.mkpdfstudio.Screen
import com.muchikmedia.mkpdfstudio.core.Filter

/** Revisar las páginas escaneadas y guardar el PDF. */
@Composable
fun PagesScreen(m: AppModel) {
    var confirmExit by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(30)) { uris: List<Uri> ->
        m.addFromUris(uris, -1)
    }
    Column(Modifier.fillMaxSize().background(Bg)) {
        Row(
            Modifier.fillMaxWidth().background(Color.White).statusBarsPadding().padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { if (m.pages.isEmpty()) m.home() else confirmExit = true }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Volver")
            }
            Text("Páginas (${m.pages.size})", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
        }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Panel {
                    Text("Cómo se verán las páginas", style = MaterialTheme.typography.titleMedium)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(Filter.DOCUMENTO, Filter.ORIGINAL, Filter.AUTO, Filter.GRIS, Filter.BN).forEach { f ->
                            FilterChip(selected = m.pagesFilter == f, onClick = { m.setPagesFilter(f) },
                                label = { Text(f.label) })
                        }
                    }
                }
            }
            if (m.pages.isEmpty()) {
                item {
                    Text(
                        if (m.working != null) m.working!! else "Todavía no hay páginas. Toma una foto o elige fotos de la galería.",
                        color = Muted, modifier = Modifier.padding(8.dp),
                    )
                }
            }
            itemsIndexed(m.pages, key = { _, p -> p.id }) { i, p -> PageRow(m, p, i) }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    BigButton("Tomar foto", Icons.Filled.AddAPhoto, { m.go(Screen.Scanner()) }, Modifier.weight(1f), primary = false)
                    BigButton("Galería", Icons.Filled.PhotoLibrary, {
                        pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }, Modifier.weight(1f), primary = false)
                }
            }
        }
        Column(
            Modifier.fillMaxWidth().background(Color.White).navigationBarsPadding().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(
                value = m.docName, onValueChange = { m.docName = it },
                label = { Text("Nombre del PDF (opcional)") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            BigButton("Guardar PDF", Icons.Filled.PictureAsPdf, {
                m.savePages { f -> m.clearPages(); m.backStack.clear(); m.backStack.add(Screen.Home); m.screen = Screen.Saved(f.path) }
            }, Modifier.fillMaxWidth(), enabled = m.pages.isNotEmpty() && m.working == null)
        }
    }
    if (confirmExit) {
        AlertDialog(
            onDismissRequest = { confirmExit = false },
            title = { Text("¿Salir sin guardar?") },
            text = { Text("Se perderán las ${m.pages.size} páginas escaneadas.") },
            confirmButton = { TextButton(onClick = { confirmExit = false; m.clearPages(); m.home() }) { Text("Salir sin guardar") } },
            dismissButton = { TextButton(onClick = { confirmExit = false }) { Text("Seguir aquí") } },
        )
    }
}

@Composable
private fun PageRow(m: AppModel, p: ScanPage, index: Int) {
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(width = 96.dp, height = 128.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFFE8ECF3)),
                contentAlignment = Alignment.Center) {
                val t = p.thumb
                if (t != null) Image(t.asImageBitmap(), null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                if (p.busy) CircularProgressIndicator(Modifier.size(30.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("Página ${index + 1}", style = MaterialTheme.typography.titleMedium)
                if (p.conf < 0.45f) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Warning, null, tint = Danger, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Revisa los bordes", color = Danger, style = MaterialTheme.typography.bodySmall)
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row {
                    IconButton(onClick = { m.editPageCorners(p) }) { Icon(Icons.Filled.Crop, "Ajustar bordes", tint = Accent) }
                    IconButton(onClick = { m.rotatePage(p) }) { Icon(Icons.Filled.RotateRight, "Girar", tint = Accent) }
                    IconButton(onClick = { m.movePage(p, -1) }, enabled = index > 0) {
                        Icon(Icons.Filled.KeyboardArrowUp, "Subir")
                    }
                    IconButton(onClick = { m.movePage(p, 1) }, enabled = index < m.pages.size - 1) {
                        Icon(Icons.Filled.KeyboardArrowDown, "Bajar")
                    }
                    IconButton(onClick = { m.removePage(p) }) { Icon(Icons.Filled.Delete, "Quitar", tint = Danger) }
                }
            }
        }
    }
}
