package com.spatialvr.launcher

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

class EnvSetupManager(private val context: Context) {

    companion object {
        private const val MODEL_URL =
            "https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/latest/hand_landmarker.task"
        private const val LOCAL_DIR = "spatial"
        private const val LOCAL_FILE = "env_spatial_v1.bin"
    }

    fun getModelFile(): File {
        val dir = File(context.filesDir, LOCAL_DIR)
        if (!dir.exists()) dir.mkdirs()
        return File(dir, LOCAL_FILE)
    }

    fun isReady(): Boolean {
        val f = getModelFile()
        return f.exists() && f.length() > 1_000_000L
    }

    suspend fun prepareEnvironment(
        onProgress: (percent: Int, stageText: String) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            val target = getModelFile()
            if (isReady()) {
                onProgress(65, "Калибровка датчиков и оптики...")
                onProgress(100, "Окружение готово")
                return@withContext Result.success(target)
            }

            onProgress(5, "Подготовка пространственных данных...")
            val tmpFile = File(target.parentFile, "$LOCAL_FILE.part")
            val conn = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                requestMethod = "GET"
            }

            val totalBytes = conn.contentLengthLong
            conn.inputStream.use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var downloaded = 0L
                    var lastReported = 5
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (totalBytes > 0) {
                            val pct = (5 + (downloaded * 85 / totalBytes)).toInt().coerceIn(5, 90)
                            if (pct != lastReported) {
                                lastReported = pct
                                onProgress(pct, "Настройка окружения...")
                            }
                        }
                    }
                }
            }

            if (target.exists()) target.delete()
            tmpFile.renameTo(target)
            onProgress(95, "Калибровка датчиков и оптики...")
            Result.success(target)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
