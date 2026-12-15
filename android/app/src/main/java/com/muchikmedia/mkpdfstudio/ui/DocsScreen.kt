package com.muchikmedia.mkpdfstudio.ui

import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.muchikmedia.mkpdfstudio.AppModel
import com.muchikmedia.mkpdfstudio.core.Storage
import java.io.File
import java.util.Date

/** Lista de los PDF hechos con la app. */
@Composable
fun DocsScreen(m: AppModel) {
    val ctx = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    val files = remember(version) { Storage.listDocs(ctx) }
    var toDelete by remember { mutableStateOf<File?>(null) }

    Column(Modifier.fillMaxSize().background(Bg)) {
        Row(
            Modifier.fillMaxWidth().background(Color.White).statusBarsPadding().padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { m.home() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Volver") }
            Text("Mis documentos", style = MaterialTheme.typography.titleLarge)
        }
        if (files.isEmpty()) {
            Text("Todavía no hay documentos. Los PDF que hagas aparecerán aquí y también en la carpeta " +
                "«Descargas/MK PDF Studio» del celular.", color = Muted, modifier = Modifier.padding(20.dp))
        }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().navigationBarsPadding(),
            contentPadding = PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(files, key = { it.path }) { f ->
                Panel {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xFFFDECEC)),
                            contentAlignment = Alignment.Center) {
                            Icon(Icons.Filled.PictureAsPdf, null, tint = Danger)
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(f.nameWithoutExtension, style = MaterialTheme.typography.titleMedium, maxLines = 2,
                                overflow = TextOverflow.Ellipsis)
                            Text(DateFormat.format("dd/MM/yyyy HH:mm", Date(f.lastModified())).toString() + " · " +
                                Formatter.formatShortFileSize(ctx, f.length()), color = Muted,
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        TextButton(onClick = { if (!Storage.open(ctx, f)) m.message = "No hay una app para ver PDF en el celular." }) {
                            Icon(Icons.AutoMirrored.Filled.OpenInNew, null); Spacer(Modifier.width(4.dp)); Text("Abrir")
                        }
                        TextButton(onClick = { Storage.share(ctx, f) }) {
                            Icon(Icons.Filled.Share, null); Spacer(Modifier.width(4.dp)); Text("Compartir")
                        }
                        TextButton(onClick = { Storage.print(ctx, f) }) {
                            Icon(Icons.Filled.Print, null); Spacer(Modifier.width(4.dp)); Text("Imprimir")
                        }
                        IconButton(onClick = { toDelete = f }) { Icon(Icons.Filled.Delete, "Borrar", tint = Danger) }
                    }
                }
            }
        }
    }
    toDelete?.let { f ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("¿Borrar este documento?") },
            text = { Text("«${f.nameWithoutExtension}» se borrará de la app. Si lo copiaste a Descargas, esa copia se mantiene.") },
            confirmButton = { TextButton(onClick = { f.delete(); toDelete = null; version++ }) { Text("Borrar", color = Danger) } },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancelar") } },
        )
    }
}

/** Pantalla final después de guardar: abrir, compartir por WhatsApp o imprimir. */
@Composable
fun SavedScreen(m: AppModel, path: String) {
    val ctx = LocalContext.current
    val f = File(path)
    Column(
        Modifier.fillMaxSize().background(Bg).statusBarsPadding().navigationBarsPadding()
            .verticalScroll(rememberScrollState()).padding(22.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(30.dp))
        Icon(Icons.Filled.CheckCircle, null, tint = Ok, modifier = Modifier.size(84.dp))
        Text("¡Listo!", style = MaterialTheme.typography.headlineSmall)
        Text("Se guardó «${f.nameWithoutExtension}» en Mis documentos y en la carpeta Descargas/MK PDF Studio.",
            color = Muted, style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(6.dp))
        BigButton("Compartir (WhatsApp, correo…)", Icons.Filled.Share, { Storage.share(ctx, f) }, Modifier.fillMaxWidth())
        BigButton("Abrir el PDF", Icons.AutoMirrored.Filled.OpenInNew, {
            if (!Storage.open(ctx, f)) m.message = "No hay una app para ver PDF en el celular."
        }, Modifier.fillMaxWidth(), primary = false)
        BigButton("Imprimir", Icons.Filled.Print, { Storage.print(ctx, f) }, Modifier.fillMaxWidth(), primary = false)
        BigButton("Volver al inicio", Icons.Filled.Home, { m.home() }, Modifier.fillMaxWidth(), primary = false)
    }
}
