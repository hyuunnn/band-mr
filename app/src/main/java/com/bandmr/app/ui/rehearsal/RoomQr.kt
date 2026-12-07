package com.bandmr.app.ui.rehearsal

import android.graphics.Bitmap
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.bandmr.app.rehearsal.RoomInvitation
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import java.util.concurrent.Executors

@Composable
internal fun RoomQr(invitation: RoomInvitation) {
    val bitmap = remember(invitation) {
        val size = 480
        val matrix = QRCodeWriter().encode(invitation.encode(), BarcodeFormat.QR_CODE, size, size)
        val pixels = IntArray(size * size) { index ->
            if (matrix[index % size, index / size]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        }
        Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    Image(
        bitmap, contentDescription = "합주방 초대 QR",
        modifier = Modifier.widthIn(max = 264.dp).aspectRatio(1f),
    )
}

@Composable
internal fun RoomQrScanner(
    modifier: Modifier,
    onScan: (RoomInvitation) -> Unit,
    onInvalid: () -> Unit,
    onError: () -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val onInvitation = rememberUpdatedState(onScan)
    val onInvalidCode = rememberUpdatedState(onInvalid)
    val onCameraError = rememberUpdatedState(onError)
    val previewView = remember(context) {
        PreviewView(context).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE }
    }
    AndroidView(factory = { previewView }, modifier = modifier)

    DisposableEffect(previewView, owner) {
        val main = ContextCompat.getMainExecutor(context)
        val analyzer = Executors.newSingleThreadExecutor()
        val future = ProcessCameraProvider.getInstance(context)
        val reader = QRCodeReader()
        var disposed = false
        var accepted = false
        var invalidReported = false
        var luma = ByteArray(0)
        var provider: ProcessCameraProvider? = null
        val preview = Preview.Builder().build().apply { surfaceProvider = previewView.surfaceProvider }
        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        analysis.setAnalyzer(analyzer) { image ->
            try {
                if (accepted) return@setAnalyzer
                val size = image.width * image.height
                if (luma.size != size) luma = ByteArray(size)
                val code = reader.decodeQr(image, luma) ?: return@setAnalyzer
                val invitation = RoomInvitation.decode(code)
                if (invitation != null) {
                    accepted = true
                    main.execute { if (!disposed) onInvitation.value(invitation) }
                } else if (!invalidReported) {
                    invalidReported = true
                    main.execute { if (!disposed) onInvalidCode.value() }
                }
            } finally {
                image.close()
            }
        }
        future.addListener({
            if (!disposed) {
                try {
                    provider = future.get().also {
                        it.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                    }
                } catch (failure: Exception) {
                    Log.w("RehearsalRoom", "QR 카메라 시작 실패", failure)
                    onCameraError.value()
                }
            }
        }, main)
        onDispose {
            disposed = true
            analysis.clearAnalyzer()
            provider?.unbind(preview, analysis)
            analyzer.shutdown()
        }
    }
}

private fun QRCodeReader.decodeQr(image: ImageProxy, luma: ByteArray): String? {
    val plane = image.planes[0]
    val width = image.width
    val height = image.height
    val buffer = plane.buffer
    val start = buffer.position()
    for (row in 0 until height) {
        buffer.position(start + row * plane.rowStride)
        buffer.get(luma, row * width, width)
    }
    val source = PlanarYUVLuminanceSource(luma, width, height, 0, 0, width, height, false)
    return try {
        decode(BinaryBitmap(HybridBinarizer(source))).text
    } catch (_: ReaderException) {
        null
    }
}
