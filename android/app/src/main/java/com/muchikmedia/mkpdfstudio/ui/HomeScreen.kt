package com.muchikmedia.mkpdfstudio.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Badge
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.muchikmedia.mkpdfstudio.AppModel
import com.muchikmedia.mkpdfstudio.BuildConfig
import com.muchikmedia.mkpdfstudio.R
import com.muchikmedia.mkpdfstudio.Screen

@Composable
fun HomeScreen(m: AppModel) {
    val ctx = LocalContext.current
    val pickPhotos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(30)) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            m.addFromUris(uris, -1)
            m.go(Screen.Pages)
        }
    }
    Column(
        Modifier.fillMaxSize().background(Bg).statusBarsPadding().navigationBarsPadding()
            .verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.drawable.logo), null, modifier = Modifier.size(52.dp).clip(RoundedCornerShape(12.dp)))
            Spacer(Modifier.width(12.dp))
            Column {
                Text("MK PDF Studio", style = MaterialTheme.typography.headlineSmall)
                Text("Escáner y documentos, sin anuncios", style = MaterialTheme.typography.bodyMedium, color = Muted)
            }
        }
        m.update?.let { u ->
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFFE7F6EC)),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
                onClick = { if (u.url.isNotBlank()) ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u.url))) },
            ) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.SystemUpdate, null, tint = Ok)
                    Spacer(Modifier.width(10.dp))
                    Text("Hay una versión nueva (${u.versionName}). Toca aquí para descargarla.", color = Ok)
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        ToolTile("Escanear documentos", "Con la cámara: encuentra los bordes de la hoja y arma un PDF con todas las páginas.",
            Icons.Filled.DocumentScanner) { m.go(Screen.Scanner()) }
        ToolTile("DNI en una hoja A4", "Fotos del DNI (aunque vengan chuecas u oscuras) en una hoja A4 a tamaño real.",
            Icons.Filled.Badge) { m.go(Screen.Dni) }
        ToolTile("Fotos a PDF", "Elige fotos de la galería o de WhatsApp y conviértelas en un PDF limpio.",
            Icons.Filled.PhotoLibrary) {
            pickPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        ToolTile("Mis documentos", "Los PDF que hiciste: abrir, compartir por WhatsApp, imprimir o borrar.",
            Icons.Filled.FolderOpen) { m.go(Screen.Docs) }
        Spacer(Modifier.height(10.dp))
        Text(
            "Todo se procesa en tu celular, sin internet.\nDesarrollado por Muchik Media | Apps · Trujillo - Perú\nVersión ${BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.bodySmall, color = Muted, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    if (m.incoming.isNotEmpty()) {
        val n = m.incoming.size
        AlertDialog(
            onDismissRequest = { m.incoming = emptyList() },
            title = { Text(if (n == 1) "Recibiste una foto" else "Recibiste $n fotos") },
            text = { Text("¿Qué quieres hacer con ${if (n == 1) "ella" else "ellas"}?") },
            confirmButton = {
                TextButton(onClick = {
                    val u = m.incoming; m.incoming = emptyList()
                    m.clearDni(); m.addFromUris(u.take(2), 0); m.go(Screen.Dni)
                }) { Text("DNI en hoja A4") }
            },
            dismissButton = {
                TextButton(onClick = {
                    val u = m.incoming; m.incoming = emptyList()
                    m.addFromUris(u, -1); m.go(Screen.Pages)
                }) { Text("Hacer un PDF") }
            },
        )
    }
}
