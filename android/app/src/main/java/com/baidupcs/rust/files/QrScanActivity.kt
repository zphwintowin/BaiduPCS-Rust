package com.baidupcs.rust.files

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.baidupcs.rust.ui.BaseActivity
import com.google.zxing.BarcodeFormat
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.BinaryBitmap
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Scans locally; a result is returned to the caller without executing its contents. */
class QrScanActivity : BaseActivity() {
    companion object { const val EXTRA_RESULT = "scan_result" }

    private val executor = Executors.newSingleThreadExecutor()
    private val completed = AtomicBoolean(false)
    private lateinit var preview: PreviewView
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else { toast("需要相机权限才能扫码"); finish() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preview = PreviewView(this)
        val root = FrameLayout(this)
        root.addView(preview, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(TextView(this).apply {
            text = "将二维码放入画面中  ·  点击关闭"
            textSize = 16f
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(14), dp(12), dp(14))
            setOnClickListener { finish() }
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        setContentView(root)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else permission.launch(Manifest.permission.CAMERA)
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            if (isFinishing || isDestroyed) return@addListener
            try {
                val provider = providerFuture.get()
                val cameraPreview = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
                val reader = MultiFormatReader().apply { setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE))) }
                val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                analysis.setAnalyzer(executor) { image ->
                    try {
                        val plane = image.planes[0]
                        val buffer = plane.buffer
                        val width = image.width
                        val height = image.height
                        val bytes = ByteArray(width * height)
                        val start = buffer.position()
                        for (y in 0 until height) {
                            val row = start + y * plane.rowStride
                            if (plane.pixelStride == 1) {
                                buffer.position(row)
                                buffer.get(bytes, y * width, width)
                            } else {
                                for (x in 0 until width) bytes[y * width + x] = buffer.get(row + x * plane.pixelStride)
                            }
                        }
                        val source = PlanarYUVLuminanceSource(bytes, width, height, 0, 0, width, height, false)
                        val value = reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
                        if (!value.isNullOrBlank() && completed.compareAndSet(false, true)) {
                            runOnUiThread { setResult(RESULT_OK, Intent().putExtra(EXTRA_RESULT, value)); finish() }
                        }
                    } catch (_: com.google.zxing.NotFoundException) {
                        // Keep scanning until a QR code is visible.
                    } catch (_: RuntimeException) {
                        // A malformed camera frame is skipped; the next frame can still be scanned.
                    } finally {
                        reader.reset()
                        image.close()
                    }
                }
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, cameraPreview, analysis)
            } catch (e: Exception) {
                toast("无法打开相机：${e.message?.take(100) ?: "未知错误"}")
                finish()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }
}
