package com.mysocial.mesh.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.util.Base64
import android.media.ExifInterface
import com.mysocial.mesh.crypto.CryptoManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import kotlin.math.ceil

/**
 * Result of image processing for chunked content-addressed mesh sharing.
 */
data class ProcessedMedia(
    val blobHash: String,
    val totalBytes: Long,
    val chunkCount: Int,
    val mimeType: String = "image/webp",
    val microPreviewBase64: String,
    val localFile: File
)

/**
 * Image Compression & Micro-Preview Generator.
 * Handles high-performance WebP compression, micro-preview generation,
 * SHA-256 content-addressing, and chunked blob storage.
 */
object MediaProcessor {

    const val CHUNK_SIZE = 16384 // 16 KB fixed chunk size
    const val MAX_IMAGE_EDGE = 1280
    const val THUMBNAIL_SIZE = 24

    /**
     * Processes an image from an Android content Uri:
     * 1. Generates 24x24 WebP thumbnail at 20% quality and Base64-encodes it (~200 bytes)
     * 2. Downscales image to max 1280px longest edge, compresses with WebP at 75% quality
     * 3. Computes SHA-256 hash (blobHash)
     * 4. Saves compressed bytes to files/blobs/<blobHash>.blob
     */
    suspend fun processImageUri(context: Context, uri: Uri): ProcessedMedia = withContext(Dispatchers.IO) {
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Cannot open input stream for Uri: $uri")

        val rawBytes = inputStream.use { it.readBytes() }
        processImageBytes(context, rawBytes)
    }

    /**
     * Processes raw image bytes.
     */
    suspend fun processImageBytes(context: Context, rawBytes: ByteArray): ProcessedMedia = withContext(Dispatchers.IO) {
        // Decode bitmap with orientation correction
        val originalBitmap = decodeWithOrientation(rawBytes)
            ?: throw IllegalArgumentException("Failed to decode image bitmap")

        try {
            // a. Generate tiny 24x24 WebP thumbnail at 20% quality
            val thumbBitmap = Bitmap.createScaledBitmap(originalBitmap, THUMBNAIL_SIZE, THUMBNAIL_SIZE, true)
            val thumbBos = ByteArrayOutputStream()
            compressToWebp(thumbBitmap, quality = 20, outputStream = thumbBos)
            val thumbBytes = thumbBos.toByteArray()
            val microPreviewBase64 = Base64.encodeToString(thumbBytes, Base64.NO_WRAP)
            if (thumbBitmap != originalBitmap) {
                thumbBitmap.recycle()
            }

            // b. Downscale full image so longest edge is max 1280px
            val srcW = originalBitmap.width
            val srcH = originalBitmap.height
            val scaledBitmap = if (srcW > MAX_IMAGE_EDGE || srcH > MAX_IMAGE_EDGE) {
                val ratio = srcW.toFloat() / srcH.toFloat()
                val targetW: Int
                val targetH: Int
                if (ratio >= 1.0f) {
                    targetW = MAX_IMAGE_EDGE
                    targetH = (MAX_IMAGE_EDGE / ratio).toInt().coerceAtLeast(1)
                } else {
                    targetH = MAX_IMAGE_EDGE
                    targetW = (MAX_IMAGE_EDGE * ratio).toInt().coerceAtLeast(1)
                }
                Bitmap.createScaledBitmap(originalBitmap, targetW, targetH, true)
            } else {
                originalBitmap
            }

            val fullBos = ByteArrayOutputStream()
            compressToWebp(scaledBitmap, quality = 75, outputStream = fullBos)
            val compressedBytes = fullBos.toByteArray()

            if (scaledBitmap != originalBitmap) {
                scaledBitmap.recycle()
            }

            // Compute SHA-256 hex
            val blobHash = CryptoManager.sha256Hex(compressedBytes)

            // c. Save to files/blobs/<blobHash>.blob
            val blobsDir = getBlobsDirectory(context)
            val blobFile = File(blobsDir, "$blobHash.blob")
            blobFile.writeBytes(compressedBytes)

            val totalBytes = compressedBytes.size.toLong()
            val chunkCount = if (totalBytes == 0L) 0 else ((totalBytes + CHUNK_SIZE - 1) / CHUNK_SIZE).toInt()

            ProcessedMedia(
                blobHash = blobHash,
                totalBytes = totalBytes,
                chunkCount = chunkCount,
                mimeType = "image/webp",
                microPreviewBase64 = microPreviewBase64,
                localFile = blobFile
            )
        } finally {
            originalBitmap.recycle()
        }
    }

    const val AVATAR_SIZE = 256
    const val AVATAR_THUMB_SIZE = 32

    /**
     * Processes a profile photo from an Android content Uri into a compact square 256x256 WebP blob
     * plus a tiny 32x32 Base64 micro-preview for instant mesh display before chunked blob sync completes.
     */
    suspend fun processAvatarUri(context: Context, uri: Uri): ProcessedMedia = withContext(Dispatchers.IO) {
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Cannot open input stream for avatar Uri: $uri")
        val rawBytes = inputStream.use { it.readBytes() }
        processAvatarBytes(context, rawBytes)
    }

    suspend fun processAvatarBytes(context: Context, rawBytes: ByteArray): ProcessedMedia = withContext(Dispatchers.IO) {
        val originalBitmap = decodeWithOrientation(rawBytes)
            ?: throw IllegalArgumentException("Failed to decode avatar image")

        var squareBitmap: Bitmap? = null
        var scaledAvatar: Bitmap? = null
        var thumbBitmap: Bitmap? = null
        try {
            val side = minOf(originalBitmap.width, originalBitmap.height)
            val cropX = (originalBitmap.width - side) / 2
            val cropY = (originalBitmap.height - side) / 2
            squareBitmap = if (originalBitmap.width != originalBitmap.height) {
                Bitmap.createBitmap(originalBitmap, cropX, cropY, side, side)
            } else {
                originalBitmap
            }

            thumbBitmap = Bitmap.createScaledBitmap(squareBitmap, AVATAR_THUMB_SIZE, AVATAR_THUMB_SIZE, true)
            val thumbBos = ByteArrayOutputStream()
            compressToWebp(thumbBitmap, quality = 40, outputStream = thumbBos)
            val microPreviewBase64 = Base64.encodeToString(thumbBos.toByteArray(), Base64.NO_WRAP)

            scaledAvatar = if (squareBitmap.width != AVATAR_SIZE || squareBitmap.height != AVATAR_SIZE) {
                Bitmap.createScaledBitmap(squareBitmap, AVATAR_SIZE, AVATAR_SIZE, true)
            } else {
                squareBitmap
            }

            val fullBos = ByteArrayOutputStream()
            compressToWebp(scaledAvatar, quality = 78, outputStream = fullBos)
            val compressedBytes = fullBos.toByteArray()

            val blobHash = CryptoManager.sha256Hex(compressedBytes)
            val blobsDir = getBlobsDirectory(context)
            val blobFile = File(blobsDir, "$blobHash.blob")
            blobFile.writeBytes(compressedBytes)

            val totalBytes = compressedBytes.size.toLong()
            val chunkCount = if (totalBytes == 0L) 0 else ((totalBytes + CHUNK_SIZE - 1) / CHUNK_SIZE).toInt()

            ProcessedMedia(
                blobHash = blobHash,
                totalBytes = totalBytes,
                chunkCount = chunkCount,
                mimeType = "image/webp",
                microPreviewBase64 = microPreviewBase64,
                localFile = blobFile
            )
        } finally {
            if (thumbBitmap != null && thumbBitmap != squareBitmap && thumbBitmap != originalBitmap) thumbBitmap.recycle()
            if (scaledAvatar != null && scaledAvatar != squareBitmap && scaledAvatar != originalBitmap) scaledAvatar.recycle()
            if (squareBitmap != null && squareBitmap != originalBitmap) squareBitmap.recycle()
            originalBitmap.recycle()
        }
    }

    /**
     * Compresses bitmap to WebP using WEBP_LOSSY on API 30+ or WEBP on older APIs.
     */
    fun compressToWebp(bitmap: Bitmap, quality: Int, outputStream: ByteArrayOutputStream) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, quality, outputStream)
        } else {
            @Suppress("DEPRECATION")
            bitmap.compress(Bitmap.CompressFormat.WEBP, quality, outputStream)
        }
    }

    private val BLOB_HASH_REGEX = Regex("^[a-fA-F0-9]{32,64}$")

    /**
     * Validates that a blobHash strictly conforms to a 32-to-64 hex character content address.
     */
    fun isValidBlobHash(blobHash: String?): Boolean {
        if (blobHash.isNullOrBlank()) return false
        return BLOB_HASH_REGEX.matches(blobHash)
    }

    /**
     * Gets the blobs storage directory under files/blobs.
     */
    fun getBlobsDirectory(context: Context): File {
        val dir = File(context.filesDir, "blobs")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    /**
     * Gets the file for a specific blobHash if it exists locally, with strict path traversal defense.
     */
    fun getBlobFile(context: Context, blobHash: String): File {
        require(isValidBlobHash(blobHash)) { "Invalid blobHash format: $blobHash" }
        val blobsDir = getBlobsDirectory(context)
        val file = File(blobsDir, "$blobHash.blob")
        val canonicalBlobsDir = blobsDir.canonicalPath + File.separator
        val canonicalFile = file.canonicalPath
        if (!canonicalFile.startsWith(canonicalBlobsDir)) {
            throw SecurityException("Path traversal attempt detected in blobHash: $blobHash")
        }
        return file
    }

    /**
     * Reads a specific 16 KB chunk from a blob file.
     */
    fun readChunkFromFile(file: File, chunkIndex: Int, chunkSize: Int = CHUNK_SIZE): ByteArray? {
        if (chunkIndex < 0 || !file.exists() || !file.canRead()) return null
        val offset = chunkIndex.toLong() * chunkSize
        val totalLength = file.length()
        if (offset >= totalLength) return null

        val toRead = minOf(chunkSize.toLong(), totalLength - offset).toInt()
        val chunkBytes = ByteArray(toRead)

        java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            raf.readFully(chunkBytes)
        }
        return chunkBytes
    }

    private val maxMemory = (Runtime.getRuntime().maxMemory() / 1024).toInt()
    private val cacheSize = (maxMemory / 8).coerceAtLeast(1024) // 1/8th of available heap in KB

    private val bitmapCache = object : android.util.LruCache<String, Bitmap>(cacheSize) {
        override fun sizeOf(key: String, bitmap: Bitmap): Int {
            return bitmap.byteCount / 1024
        }
    }

    /**
     * Decodes Base64 micro-preview into an in-memory Bitmap with caching.
     */
    fun decodeMicroPreview(base64Str: String?): Bitmap? {
        if (base64Str.isNullOrBlank()) return null
        val cacheKey = "micro_${base64Str.hashCode()}"
        val cached = bitmapCache.get(cacheKey)
        if (cached != null && !cached.isRecycled) return cached

        return try {
            val bytes = Base64.decode(base64Str, Base64.DEFAULT)
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (bitmap != null) {
                bitmapCache.put(cacheKey, bitmap)
            }
            bitmap
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Processes an audio file (e.g. AAC / M4A recorded voice note) for chunked mesh transfer.
     */
    suspend fun processAudioFile(
        context: Context,
        audioFile: File,
        durationMs: Long
    ): ProcessedMedia = withContext(Dispatchers.IO) {
        val audioBytes = audioFile.readBytes()
        val blobHash = CryptoManager.sha256Hex(audioBytes)

        val blobsDir = getBlobsDirectory(context)
        val blobFile = File(blobsDir, "$blobHash.blob")
        blobFile.writeBytes(audioBytes)

        val totalBytes = audioBytes.size.toLong()
        val chunkCount = if (totalBytes == 0L) 0 else ((totalBytes + CHUNK_SIZE - 1) / CHUNK_SIZE).toInt()

        ProcessedMedia(
            blobHash = blobHash,
            totalBytes = totalBytes,
            chunkCount = chunkCount,
            mimeType = "audio/m4a",
            microPreviewBase64 = "",
            localFile = blobFile
        )
    }

    /**
     * Decodes a local file into a Bitmap with caching.
     */
    fun decodeBlobFile(file: File?): Bitmap? {
        if (file == null || !file.exists() || !file.canRead()) return null
        val cacheKey = "blob_${file.absolutePath}_${file.lastModified()}"
        val cached = bitmapCache.get(cacheKey)
        if (cached != null && !cached.isRecycled) return cached

        return try {
            val bitmap = BitmapFactory.decodeFile(file.absolutePath)
            if (bitmap != null) {
                bitmapCache.put(cacheKey, bitmap)
            }
            bitmap
        } catch (_: Exception) {
            null
        }
    }

    fun calculateInSampleSize(options: BitmapFactory.Options, reqWidth: Int, reqHeight: Int): Int {
        val height = options.outHeight
        val width = options.outWidth
        var inSampleSize = 1
        if (height > reqHeight || width > reqWidth) {
            val halfHeight = height / 2
            val halfWidth = width / 2
            while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    /**
     * Decodes bitmap from byte array with EXIF orientation correction.
     * Bounds are sampled first to prevent OutOfMemory crashes on high-megapixel camera captures.
     */
    private fun decodeWithOrientation(bytes: ByteArray, maxDimension: Int = MAX_IMAGE_EDGE * 2): Bitmap? {
        val boundsOptions = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOptions)

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(boundsOptions, maxDimension, maxDimension)
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions) ?: return null
        return try {
            val exif = ExifInterface(bytes.inputStream())
            val orientation = exif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                else -> return bitmap
            }
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated != bitmap) {
                bitmap.recycle()
            }
            rotated
        } catch (_: Exception) {
            bitmap
        }
    }
}
