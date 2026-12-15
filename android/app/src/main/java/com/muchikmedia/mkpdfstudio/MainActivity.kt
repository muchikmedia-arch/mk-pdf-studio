package com.muchikmedia.mkpdfstudio

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.muchikmedia.mkpdfstudio.ui.CropScreen
import com.muchikmedia.mkpdfstudio.ui.DniScreen
import com.muchikmedia.mkpdfstudio.ui.DocsScreen
import com.muchikmedia.mkpdfstudio.ui.HomeScreen
import com.muchikmedia.mkpdfstudio.ui.MKTheme
import com.muchikmedia.mkpdfstudio.ui.PagesScreen
import com.muchikmedia.mkpdfstudio.ui.SavedScreen
import com.muchikmedia.mkpdfstudio.ui.ScannerScreen
import org.opencv.android.OpenCVLoader

class MainActivity : ComponentActivity() {
    private val model: AppModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val cvOk = OpenCVLoader.initLocal()
        if (savedInstanceState == null) {
            model.checkUpdate()
            handleShare(intent)
        }
        setContent {
            MKTheme {
                Box(Modifier.fillMaxSize().background(Color.White)) {
                    when (val s = model.screen) {
                        is Screen.Home -> HomeScreen(model)
                        is Screen.Scanner -> ScannerScreen(model, s.dniSlot)
                        is Screen.Crop -> CropScreen(model)
                        is Screen.Pages -> PagesScreen(model)
                        is Screen.Dni -> DniScreen(model)
                        is Screen.Docs -> DocsScreen(model)
                        is Screen.Saved -> SavedScreen(model, s.path)
                    }
                    BackHandler(enabled = model.screen !is Screen.Home) {
                        val cr = model.crop
                        if (model.screen is Screen.Crop && cr != null) { cr.onCancel(); model.crop = null }
                        if (!model.back()) model.home()
                    }
                    // trabajando…
                    model.working?.let { w ->
                        if (model.screen !is Screen.Scanner) {
                            Card(
                                modifier = Modifier.align(Alignment.Center),
                                shape = RoundedCornerShape(18.dp),
                                colors = CardDefaults.cardColors(containerColor = Color.White),
                                elevation = CardDefaults.cardElevation(defaultElevation = 6.dp),
                            ) {
                                Column(Modifier.padding(26.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    CircularProgressIndicator()
                                    Text(w, modifier = Modifier.padding(top = 14.dp))
                                }
                            }
                        }
                    }
                    // avisos
                    model.message?.let { msg ->
                        AlertDialog(
                            onDismissRequest = { model.message = null },
                            confirmButton = { TextButton(onClick = { model.message = null }) { Text("Entendido") } },
                            text = { Text(msg) },
                        )
                    }
                    if (!cvOk) {
                        LaunchedEffect(Unit) { model.message = "No se pudo iniciar el motor de imágenes (OpenCV)." }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    /** Fotos compartidas desde WhatsApp, la galería, etc. */
    private fun handleShare(intent: Intent?) {
        if (intent == null) return
        val uris = ArrayList<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> streamExtra(intent)?.let { uris.add(it) }
            Intent.ACTION_SEND_MULTIPLE -> streamListExtra(intent)?.let { uris.addAll(it) }
        }
        if (uris.isNotEmpty()) {
            model.home()
            model.incoming = uris
        }
    }

    @Suppress("DEPRECATION")
    private fun streamExtra(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableExtra(Intent.EXTRA_STREAM)

    @Suppress("DEPRECATION")
    private fun streamListExtra(intent: Intent): List<Uri>? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
}
