package com.fish.codeagent.chat

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.graphics.scale
import com.fish.codeagent.common.SafeFileIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Base64
import java.util.UUID

data class ImageImportResult(
    val paths: List<String>,
    val lastError: String? = null,
)

object ImageAttachmentHelper {
    private const val TAG = "ImageAttachmentHelper"
    private const val ATTACHMENTS_DIR_NAME = "attachments"
    private val json = Json { ignoreUnknownKeys = true }
    private const val MAX_EDGE_PX = 1280
    private const val JPEG_QUALITY = 82
    private const val MAX_RAW_FALLBACK_BYTES = 4L * 1024 * 1024
    internal const val MAX_ENCODED_IMAGE_BYTES = 5L * 1024 * 1024
    internal const val MAX_IMPORT_STREAM_BYTES = 25L * 1024 * 1024

    @Volatile
    private var configuredRawAttachmentsDir: File? = null

    @Volatile
    private var configuredCanonicalAttachmentsDir: File? = null

    /**
     * Configures the app-owned attachments root (`filesDir/attachments`) used to enforce canonical
     * path containment before reading or rendering local attachment paths.
     * Avoids blocking `canonicalFile` I/O on the calling (Main) thread; canonicalization is deferred
     * to background I/O callers or [warmCanonicalAttachmentsDir].
     */
    fun configureAttachmentsDir(filesDir: File) {
        val raw = File(filesDir, ATTACHMENTS_DIR_NAME).absoluteFile
        if (configuredRawAttachmentsDir != raw) {
            configuredRawAttachmentsDir = raw
            configuredCanonicalAttachmentsDir = null
        }
    }

    internal fun warmCanonicalAttachmentsDir() {
        resolveConfiguredAttachmentsDir()
    }

    internal fun resetConfiguredAttachmentsDirForTest() {
        configuredRawAttachmentsDir = null
        configuredCanonicalAttachmentsDir = null
    }

    private fun resolveConfiguredAttachmentsDir(): File? {
        configuredCanonicalAttachmentsDir?.let { return it }
        val raw = configuredRawAttachmentsDir ?: return null
        val resolved = runCatching { raw.canonicalFile }.getOrElse { raw }
        configuredCanonicalAttachmentsDir = resolved
        return resolved
    }

    private fun resolveAllowedBaseDir(allowedBaseDir: File?): File? =
        allowedBaseDir?.let { base -> SafeFileIo.safeRunCatching { base.canonicalFile }.getOrElse { base.absoluteFile } }
            ?: resolveConfiguredAttachmentsDir()

    fun isPathAllowed(path: String, allowedBaseDir: File? = null): Boolean {
        if (path.isBlank()) return false
        val baseDir = resolveAllowedBaseDir(allowedBaseDir) ?: return false
        val file = File(path)
        if (!file.isFile) return false
        val canonical = SafeFileIo.safeRunCatching { file.canonicalFile }.getOrNull() ?: return false
        val len = canonical.length()
        return canonical.toPath().startsWith(baseDir.toPath()) && len in 1L..MAX_ENCODED_IMAGE_BYTES
    }

    fun encodePathsJson(paths: List<String>): String =
        if (paths.isEmpty()) "" else json.encodeToString(paths)

    fun decodePathsJson(raw: String): List<String> =
        if (raw.isBlank()) emptyList()
        else SafeFileIo.safeRunCatching { json.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())

    suspend fun importFromUris(
        contentResolver: ContentResolver,
        filesDir: File,
        uris: List<Uri>,
    ): ImageImportResult = withContext(Dispatchers.IO) {
        configureAttachmentsDir(filesDir)
        val outDir = File(filesDir, ATTACHMENTS_DIR_NAME).apply { mkdirs() }
        val imported = mutableListOf<String>()
        var lastErr: String? = null
        for (uri in uris) {
            currentCoroutineContext().ensureActive()
            SafeFileIo.safeRunCatching { compressUriToFile(contentResolver, uri, outDir) }
                .onSuccess { imported += it }
                .onFailure { err ->
                    SafeFileIo.safeRunCatching { Log.w(TAG, "Failed to import image uri=$uri", err) }
                    lastErr = "${err.javaClass.simpleName}: ${err.message ?: "unknown"}"
                }
        }
        ImageImportResult(paths = imported, lastError = lastErr)
    }

    fun encodePathsAsDataUrls(paths: List<String>): List<String> =
        encodePathsAsDataUrls(paths, allowedBaseDir = null)

    fun encodePathsAsDataUrls(
        paths: List<String>,
        allowedBaseDir: File? = null,
    ): List<String> = paths.mapNotNull { path ->
        if (!isPathAllowed(path, allowedBaseDir)) return@mapNotNull null
        val file = SafeFileIo.safeRunCatching { File(path).canonicalFile }.getOrNull() ?: return@mapNotNull null
        SafeFileIo.safeRunCatching {
            val bytes = readBoundedFileBytes(file, MAX_ENCODED_IMAGE_BYTES) ?: return@mapNotNull null
            val detectedExt = detectRawImageExtension(bytes) ?: return@mapNotNull null
            "data:${mimeTypeForPath(".$detectedExt")};base64,${Base64.getEncoder().encodeToString(bytes)}"
        }.getOrNull()
    }

    /** Safely deletes attachment files that reside within the configured app attachments directory. */
    fun deleteAttachmentFiles(paths: Collection<String>, allowedBaseDir: File? = null) {
        val baseDir = resolveAllowedBaseDir(allowedBaseDir) ?: return
        for (path in paths) {
            if (path.isBlank()) continue
            SafeFileIo.safeRunCatching {
                val canonical = File(path).canonicalFile
                if (canonical.isFile && canonical.toPath().startsWith(baseDir.toPath())) canonical.delete()
            }
        }
    }

    /** Clones attachment files for a forked conversation so deleting either branch never breaks the other. */
    fun cloneAttachmentsJsonForFork(attachmentsJson: String, allowedBaseDir: File? = null): String {
        val paths = decodePathsJson(attachmentsJson)
        if (paths.isEmpty()) return attachmentsJson
        val baseDir = resolveAllowedBaseDir(allowedBaseDir) ?: return attachmentsJson
        val cloned = paths.mapNotNull { path ->
            SafeFileIo.safeRunCatching {
                val src = File(path).canonicalFile
                if (!src.isFile || !src.toPath().startsWith(baseDir.toPath())) null
                else {
                    val dst = createOutputFile(baseDir, src.extension.lowercase().ifBlank { "jpg" })
                    src.copyTo(dst, overwrite = true)
                    dst.absolutePath
                }
            }.getOrNull()
        }
        return encodePathsJson(cloned)
    }

    internal fun mimeTypeForPath(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        else -> "image/jpeg"
    }

    internal fun detectRawImageExtension(header: ByteArray): String? {
        fun match(offset: Int, vararg expected: Int): Boolean =
            header.size >= offset + expected.size && expected.indices.all { (header[offset + it].toInt() and 0xFF) == expected[it] }
        return when {
            match(0, 0xFF, 0xD8, 0xFF) -> "jpg"
            match(0, 0x89, 0x50, 0x4E, 0x47) -> "png"
            match(0, 'R'.code, 'I'.code, 'F'.code, 'F'.code) && match(8, 'W'.code, 'E'.code, 'B'.code, 'P'.code) -> "webp"
            match(0, 'G'.code, 'I'.code, 'F'.code, '8'.code) -> "gif"
            else -> null
        }
    }

    private fun readBoundedFileBytes(file: File, maxBytes: Long): ByteArray? {
        if (!file.isFile || file.length() !in 1L..maxBytes) return null
        val limit = maxBytes.coerceAtMost(Int.MAX_VALUE.toLong() - 1).toInt()
        val bytes = SafeFileIo.readFileUpToBytes(file, limit + 1)
        return bytes.takeIf { it.isNotEmpty() && it.size <= limit }
    }

    private fun compressUriToFile(
        contentResolver: ContentResolver,
        uri: Uri,
        outDir: File,
    ): String {
        val filePath = uri.path
        // Tier 1: Direct single-pass ImageDecoder (API 28+): natively handles HEIC/HEIF/AVIF/HDR/EXIF/PhotoPicker URIs.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val directBitmap = runCatching {
                val source = if (uri.scheme == ContentResolver.SCHEME_FILE && !filePath.isNullOrBlank()) {
                    ImageDecoder.createSource(File(filePath))
                } else {
                    ImageDecoder.createSource(contentResolver, uri)
                }
                decodeWithImageDecoder(source)
            }.onFailure { err ->
                runCatching { Log.w(TAG, "Direct ImageDecoder failed for $uri, falling back to stream copy", err) }
            }.getOrNull()

            if (directBitmap != null) {
                return saveBitmapAsJpeg(directBitmap, outDir)
            }
        }

        // Tier 2: Copy URI stream ONCE into a bounded local temp file, then decode seekably from disk.
        val tmpFile = File(outDir, "tmp_${UUID.randomUUID()}.bin")
        try {
            val copiedBytes = copyUriToTempFile(contentResolver, uri, tmpFile)
            if (copiedBytes <= 0L) error("图片内容为空")

            val decoded = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { decodeWithImageDecoder(ImageDecoder.createSource(tmpFile)) }.getOrNull()
            } else {
                null
            }) ?: decodeLocalFileWithBitmapFactory(tmpFile)

            if (decoded != null) {
                return saveBitmapAsJpeg(decoded, outDir)
            }

            // Tier 3: Preserve raw standard image bytes when already small enough.
            val header = ByteArray(16)
            val readLen = FileInputStream(tmpFile).use { it.read(header) }
            val ext = if (readLen > 0) detectRawImageExtension(header.copyOf(readLen)) else null
            if (ext != null && tmpFile.length() <= MAX_RAW_FALLBACK_BYTES) {
                val outFile = createOutputFile(outDir, ext)
                tmpFile.copyTo(outFile, overwrite = true)
                return outFile.absolutePath
            }
            error("无法解码图片格式")
        } finally {
            tmpFile.delete()
        }
    }

    private fun copyUriToTempFile(
        contentResolver: ContentResolver,
        uri: Uri,
        dest: File,
    ): Long {
        val filePath = uri.path
        if (uri.scheme == ContentResolver.SCHEME_FILE && !filePath.isNullOrBlank()) {
            val src = File(filePath)
            if (src.isFile) {
                FileInputStream(src).use { input ->
                    return copyBoundedStream(input, dest)
                }
            }
        }
        contentResolver.openInputStream(uri)?.use { input ->
            return copyBoundedStream(input, dest)
        }
        contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
            afd.createInputStream().use { input ->
                return copyBoundedStream(input, dest)
            }
        }
        contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            FileInputStream(pfd.fileDescriptor).use { input ->
                return copyBoundedStream(input, dest)
            }
        }
        error("无法打开图片流 (${uri.scheme})")
    }

    private fun copyBoundedStream(input: InputStream, dest: File): Long {
        FileOutputStream(dest).use { out ->
            val buf = ByteArray(8192)
            var total = 0L
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > MAX_IMPORT_STREAM_BYTES) {
                    error("图片文件过大（上限 ${MAX_IMPORT_STREAM_BYTES / (1024 * 1024)}MB）")
                }
                out.write(buf, 0, read)
            }
            return total
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun decodeWithImageDecoder(source: ImageDecoder.Source): Bitmap {
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val w = info.size.width
            val h = info.size.height
            val longest = maxOf(w, h)
            if (longest > MAX_EDGE_PX) {
                val ratio = MAX_EDGE_PX.toFloat() / longest.toFloat()
                val nw = (w * ratio).toInt().coerceAtLeast(1)
                val nh = (h * ratio).toInt().coerceAtLeast(1)
                decoder.setTargetSize(nw, nh)
            }
        }
    }

    private fun decodeLocalFileWithBitmapFactory(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return null
        var sample = 1
        val longest = maxOf(srcW, srcH)
        while (longest / sample > MAX_EDGE_PX * 2) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null
        return applyExifOrientation(raw, file.absolutePath)
    }

    private fun applyExifOrientation(bitmap: Bitmap, path: String): Bitmap {
        val orientation = ImageExifReader.readJpegOrientation(File(path))
        val matrix = Matrix()
        when (orientation) {
            ImageExifReader.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ImageExifReader.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ImageExifReader.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ImageExifReader.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ImageExifReader.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ImageExifReader.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            ImageExifReader.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            else -> return bitmap
        }
        return try {
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated !== bitmap) bitmap.recycle()
            rotated
        } catch (_: Throwable) {
            bitmap
        }
    }

    private fun saveBitmapAsJpeg(source: Bitmap, outDir: File): String {
        var scaled: Bitmap? = null
        var writable: Bitmap? = null
        val outFile = createOutputFile(outDir, "jpg")
        try {
            val s = scaleDownIfNeeded(source)
            scaled = s
            val w = if (s.config != Bitmap.Config.ARGB_8888) {
                s.copy(Bitmap.Config.ARGB_8888, false) ?: s
            } else {
                s
            }
            writable = w
            val ok = FileOutputStream(outFile).use { fos ->
                w.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, fos)
            }
            if (!ok || outFile.length() <= 0L) {
                outFile.delete()
                error("JPEG 编码保存失败")
            }
            return outFile.absolutePath
        } finally {
            if (writable != null && writable !== scaled && writable !== source) writable.recycle()
            if (scaled != null && scaled !== source) scaled.recycle()
            source.recycle()
        }
    }

    private fun createOutputFile(outDir: File, ext: String): File =
        File(outDir, "img_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.$ext")

    private fun scaleDownIfNeeded(bitmap: Bitmap): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val longest = maxOf(w, h)
        if (longest <= MAX_EDGE_PX) return bitmap
        val ratio = MAX_EDGE_PX.toFloat() / longest.toFloat()
        val nw = (w * ratio).toInt().coerceAtLeast(1)
        val nh = (h * ratio).toInt().coerceAtLeast(1)
        return bitmap.scale(nw, nh)
    }
}
