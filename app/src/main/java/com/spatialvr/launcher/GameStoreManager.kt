package com.spatialvr.launcher

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.WebResourceResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * Магазин веб-игр из GitHub-репозитория + локальный импорт ZIP (например gtagweb-main.zip)
 * + встроенный локальный сервер с автоопределением сжатия Unity WebGL (.unityweb / .br / .gz).
 */
class GameStoreManager(private val context: Context) {

    companion object {
        const val DEFAULT_STORE_REPO = "Lolgame52/SpatialVR-Store"
        const val VIRTUAL_HOST = "spatialvr.local"
    }

    private val storeRoot: File
        get() = File(context.filesDir, "store_games").apply { if (!exists()) mkdirs() }

    fun getStoreRepo(): String {
        return context.getSharedPreferences("spatial_store", Context.MODE_PRIVATE)
            .getString("repo", DEFAULT_STORE_REPO) ?: DEFAULT_STORE_REPO
    }

    fun setStoreRepo(repo: String) {
        context.getSharedPreferences("spatial_store", Context.MODE_PRIVATE)
            .edit().putString("repo", repo.trim().removePrefix("https://github.com/").trim('/')).apply()
    }

    suspend fun fetchCatalogJson(): String = withContext(Dispatchers.IO) {
        val repo = getStoreRepo()
        val url = "https://raw.githubusercontent.com/$repo/main/catalog.json"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12_000
            readTimeout = 15_000
            requestMethod = "GET"
        }
        if (conn.responseCode !in 200..299) {
            throw IllegalStateException("Каталог не найден ($repo, HTTP ${conn.responseCode})")
        }
        val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        // Обогащаем флагом installed
        val root = JSONObject(text)
        val games = root.optJSONArray("games") ?: JSONArray()
        for (i in 0 until games.length()) {
            val g = games.getJSONObject(i)
            val id = g.optString("id")
            g.put("installed", File(storeRoot, "$id/meta_local.json").exists())
        }
        root.toString()
    }

    fun getInstalledStoreGamesJson(): String {
        val arr = JSONArray()
        val dirs = storeRoot.listFiles() ?: return "[]"
        for (dir in dirs.sortedBy { it.name }) {
            if (!dir.isDirectory) continue
            val metaFile = File(dir, "meta_local.json")
            if (!metaFile.exists()) continue
            try {
                val obj = JSONObject(metaFile.readText(Charsets.UTF_8))
                val iconFile = File(dir, "icon.png")
                if (iconFile.exists()) {
                    val b64 = Base64.encodeToString(iconFile.readBytes(), Base64.NO_WRAP)
                    obj.put("icon", "data:image/png;base64,$b64")
                }
                obj.put("id", dir.name)
                obj.put("launchUrl", "https://$VIRTUAL_HOST/games/${dir.name}/${obj.optString("entry", "index.html")}")
                arr.put(obj)
            } catch (_: Exception) {}
        }
        return arr.toString()
    }

    suspend fun downloadAndInstallGame(
        gameJsonStr: String,
        onProgress: (percent: Int, stage: String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val g = JSONObject(gameJsonStr)
            val id = g.getString("id").replace(Regex("[^a-zA-Z0-9_-]"), "_")
            val title = g.optString("title", id)
            val downloadUrl = g.getString("downloadUrl")
            val iconUrl = g.optString("iconUrl", "")

            val targetDir = File(storeRoot, id)
            if (targetDir.exists()) targetDir.deleteRecursively()
            targetDir.mkdirs()

            onProgress(5, "Скачивание $title...")
            val tmpZip = File(context.cacheDir, "store_${id}.zip")
            if (tmpZip.exists()) tmpZip.delete()

            val conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = true
            }
            val totalBytes = conn.contentLengthLong
            conn.inputStream.use { input ->
                FileOutputStream(tmpZip).use { output ->
                    val buf = ByteArray(64 * 1024)
                    var got = 0L
                    var lastPct = 5
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        got += n
                        if (totalBytes > 0) {
                            val pct = (5 + (got * 65 / totalBytes)).toInt().coerceIn(5, 70)
                            if (pct != lastPct) { lastPct = pct; onProgress(pct, "Скачивание $title...") }
                        }
                    }
                }
            }

            // Иконка
            if (iconUrl.startsWith("http")) {
                try {
                    URL(iconUrl).openStream().use { inp ->
                        FileOutputStream(File(targetDir, "icon.png")).use { inp.copyTo(it) }
                    }
                } catch (_: Exception) {}
            }

            onProgress(75, "Распаковка игры...")
            unzipSmart(tmpZip, targetDir)
            tmpZip.delete()

            val entryPath = findIndexHtml(targetDir) ?: g.optString("entry", "index.html")
            val localMeta = JSONObject().apply {
                put("id", id)
                put("title", title)
                put("desc", g.optString("desc", "Веб-игра из магазина"))
                put("entry", entryPath)
                put("type", "store_web")
            }
            File(targetDir, "meta_local.json").writeText(localMeta.toString(), Charsets.UTF_8)
            onProgress(100, "Установлено!")
            Result.success(id)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Локальный импорт веб-игры (.zip) прямо из Download телефона (например gtagweb-main.zip)
     */
    suspend fun importLocalWebZip(
        uri: Uri,
        onProgress: (percent: Int, stage: String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val rawName = getFileName(uri) ?: "web_game.zip"
            val title = rawName.removeSuffix(".zip").replace("-main", "").replace("_", " ")
            val id = title.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "webgame" }

            onProgress(15, "Копирование $rawName...")
            val tmpZip = File(context.cacheDir, "import_${id}.zip")
            context.contentResolver.openInputStream(uri)?.use { inp ->
                FileOutputStream(tmpZip).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
            } ?: return@withContext Result.failure(IllegalStateException("Не удалось открыть ZIP"))

            val targetDir = File(storeRoot, id)
            if (targetDir.exists()) targetDir.deleteRecursively()
            targetDir.mkdirs()

            onProgress(55, "Распаковка $title...")
            unzipSmart(tmpZip, targetDir)
            tmpZip.delete()

            val entryPath = findIndexHtml(targetDir)
                ?: return@withContext Result.failure(IllegalStateException("Внутри ZIP не найден index.html"))

            val localMeta = JSONObject().apply {
                put("id", id)
                put("title", title)
                put("desc", "Импортированная WebGL/VR игра")
                put("entry", entryPath)
                put("type", "store_web")
            }
            File(targetDir, "meta_local.json").writeText(localMeta.toString(), Charsets.UTF_8)
            onProgress(100, "Игра добавлена в «Из магазина»!")
            Result.success(id)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun deleteStoreGame(id: String): Boolean {
        val dir = File(storeRoot, id)
        return if (dir.exists()) dir.deleteRecursively() else false
    }

    /**
     * Обслуживает локальные файлы игр по адресу https://spatialvr.local/games/<id>/...
     * Автоматически выставляет Content-Encoding (gzip / br) для Unity WebGL .unityweb!
     */
    fun interceptGameRequest(url: Uri): WebResourceResponse? {
        if (url.host != VIRTUAL_HOST) return null
        val path = url.path ?: return null
        if (!path.startsWith("/games/")) return null
        val rel = path.removePrefix("/games/").trimStart('/')
        val file = File(storeRoot, rel)
        if (!file.exists() || !file.isFile) return null

        val lower = file.name.lowercase()
        val headers = mutableMapOf(
            "Access-Control-Allow-Origin" to "*",
            "Cache-Control" to "no-cache"
        )

        // Автоопределение сжатия .unityweb / .gz / .br по магическим байтам
        if (lower.endsWith(".unityweb") || lower.endsWith(".gz") || lower.endsWith(".br")) {
            val magic = ByteArray(2)
            FileInputStream(file).use { it.read(magic) }
            val isGzip = (magic[0] == 0x1F.toByte() && magic[1] == 0x8B.toByte())
            if (isGzip || lower.endsWith(".gz")) {
                headers["Content-Encoding"] = "gzip"
            } else {
                headers["Content-Encoding"] = "br"
            }
        }

        val cleanName = lower.removeSuffix(".unityweb").removeSuffix(".gz").removeSuffix(".br")
        val mime = when {
            cleanName.endsWith(".html") || cleanName.endsWith(".htm") -> "text/html"
            cleanName.endsWith(".js") || cleanName.endsWith(".mjs") -> "application/javascript"
            cleanName.endsWith(".wasm") -> "application/wasm"
            cleanName.endsWith(".css") -> "text/css"
            cleanName.endsWith(".json") -> "application/json"
            cleanName.endsWith(".png") -> "image/png"
            cleanName.endsWith(".jpg") || cleanName.endsWith(".jpeg") -> "image/jpeg"
            cleanName.endsWith(".svg") -> "image/svg+xml"
            cleanName.endsWith(".mp3") -> "audio/mpeg"
            cleanName.endsWith(".ogg") -> "audio/ogg"
            cleanName.endsWith(".wav") -> "audio/wav"
            else -> "application/octet-stream"
        }

        return WebResourceResponse(
            mime,
            if (mime.startsWith("text/") || mime == "application/javascript" || mime == "application/json") "UTF-8" else null,
            200,
            "OK",
            headers,
            BufferedInputStream(FileInputStream(file), 64 * 1024)
        )
    }

    private fun unzipSmart(zipFile: File, destDir: File) {
        val buf = ByteArray(64 * 1024)
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile), 64 * 1024)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val outFile = File(destDir, entry.name)
                if (!outFile.canonicalPath.startsWith(destDir.canonicalPath)) {
                    entry = zis.nextEntry; continue
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        while (true) {
                            val n = zis.read(buf)
                            if (n <= 0) break
                            fos.write(buf, 0, n)
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun findIndexHtml(root: File): String? {
        if (File(root, "index.html").exists()) return "index.html"
        root.walkTopDown().maxDepth(3).forEach { f ->
            if (f.isFile && f.name.equals("index.html", ignoreCase = true)) {
                return f.relativeTo(root).path.replace('\\', '/')
            }
        }
        return null
    }

    private fun getFileName(uri: Uri): String? {
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) return c.getString(idx)
        }
        return uri.lastPathSegment
    }
}
