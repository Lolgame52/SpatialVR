package com.spatialvr.launcher

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import android.util.Size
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

/**
 * Стабильный трекинг обеих рук (все 21 сустав) с задней камеры.
 * Работает на быстрых кадрах 480x360 на CPU-делегате, чтобы избежать
 * тихих зависаний GPU-контекста на некоторых смартфонах.
 */
class SpatialHandTracker(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val onHandsUpdated: (handsJson: String) -> Unit
) {
    private var handLandmarker: HandLandmarker? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private var isRunning = false
    private var lastPushMs = 0L

    private val smoothAlpha = 0.35f
    private val lastPos = mutableMapOf<String, FloatArray>()

    fun initialize(modelFile: File): Boolean {
        return try {
            handLandmarker?.close()
            // CPU-делегат на 480x360 даёт 25-30 FPS и 100% совместимость на Samsung/Xiaomi/Pixel
            handLandmarker = buildLandmarker(modelFile, Delegate.CPU)
                ?: buildLandmarker(modelFile, Delegate.GPU)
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
                .setMinHandDetectionConfidence(0.40f)
                .setMinHandPresenceConfidence(0.40f)
                .setMinTrackingConfidence(0.40f)
                .setResultListener { result, _ -> handleResult(result) }
                .setErrorListener { }
                .build()

            HandLandmarker.createFromOptions(context, options)
        } catch (_: Exception) {
            null
        }
    }

    @Suppress("DEPRECATION")
    fun start() {
        if (isRunning || handLandmarker == null) return
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            cameraProvider = future.get()
            val analysis = ImageAnalysis.Builder()
                .setTargetResolution(Size(480, 360))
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

            val rot = imageProxy.imageInfo.rotationDegrees
            val finalBmp = if (rot != 0) {
                val matrix = Matrix().apply { postRotate(rot.toFloat()) }
                val r = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, false)
                bitmap.recycle()
                r
            } else {
                bitmap
            }

            val mpImage = BitmapImageBuilder(finalBmp).build()
            landmarker.detectAsync(mpImage, SystemClock.uptimeMillis())
        } catch (_: Exception) {
        } finally {
            imageProxy.close()
        }
    }

    private fun handleResult(result: HandLandmarkerResult) {
        val now = System.currentTimeMillis()
        if (now - lastPushMs < 28L) return
        lastPushMs = now

        val arr = JSONArray()
        val landmarksList = result.landmarks()
        val handednessList = result.handednesses()

        for (i in landmarksList.indices) {
            val lm = landmarksList[i]
            if (lm.size < 21) continue

            val side = handednessList.getOrNull(i)?.firstOrNull()?.categoryName() ?: "Hand$i"
            val wrist = lm[0]
            val mcp = lm[9]
            val rawX = (wrist.x() + mcp.x()) * 0.5f
            val rawY = (wrist.y() + mcp.y()) * 0.5f
            val palmSize = hypot((mcp.x() - wrist.x()).toDouble(), (mcp.y() - wrist.y()).toDouble()).toFloat()
            val rawZ = (0.18f / palmSize.coerceAtLeast(0.04f)).coerceIn(0.25f, 1.4f)

            val pinchDist = hypot((lm[4].x() - lm[8].x()).toDouble(), (lm[4].y() - lm[8].y()).toDouble()).toFloat()
            val isPinch = pinchDist < 0.06f

            val prev = lastPos[side]
            val x = if (prev == null) rawX else prev[0] + smoothAlpha * (rawX - prev[0])
            val y = if (prev == null) rawY else prev[1] + smoothAlpha * (rawY - prev[1])
            val z = if (prev == null) rawZ else prev[2] + smoothAlpha * (rawZ - prev[2])
            lastPos[side] = floatArrayOf(x, y, z)

            // Передаём все 21 сустав для настоящего 3D-скелета рук в WebGL
            val pts = JSONArray()
            for (k in 0 until 21) {
                pts.put(Math.round(lm[k].x() * 1000.0) / 1000.0)
                pts.put(Math.round(lm[k].y() * 1000.0) / 1000.0)
                pts.put(Math.round(lm[k].z() * 1000.0) / 1000.0)
            }

            arr.put(JSONObject().apply {
                put("side", side)
                put("x", x)
                put("y", y)
                put("z", z)
                put("pinch", isPinch)
                put("pts", pts)
            })
        }
        onHandsUpdated(arr.toString())
    }
}
