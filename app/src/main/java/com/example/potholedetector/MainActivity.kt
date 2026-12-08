package com.example.potholedetector

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.util.Size
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var detectionOverlay: DetectionOverlay
    private lateinit var statusText: TextView

    private lateinit var cameraExecutor: ExecutorService

    private lateinit var ortEnvironment: OrtEnvironment
    private lateinit var ortSession: OrtSession

    private val inputSize = 416
    private val planeSize = inputSize * inputSize
    private val confidenceThreshold = 0.40f

    // Pre-allocated buffers to avoid per-frame GC pauses
    private val pixelBuffer = IntArray(planeSize)
    private val floatBufferArray = FloatArray(3 * planeSize)
    private val inputBitmap = createBitmap(inputSize, inputSize)
    private val letterboxCanvas = Canvas(inputBitmap)
    private val letterboxPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val letterboxColor = Color.rgb(114, 114, 114)

    private var modelLoaded = false

    private val cameraPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) {
                startCamera()
            } else {
                statusText.text = getString(R.string.camera_permission_denied)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        detectionOverlay = findViewById(R.id.detectionOverlay)
        statusText = findViewById(R.id.statusText)

        cameraExecutor = Executors.newSingleThreadExecutor()

        loadModel()

        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            cameraPermissionLauncher.launch(
                Manifest.permission.CAMERA
            )
        }
    }

    private fun loadModel() {
        try {
            ortEnvironment = OrtEnvironment.getEnvironment()

            val sessionOptions = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            }

            val modelBytes = assets.open("pothole.onnx").use {
                it.readBytes()
            }

            ortSession = ortEnvironment.createSession(modelBytes, sessionOptions)

            modelLoaded = true
            statusText.text = getString(R.string.model_loaded)

        } catch (e: Throwable) {
            modelLoaded = false
            val errorDetail = "${e.javaClass.simpleName}: ${e.message ?: "Unknown error"}"
            android.util.Log.e("PotholeDetector", "Model load failed", e)
            statusText.text = errorDetail
        }
    }

    private fun startCamera() {
        if (!modelLoaded) {
            return
        }
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)

        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()

            // Fix: Property access syntax instead of setSurfaceProvider()
            val preview = Preview.Builder()
                .build()
                .also {
                    it.surfaceProvider = previewView.surfaceProvider
                }

            // Fix: ResolutionSelector instead of deprecated setTargetResolution()
            val resolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(640, 480),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .build()

            val imageAnalysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()

            imageAnalysis.setAnalyzer(cameraExecutor) { image ->
                try {
                    val bitmap = imageProxyToBitmap(image)
                    val rotatedBitmap = rotateBitmap(
                        bitmap,
                        image.imageInfo.rotationDegrees
                    )

                    val detections = runInference(rotatedBitmap)

                    detectionOverlay.post {
                        detectionOverlay.update(
                            detections,
                            rotatedBitmap.width,
                            rotatedBitmap.height
                        )
                    }

                    statusText.post {
                        statusText.text = getString(R.string.potholes_detected, detections.size)
                    }

                } catch (e: Exception) {
                    statusText.post {
                        statusText.text = getString(
                            R.string.detection_error,
                            e.message ?: "Unknown error"
                        )
                    }
                } finally {
                    image.close()
                }
            }

            try {
                cameraProvider.unbindAll()

                cameraProvider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageAnalysis
                )

                statusText.text = getString(R.string.camera_active)

            } catch (e: Exception) {
                statusText.text = getString(
                    R.string.camera_init_failed,
                    e.message ?: "Unknown error"
                )
            }

        }, ContextCompat.getMainExecutor(this))
    }

    private fun imageProxyToBitmap(image: ImageProxy): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        buffer.rewind()

        val rowWidth = plane.rowStride / plane.pixelStride
        val fullBitmap = createBitmap(rowWidth, image.height)
        fullBitmap.copyPixelsFromBuffer(buffer)

        return if (rowWidth != image.width) {
            Bitmap.createBitmap(fullBitmap, 0, 0, image.width, image.height)
        } else {
            fullBitmap
        }
    }

    private fun rotateBitmap(bitmap: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return bitmap

        val matrix = Matrix().apply {
            postRotate(degrees.toFloat())
        }

        return Bitmap.createBitmap(
            bitmap,
            0,
            0,
            bitmap.width,
            bitmap.height,
            matrix,
            true
        )
    }

    private fun runInference(bitmap: Bitmap): List<Detection> {
        val scale = min(
            inputSize.toFloat() / bitmap.width,
            inputSize.toFloat() / bitmap.height
        )

        val resizedWidth = (bitmap.width * scale).toInt()
        val resizedHeight = (bitmap.height * scale).toInt()

        // Fix: KTX Bitmap.scale() extension
        val resizedBitmap = bitmap.scale(resizedWidth, resizedHeight)

        letterboxCanvas.drawColor(letterboxColor)

        val left = (inputSize - resizedWidth) / 2
        val top = (inputSize - resizedHeight) / 2

        letterboxCanvas.drawBitmap(
            resizedBitmap,
            left.toFloat(),
            top.toFloat(),
            letterboxPaint
        )

        inputBitmap.getPixels(
            pixelBuffer,
            0,
            inputSize,
            0,
            0,
            inputSize,
            inputSize
        )

        // RGB planar input tensor
        for (i in pixelBuffer.indices) {
            val pixel = pixelBuffer[i]
            floatBufferArray[i] = ((pixel shr 16) and 0xff) / 255f
            floatBufferArray[planeSize + i] = ((pixel shr 8) and 0xff) / 255f
            floatBufferArray[2 * planeSize + i] = (pixel and 0xff) / 255f
        }

        val inputBuffer = FloatBuffer.wrap(floatBufferArray)
        val inputName = ortSession.inputNames.iterator().next()
        val tensorShape = longArrayOf(1, 3, inputSize.toLong(), inputSize.toLong())
        val detections = mutableListOf<Detection>()

        OnnxTensor.createTensor(
            ortEnvironment,
            inputBuffer,
            tensorShape
        ).use { inputTensor ->
            ortSession.run(mapOf(inputName to inputTensor)).use { result ->
                val output = result[0].value

                // Assumes output [1, N, 6]
                val rows = output as Array<*>
                val batch = rows[0] as Array<*>

                for (rowAny in batch) {
                    val row = rowAny as FloatArray
                    if (row.size < 6) continue

                    val confidence = row[4]
                    if (confidence < confidenceThreshold) continue

                    val classId = row[5].toInt()
                    if (classId != 0) continue

                    val x1 = (row[0] - left) / scale
                    val y1 = (row[1] - top) / scale
                    val x2 = (row[2] - left) / scale
                    val y2 = (row[3] - top) / scale

                    val box = RectF(
                        x1.coerceIn(0f, bitmap.width.toFloat()),
                        y1.coerceIn(0f, bitmap.height.toFloat()),
                        x2.coerceIn(0f, bitmap.width.toFloat()),
                        y2.coerceIn(0f, bitmap.height.toFloat())
                    )

                    if (box.width() > 1f && box.height() > 1f) {
                        detections.add(Detection(box, confidence))
                    }
                }
            }
        }

        return detections
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()

        if (::ortSession.isInitialized) {
            ortSession.close()
        }
        // Do not close ortEnvironment because it is a process-wide singleton
    }
}