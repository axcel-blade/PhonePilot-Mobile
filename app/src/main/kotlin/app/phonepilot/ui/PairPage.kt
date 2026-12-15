package app.phonepilot.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.phonepilot.PhonePilot
import app.phonepilot.net.PairingCode
import app.phonepilot.net.PhoneIdentity
import app.phonepilot.net.pair
import app.phonepilot.protocol.PhoneException
import app.phonepilot.service.ConnectionService
import app.phonepilot.tools.Access
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

@Composable
fun PairPage(onDone: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var camera by remember { mutableStateOf(Access.has(context, Manifest.permission.CAMERA)) }
    var pasting by remember { mutableStateOf(false) }
    var pasted by remember { mutableStateOf("") }
    var code by remember { mutableStateOf<PairingCode?>(null) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { camera = it }

    fun found(text: String) {
        if (code != null || busy) return
        code = PairingCode.parse(text)
        problem = if (code == null) "That is not a PhonePilot pairing code." else null
    }

    fun connect(target: PairingCode) {
        busy = true
        problem = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    // A new identity for every pairing, so an old PC can never be mixed up with this one.
                    PhoneIdentity.reset()
                    pair(context, target, Access.phoneName(context))
                }
                PhonePilot.savePc(target.pc)
                ConnectionService.start(context)
                onDone()
            } catch (error: CancellationException) {
                throw error
            } catch (error: PhoneException) {
                problem = listOfNotNull(error.message, error.hint).joinToString(" ")
            } catch (_: Exception) {
                problem = "Pairing did not work. Show a new code on the PC and try again."
            } finally {
                busy = false
                code = null
            }
        }
    }

    // The local network is needed right here, for pairing over Wi-Fi. USB works without it.
    val askNetwork = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        code?.let(::connect)
    }

    PageColumn("Pair with a PC") {
        Text("In PhonePilot on the PC, press Pair a phone. Then scan the code it shows.")
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        when {
            busy -> CircularProgressIndicator()
            pasting -> {
                OutlinedTextField(
                    pasted,
                    { pasted = it },
                    Modifier.fillMaxWidth(),
                    label = { Text("Pairing text") },
                    supportingText = { Text("Shown by \"pnpm core pair --text\". Only use text from your own PC.") },
                    maxLines = 4,
                )
                Button({ found(pasted.trim()) }, Modifier.fillMaxWidth()) { Text("Continue") }
            }
            camera -> QrScanner(::found)
            else -> Button({ askCamera.launch(Manifest.permission.CAMERA) }, Modifier.fillMaxWidth()) {
                Text("Use the camera")
            }
        }
        if (!busy) {
            TextButton({ pasting = !pasting }) { Text(if (pasting) "Scan instead" else "No camera? Paste the text") }
            OutlinedButton(onDone, Modifier.fillMaxWidth()) { Text("Cancel") }
        }
    }

    code?.takeIf { !busy }?.let { target ->
        AlertDialog(
            onDismissRequest = { code = null },
            title = { Text("Pair with ${target.pc.name}?") },
            text = {
                Text(
                    "This PC will be able to see and control this phone. Only continue if you started this yourself " +
                        "on your own PC.",
                )
            },
            confirmButton = {
                TextButton({
                    if (Access.localNetwork(context)) connect(target) else askNetwork.launch(Access.LOCAL_NETWORK)
                }) { Text("Pair") }
            },
            dismissButton = { TextButton({ code = null }) { Text("Cancel") } },
        )
    }
}

/** Shows the camera and reads QR codes on the phone itself. No image is stored or sent. */
@Composable
private fun QrScanner(onText: (String) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val view = remember {
        // The default mode draws outside its own area on top of other buttons.
        PreviewView(context).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE }
    }
    var failed by remember { mutableStateOf(false) }
    if (failed) Text("The camera could not be opened. You can paste the text instead.")
    AndroidView({ view }, Modifier.fillMaxWidth().aspectRatio(1f).clipToBounds())
    LaunchedEffect(owner) {
        val executor = Executors.newSingleThreadExecutor()
        val provider = try {
            ProcessCameraProvider.awaitInstance(context)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            failed = true
            return@LaunchedEffect
        }
        try {
            val preview = Preview.Builder().build().apply { surfaceProvider = view.surfaceProvider }
            val analysis = ImageAnalysis.Builder().build()
            analysis.setAnalyzer(executor) { image ->
                image.use(::readQr)?.let { text -> launch { onText(text) } }
            }
            provider.unbindAll()
            provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            awaitCancellation()
        } catch (_: IllegalArgumentException) {
            failed = true // this device has no back camera
        } finally {
            provider.unbindAll()
            executor.shutdown()
        }
    }
}

private fun readQr(image: ImageProxy): String? {
    // The first plane is brightness, which is all a QR code needs.
    val plane = image.planes[0]
    val bytes = ByteArray(plane.buffer.remaining()).also(plane.buffer::get)
    return decodeQr(bytes, plane.rowStride, image.width, image.height)
}

fun decodeQr(brightness: ByteArray, rowStride: Int, width: Int, height: Int): String? {
    // The last row may be shorter than the others, so leave it out if needed.
    val rows = minOf(height, brightness.size / rowStride)
    val source = PlanarYUVLuminanceSource(brightness, rowStride, rows, 0, 0, width, rows, false)
    val hints = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.TRY_HARDER to true,
    )
    // Codes in a dark terminal window are often light on dark, so also try the inverted picture.
    for (candidate in listOf(source, source.invert())) {
        try {
            return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(candidate)), hints).text
        } catch (_: NotFoundException) {
            continue
        } catch (_: ReaderException) {
            continue
        }
    }
    return null
}
