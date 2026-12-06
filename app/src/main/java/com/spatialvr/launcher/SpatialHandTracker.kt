package com.spatialvr.launcher

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.hypot

class SpatialHandTracker(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val onHandsUpdated: (handsJson: String) -> Unit
) {
    private var handLandmarker: HandLandmarker? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private var isRunning = false

    private val smoothAlpha = 0.30f
    private val lastPos = mutableMapOf<String, FloatArray>()

    fun initialize(modelFile: File): Boolean {
        return try {
            handLandmarker?.close()
            handLandmarker = buildLandmarker(modelFile, Delegate.GPU)
                ?: buildLandmarker(modelFile, Delegate.CPU)
            handLandmarker != null
        } catch (_: Exception) {
            false
        }
    }

    private fun buildLandmarker(modelFile: File, delegate: Delegate): HandLandmarker? {
        return try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(modelFile.absolutePath)
                .setDelegate(delegate)
                .build()

            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumHands(2)
                .setMinHandDetectionConfidence(0.45f)
                .setMinHandPresenceConfidence(0.45f)
                .setMinTrackingConfidence(0.45f)
                .setResultListener { result, _ -> handleResult(result) }
                .setErrorListener { }
                .build()

            HandLandmarker.createFromOptions(context, options)
        } catch (_: Exception) {
            null
        }
    }

    fun start() {
        if (isRunning || handLandmarker == null) return
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            cameraProvider = future.get()
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()

            analysis.setAnalyzer(executor) { proxy -> processFrame(proxy) }

            try {
                cameraProvider?.unbindAll()
                cameraProvider?.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    analysis
                )
                isRunning = true
            } catch (_: Exception) {
                isRunning = false
            }
        }, ContextCompat.getMainExecutor(context))
    }

    fun stop() {
        isRunning = false
        try { cameraProvider?.unbindAll() } catch (_: Exception) {}
    }

    fun release() {
        stop()
        handLandmarker?.close()
        handLandmarker = null
        executor.shutdown()
    }

    private fun processFrame(imageProxy: ImageProxy) {
        try {
            val landmarker = handLandmarker ?: return
            val bitmap = Bitmap.createBitmap(
                imageProxy.width,
                imageProxy.height,
                Bitmap.Config.ARGB_8888
            )
            bitmap.copyPixelsFromBuffer(imageProxy.planes[0].buffer)

            val rotated = if (imageProxy.imageInfo.rotationDegrees != 0) {
                val matrix = Matrix().apply {
                    postRotate(imageProxy.imageInfo.rotationDegrees.toFloat())
                }
                Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, false)
            } else {
                bitmap
            }

            val mpImage = BitmapImageBuilder(rotated).build()
            landmarker.detectAsync(mpImage, SystemClock.uptimeMillis())
        } catch (_: Exception) {
        } finally {
            imageProxy.close()
        }
    }

    private fun handleResult(result: HandLandmarkerResult) {
        val arr = JSONArray()
        val landmarksList = result.landmarks()
        val handednessList = result.handednesses()

        for (i in landmarksList.indices) {
            val lm = landmarksList[i]
            if (lm.size < 10) continue

            val side = handednessList.getOrNull(i)?.firstOrNull()?.categoryName() ?: "Hand$i"
            val wrist = lm[0]
            val mcp = lm[9]
            val rawX = (wrist.x() + mcp.x()) * 0.5f
            val rawY = (wrist.y() + mcp.y()) * 0.5f
            val palmSize = hypot((mcp.x() - wrist.x()).toDouble(), (mcp.y() - wrist.y()).toDouble()).toFloat()
            val rawZ = (0.18f / palmSize.coerceAtLeast(0.04f)).coerceIn(0.25f, 1.5f)

            val pinchDist = if (lm.size > 8) {
                hypot((lm[4].x() - lm[8].x()).toDouble(), (lm[4].y() - lm[8].y()).toDouble()).toFloat()
            } else 1f
            val isPinch = pinchDist < 0.055f

            val prev = lastPos[side]
            val x = if (prev == null) rawX else prev[0] + smoothAlpha * (rawX - prev[0])
            val y = if (prev == null) rawY else prev[1] + smoothAlpha * (rawY - prev[1])
            val z = if (prev == null) rawZ else prev[2] + smoothAlpha * (rawZ - prev[2])
            lastPos[side] = floatArrayOf(x, y, z)

            arr.put(JSONObject().apply {
                put("side", side)
                put("x", x)
                put("y", y)
                put("z", z)
                put("pinch", isPinch)
            })
        }
        onHandsUpdated(arr.toString())
    }
}
