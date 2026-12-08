package app.e2ee.chat.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Camera QR scanner on CameraX + ZXing core, so it works without Google Play
 * services.
 */
@Composable
fun ScanScreen(onResult: (String) -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    var denied by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { ok ->
        granted = ok
        denied = !ok
    }

    LaunchedEffect(Unit) {
        if (!granted) permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (granted) {
            CameraPreview(onResult)
        } else {
            Column(
                Modifier.fillMaxSize().padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    if (denied) "需要相机权限才能扫描二维码" else "正在请求相机权限…",
                    color = Color.White,
                    fontSize = 15.sp,
                    textAlign = TextAlign.Center,
                )
                if (denied) {
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                        Text("重新授权")
                    }
                }
            }
        }

        Column(
            Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier
                    .size(240.dp)
                    .border(2.dp, Color(0xCC4ADE80), RoundedCornerShape(16.dp)),
            )
            Spacer(Modifier.height(20.dp))
            Text(
                "对准对方的二维码",
                color = Color.White,
                fontSize = 14.sp,
                modifier = Modifier
                    .background(Color(0x99000000), RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }

        TextButton(
            onClick = onCancel,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 32.dp).fillMaxWidth(),
        ) {
            Text("取消", color = Color.White)
        }
    }
}

@Composable
private fun CameraPreview(onResult: (String) -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    val stopped = remember { AtomicBoolean(false) }
    val reader = remember {
        MultiFormatReader().apply {
            setHints(
                mapOf(
                    DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                    DecodeHintType.TRY_HARDER to true,
                ),
            )
        }
    }
    val previewView = remember {
        PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
    }

    DisposableEffect(Unit) {
        onDispose {
            stopped.set(true)
            runCatching { ProcessCameraProvider.getInstance(context).get().unbindAll() }
            executor.shutdown()
        }
    }

    AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())

    LaunchedEffect(Unit) {
        val provider = withContext(Dispatchers.IO) {
            runCatching { ProcessCameraProvider.getInstance(context).get() }.getOrNull()
        } ?: return@LaunchedEffect

        val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()

        var lastAttempt = 0L
        analysis.setAnalyzer(executor) { image ->
            try {
                if (stopped.get()) return@setAnalyzer
                val now = System.currentTimeMillis()
                if (now - lastAttempt < 250) return@setAnalyzer
                lastAttempt = now

                val text = decode(image, reader) ?: return@setAnalyzer
                if (stopped.compareAndSet(false, true)) {
                    previewView.post { onResult(text) }
                }
            } catch (t: Throwable) {
                // A frame that fails to decode is normal; just drop it.
            } finally {
                image.close()
            }
        }

        runCatching {
            provider.unbindAll()
            provider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                preview,
                analysis,
            )
        }
    }
}

private fun decode(image: ImageProxy, reader: MultiFormatReader): String? {
    val plane = image.planes[0]
    var width = image.width
    var height = image.height
    var luminance = readLuminance(plane, width, height) ?: return null

    // ZXing's rotate helpers assume a full YUV420 buffer, so rotate the
    // luminance plane ourselves before wrapping it.
    when ((image.imageInfo.rotationDegrees % 360 + 360) % 360) {
        90 -> {
            luminance = rotate90(luminance, width, height)
            val w = width; width = height; height = w
        }
        180 -> {
            luminance = rotate90(rotate90(luminance, width, height), height, width)
        }
        270 -> {
            val rotated = rotate90(luminance, width, height)
            val w = width; width = height; height = w
            luminance = rotate90(rotate90(rotated, width, height), height, width)
        }
    }

    val source = PlanarYUVLuminanceSource(luminance, width, height, 0, 0, width, height, false)
    return runCatching {
        reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
    }.getOrNull().also { reader.reset() }
}

/** Copies the Y plane, tolerating row padding from the camera. */
private fun readLuminance(plane: ImageProxy.PlaneProxy, width: Int, height: Int): ByteArray? {
    val buffer = plane.buffer
    val rowStride = plane.rowStride
    val pixelStride = plane.pixelStride
    val out = ByteArray(width * height)

    if (pixelStride == 1 && rowStride == width) {
        val remaining = buffer.remaining()
        if (remaining < width * height) return null
        buffer.get(out)
        return out
    }

    val row = ByteArray(rowStride)
    for (y in 0 until height) {
        val toRead = minOf(rowStride, buffer.remaining())
        if (toRead <= 0) return null
        buffer.get(row, 0, toRead)
        val base = y * width
        for (x in 0 until width) {
            val index = x * pixelStride
            if (index < toRead) out[base + x] = row[index]
        }
    }
    return out
}

private fun rotate90(data: ByteArray, width: Int, height: Int): ByteArray {
    val out = ByteArray(width * height)
    for (y in 0 until height) {
        val rowOffset = y * width
        for (x in 0 until width) {
            out[x * height + (height - 1 - y)] = data[rowOffset + x]
        }
    }
    return out
}
