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
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Потоковый патчер Quest/OpenXR APK (расход ОЗУ < 5 МБ даже для APK на 500+ МБ).
 */
class ApkPatcherManager(private val context: Context) {

    private val workDir: File
        get() = File(context.cacheDir, "patched").apply { if (!exists()) mkdirs() }

    private var lastSourceFile: File? = null
    private var lastPatchedFile: File? = null

    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var count: Long = 0L
        override fun write(b: Int) { out.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len }
    }

    private fun computeSizeAndCrc(stream: InputStream): Pair<Long, Long> {
        val crc = CRC32()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            crc.update(buf, 0, n)
            total += n
        }
        return total to crc.value
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            output.write(buf, 0, n)
        }
    }

    suspend fun inspectApkUri(uri: Uri): JSONObject = withContext(Dispatchers.IO) {
        val displayName = getFileName(uri) ?: "game.apk"
        val srcFile = File(workDir, "input_source.apk")
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(srcFile).use { output -> copyStream(input, output) }
        } ?: throw IllegalStateException("Не удалось прочитать APK")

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

            onProgress(8, "Потоковая пересборка APK...")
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
                            if (name.startsWith("META-INF/") &&
                                (name.endsWith(".SF") || name.endsWith(".RSA") || name.endsWith(".DSA") ||
                                    name.endsWith(".EC") || name == "META-INF/MANIFEST.MF")
                            ) {
                                return@forEachIndexed
                            }

                            val isLoaderTarget = (name == "lib/arm64-v8a/libopenxr_loader.so")
                            val mustStore = name.endsWith(".so") || name == "resources.arsc" || orig.method == ZipEntry.STORED
                            val newEntry = ZipEntry(name)

                            if (isLoaderTarget) {
                                replacedLoader = true
                                val nameLen = name.toByteArray(Charsets.UTF_8).size
                                zos.flush(); cos.flush()
                                val pad = ((4096L - ((cos.count + 30L + nameLen) % 4096L)) % 4096L).toInt()
                                if (pad > 0) newEntry.extra = ByteArray(pad)
                                newEntry.method = ZipEntry.STORED
                                newEntry.size = khronosBytes.size.toLong()
                                newEntry.compressedSize = khronosBytes.size.toLong()
                                newEntry.crc = CRC32().apply { update(khronosBytes) }.value
                                zos.putNextEntry(newEntry)
                                zos.write(khronosBytes)
                                zos.closeEntry()
                            } else if (mustStore) {
                                val (sz, crcVal) = if (orig.size >= 0 && orig.crc >= 0) {
                                    orig.size to orig.crc
                                } else {
                                    zip.getInputStream(orig).use { computeSizeAndCrc(it) }
                                }
                                val align = if (name.endsWith(".so")) 4096L else 4L
                                val nameLen = name.toByteArray(Charsets.UTF_8).size
                                zos.flush(); cos.flush()
                                val pad = ((align - ((cos.count + 30L + nameLen) % align)) % align).toInt()
                                if (pad > 0) newEntry.extra = ByteArray(pad)
                                newEntry.method = ZipEntry.STORED
                                newEntry.size = sz
                                newEntry.compressedSize = sz
                                newEntry.crc = crcVal
                                zos.putNextEntry(newEntry)
                                if (sz > 0) zip.getInputStream(orig).use { copyStream(it, zos) }
                                zos.closeEntry()
                            } else {
                                newEntry.method = ZipEntry.DEFLATED
                                zos.putNextEntry(newEntry)
                                zip.getInputStream(orig).use { copyStream(it, zos) }
                                zos.closeEntry()
                            }

                            if (idx % 20 == 0) {
                                val pct = (10 + (idx * 68 / total)).coerceIn(10, 78)
                                onProgress(pct, "Потоковое выравнивание 4KB...")
                            }
                        }

                        if (!replacedLoader) {
                            val name = "lib/arm64-v8a/libopenxr_loader.so"
                            val nameLen = name.toByteArray(Charsets.UTF_8).size
                            zos.flush(); cos.flush()
                            val pad = ((4096L - ((cos.count + 30L + nameLen) % 4096L)) % 4096L).toInt()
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

            onProgress(84, "Подпись APK (v1 / v2 / v3)...")
            val signedOut = File(workDir, "patched_monado_ready.apk")
            if (signedOut.exists()) signedOut.delete()

            val ks = KeyStore.getInstance("PKCS12")
            context.assets.open("patch/spatialvr_patch.p12").use { ks.load(it, "spatialvr".toCharArray()) }
            val alias = ks.aliases().nextElement()
            val privateKey = ks.getKey(alias, "spatialvr".toCharArray()) as PrivateKey
            val cert = ks.getCertificate(alias) as X509Certificate

            val signerConfig = ApkSigner.SignerConfig.Builder("spatialvr", privateKey, listOf(cert)).build()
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
            val contentUri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) { false }
    }

    private fun getFileName(uri: Uri): String? {
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) return c.getString(idx)
        }
        return uri.lastPathSegment
    }
}
