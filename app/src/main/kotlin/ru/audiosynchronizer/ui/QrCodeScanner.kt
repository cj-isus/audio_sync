package ru.audiosynchronizer.ui

import androidx.activity.compose.BackHandler
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import ru.audiosynchronizer.ui.theme.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun QrCodeScannerScreen(onScanned: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val view = remember { PreviewView(context).also { it.implementationMode = PreviewView.ImplementationMode.COMPATIBLE } }
    val onResult by rememberUpdatedState(onScanned)
    var error by remember { mutableStateOf(false) }
    BackHandler { onDismiss() }
    DisposableEffect(owner, view) {
        val executor = Executors.newSingleThreadExecutor()
        val main = ContextCompat.getMainExecutor(context)
        val closed = AtomicBoolean()
        val done = AtomicBoolean()
        val future = ProcessCameraProvider.getInstance(context)
        val preview = Preview.Builder().build().apply { setSurfaceProvider(view.surfaceProvider) }
        val analyzer = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
        val reader = QRCodeReader()
        analyzer.setAnalyzer(executor) { frame ->
            try {
                if (!closed.get() && !done.get()) {
                    val y = frame.planes[0]
                    val buffer = y.buffer.duplicate()
                    val stride = y.rowStride
                    val raw = ByteArray(stride * frame.height)
                    buffer.get(raw, 0, minOf(raw.size, buffer.remaining()))
                    val source = PlanarYUVLuminanceSource(raw, stride, frame.height,
                        0, 0, frame.width, frame.height, false)
                    val value = reader.decode(BinaryBitmap(HybridBinarizer(source))).text
                    if (done.compareAndSet(false, true)) main.execute { if (!closed.get()) onResult(value) }
                }
            } catch (_: com.google.zxing.ReaderException) {
                // Incomplete or out-of-focus frame. Try the next image.
            } catch (_: RuntimeException) {
                main.execute { if (!closed.get()) error = true }
            } finally {
                reader.reset()
                frame.close()
            }
        }
        var provider: ProcessCameraProvider? = null
        future.addListener({
            if (!closed.get()) runCatching {
                val p = future.get()
                provider = p
                val camera = if (p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) CameraSelector.DEFAULT_BACK_CAMERA
                    else CameraSelector.DEFAULT_FRONT_CAMERA
                p.bindToLifecycle(owner, camera, preview, analyzer)
            }.onFailure { error = true }
        }, main)
        onDispose {
            closed.set(true)
            analyzer.clearAnalyzer()
            provider?.unbind(preview, analyzer)
            executor.shutdown()
        }
    }
    Page {
        TopBar("Сканирование", onDismiss)
        Heading("Наведите на QR-код", "Он находится на экране «Создать пару». Подключитесь к той же сети Wi-Fi.")
        if (error) Notice("Камера недоступна. Введите адрес с первого телефона.")
        else AndroidView(factory = { view }, modifier = Modifier.fillMaxWidth().aspectRatio(1f)
            .clip(RoundedCornerShape(26.dp)).background(Panel))
        Action("Ввести адрес вручную",filled=false,click=onDismiss)
    }
}
