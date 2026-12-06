package com.spatialvr.launcher

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import com.android.apksig.ApkSigner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Встроенный патчер Quest/OpenXR APK прямо на смартфоне:
 * 1) Копирует выбранный APK во внутренний кэш и анализирует его библиотеки.
 * 2) Подменяет lib/arm64-v8a/libopenxr_loader.so на официальный Khronos OpenXR Loader
 *    (который подключается к установленному Monado OpenXR Runtime).
 * 3) Выравнивает все .so по 4096 байт и resources.arsc по 4 байта (требование Android 11+).
 * 4) Переподписывает APK (v1 + v2 + v3) через Google apksig и запускает установку.
 */
class ApkPatcherManager(private val context: Context) {

    private val workDir: File
        get() = File(context.cacheDir, "patched").apply { if (!exists()) mkdirs() }

    private var lastSourceFile: File? = null
    private var lastPatchedFile: File? = null

    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var count: Long = 0L
        override fun write(b: Int) {
            out.write(b)
            count++
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            count += len
        }
    }

    suspend fun inspectApkUri(uri: Uri): JSONObject = withContext(Dispatchers.IO) {
        val displayName = getFileName(uri) ?: "game.apk"
        val srcFile = File(workDir, "input_source.apk")
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(srcFile).use { output -> input.copyTo(output) }
        } ?: throw IllegalStateException("Не удалось прочитать APK файл")

        lastSourceFile = srcFile
        lastPatchedFile = null

        var hasOpenXrLoader = false
        var hasOvrPlugin = false
        var hasVrApi = false
        var hasArm64 = false

        ZipFile(srcFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val name = entries.nextElement().name
                if (name == "lib/arm64-v8a/libopenxr_loader.so") hasOpenXrLoader = true
                if (name.contains("libOVRPlugin.so")) hasOvrPlugin = true
                if (name.contains("libvrapi.so")) hasVrApi = true
                if (name.startsWith("lib/arm64-v8a/")) hasArm64 = true
            }
        }

        val khronosReady = try { context.assets.open("patch/libopenxr_loader.so").use { it.available() > 0 } } catch (_: Exception) { false }

        JSONObject().apply {
            put("name", displayName)
            put("sizeMb", String.format("%.1f", srcFile.length() / (1024.0 * 1024.0)))
            put("hasOpenXrLoader", hasOpenXrLoader)
            put("hasOvrPlugin", hasOvrPlugin)
            put("hasVrApi", hasVrApi)
            put("hasArm64", hasArm64)
            put("khronosReady", khronosReady)
        }
    }

    suspend fun patchLastApk(
        onProgress: (percent: Int, stage: String) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            val src = lastSourceFile ?: return@withContext Result.failure(IllegalStateException("APK не выбран"))
            val khronosBytes = try {
                context.assets.open("patch/libopenxr_loader.so").use { it.readBytes() }
            } catch (_: Exception) {
                return@withContext Result.failure(IllegalStateException("Встроенный Khronos OpenXR Loader не найден"))
            }

            onProgress(10, "Анализ и распаковка APK...")
            val alignedTmp = File(workDir, "aligned_unsigned.apk")
            if (alignedTmp.exists()) alignedTmp.delete()

            ZipFile(src).use { zip ->
                val allEntries = zip.entries().toList()
                val total = allEntries.size.coerceAtLeast(1)
                var replacedLoader = false

                CountingOutputStream(BufferedOutputStream(FileOutputStream(alignedTmp), 64 * 1024)).use { cos ->
                    ZipOutputStream(cos).use { zos ->
                        allEntries.forEachIndexed { idx, orig ->
                            val name = orig.name
                            // Убираем старые подписи
                            if (name.startsWith("META-INF/") &&
                                (name.endsWith(".SF") || name.endsWith(".RSA") || name.endsWith(".DSA") ||
                                    name.endsWith(".EC") || name == "META-INF/MANIFEST.MF")
                            ) {
                                return@forEachIndexed
                            }

                            val isLoaderTarget = (name == "lib/arm64-v8a/libopenxr_loader.so")
                            val dataBytes: ByteArray = if (isLoaderTarget) {
                                replacedLoader = true
                                khronosBytes
                            } else {
                                zip.getInputStream(orig).use { it.readBytes() }
                            }

                            val mustStoreUncompressed = name.endsWith(".so") || name == "resources.arsc" || orig.method == ZipEntry.STORED
                            val newEntry = ZipEntry(name)

                            if (mustStoreUncompressed) {
                                val align = if (name.endsWith(".so")) 4096L else 4L
                                val nameLen = name.toByteArray(Charsets.UTF_8).size
                                // Flush buffer before reading exact offset
                                zos.flush()
                                cos.flush()
                                val headerBase = cos.count + 30L + nameLen
                                val pad = ((align - (headerBase % align)) % align).toInt()
                                if (pad > 0) newEntry.extra = ByteArray(pad)
                                newEntry.method = ZipEntry.STORED
                                newEntry.size = dataBytes.size.toLong()
                                newEntry.compressedSize = dataBytes.size.toLong()
                                val crc = CRC32().apply { update(dataBytes) }.value
                                newEntry.crc = crc
                            } else {
                                newEntry.method = ZipEntry.DEFLATED
                            }

                            zos.putNextEntry(newEntry)
                            if (dataBytes.isNotEmpty()) zos.write(dataBytes)
                            zos.closeEntry()

                            if (idx % 25 == 0) {
                                val pct = (15 + (idx * 60 / total)).coerceIn(15, 75)
                                onProgress(pct, "Подмена OpenXR Loader и выравнивание 4KB...")
                            }
                        }

                        // Если в APK не было libopenxr_loader.so — всё равно добавим Khronos loader для arm64-v8a
                        if (!replacedLoader) {
                            val name = "lib/arm64-v8a/libopenxr_loader.so"
                            val nameLen = name.toByteArray(Charsets.UTF_8).size
                            zos.flush()
                            cos.flush()
                            val headerBase = cos.count + 30L + nameLen
                            val pad = ((4096L - (headerBase % 4096L)) % 4096L).toInt()
                            val entry = ZipEntry(name).apply {
                                if (pad > 0) extra = ByteArray(pad)
                                method = ZipEntry.STORED
                                size = khronosBytes.size.toLong()
                                compressedSize = khronosBytes.size.toLong()
                                crc = CRC32().apply { update(khronosBytes) }.value
                            }
                            zos.putNextEntry(entry)
                            zos.write(khronosBytes)
                            zos.closeEntry()
                        }
                    }
                }
            }

            onProgress(82, "Подпись APK (v1 / v2 / v3)...")
            val signedOut = File(workDir, "patched_monado_ready.apk")
            if (signedOut.exists()) signedOut.delete()

            val ks = KeyStore.getInstance("PKCS12")
            context.assets.open("patch/spatialvr_patch.p12").use { ksStream ->
                ks.load(ksStream, "spatialvr".toCharArray())
            }
            val alias = ks.aliases().nextElement()
            val privateKey = ks.getKey(alias, "spatialvr".toCharArray()) as PrivateKey
            val cert = ks.getCertificate(alias) as X509Certificate

            val signerConfig = ApkSigner.SignerConfig.Builder(
                "spatialvr",
                privateKey,
                listOf(cert)
            ).build()

            ApkSigner.Builder(listOf(signerConfig))
                .setInputApk(alignedTmp)
                .setOutputApk(signedOut)
                .setV1SigningEnabled(true)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                .build()
                .sign()

            alignedTmp.delete()
            lastPatchedFile = signedOut
            onProgress(100, "Готово! Можно устанавливать")
            Result.success(signedOut)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun installPatchedApk(): Boolean {
        val apk = lastPatchedFile ?: return false
        if (!apk.exists()) return false
        return try {
            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apk
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun getFileName(uri: Uri): String? {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) return cursor.getString(idx)
        }
        return uri.lastPathSegment
    }
}
