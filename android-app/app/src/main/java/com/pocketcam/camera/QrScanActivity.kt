package com.pocketcam.camera

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.widget.Button
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class QrScanActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_QR_TEXT = "extra_qr_text"
    }

    private lateinit var textureView: TextureView
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val delivered = AtomicBoolean(false)
    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraBound = false

    private val qrReader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true
            )
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_qr_scan)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }

        textureView = findViewById(R.id.qrTextureView)
        findViewById<Button>(R.id.btnCancelQrScan).setOnClickListener {
            setResult(Activity.RESULT_CANCELED)
            finish()
        }

        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                startCamera()
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }

        if (textureView.isAvailable) {
            startCamera()
        }
    }

    private fun startCamera() {
        if (cameraBound) return
        cameraBound = true
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                cameraProvider = provider

                val previewRes = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(1280, 720),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()

                val preview = Preview.Builder()
                    .setResolutionSelector(previewRes)
                    .build()

                preview.setSurfaceProvider(ContextCompat.getMainExecutor(this)) { request ->
                    val st = textureView.surfaceTexture
                    if (st == null) {
                        request.willNotProvideSurface()
                        return@setSurfaceProvider
                    }
                    st.setDefaultBufferSize(request.resolution.width, request.resolution.height)
                    val surface = Surface(st)
                    request.provideSurface(surface, ContextCompat.getMainExecutor(this)) {
                        surface.release()
                    }
                }

                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(previewRes)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                analysis.setAnalyzer(analysisExecutor) { image ->
                    decodeQrFrame(image)
                }

                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                Log.e("PocketCamQR", "Failed starting QR scanner", e)
                setResult(Activity.RESULT_CANCELED)
                finish()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun decodeQrFrame(image: ImageProxy) {
        try {
            if (delivered.get()) return
            val yBytes = extractYPlane(image)
            val source = PlanarYUVLuminanceSource(
                yBytes,
                image.width,
                image.height,
                0,
                0,
                image.width,
                image.height,
                false
            )
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            val result = qrReader.decodeWithState(bitmap)
            val text = result?.text?.trim().orEmpty()
            if (text.isNotEmpty() && delivered.compareAndSet(false, true)) {
                runOnUiThread {
                    setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_QR_TEXT, text))
                    finish()
                }
            }
        } catch (_: Exception) {
        } finally {
            qrReader.reset()
            image.close()
        }
    }

    private fun extractYPlane(image: ImageProxy): ByteArray {
        val plane = image.planes[0]
        val width = image.width
        val height = image.height
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val buffer = plane.buffer
        val out = ByteArray(width * height)
        if (rowStride == width && pixelStride == 1) {
            buffer.get(out, 0, out.size)
            return out
        }
        val row = ByteArray(rowStride)
        var dstOffset = 0
        for (y in 0 until height) {
            val remaining = buffer.remaining()
            val toRead = minOf(rowStride, remaining)
            if (toRead <= 0) break
            buffer.get(row, 0, toRead)
            if (pixelStride == 1) {
                System.arraycopy(row, 0, out, dstOffset, minOf(width, toRead))
            } else {
                for (x in 0 until width) {
                    val idx = x * pixelStride
                    out[dstOffset + x] = if (idx < toRead) row[idx] else 0
                }
            }
            dstOffset += width
        }
        return out
    }

    override fun onDestroy() {
        try {
            cameraProvider?.unbindAll()
        } catch (_: Exception) {
        }
        analysisExecutor.shutdownNow()
        super.onDestroy()
    }
}
