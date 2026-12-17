package com.example.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.util.Base64
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

data class ProcessedPhoto(
    val localPhotoPath: String,
    val photoThumbnailBase64: String
)

object PhotoStorageHelper {
    private const val CAMERA_CACHE_DIR = "camera_photos"
    private const val ENTRY_PHOTOS_DIR = "entry_photos"
    private const val FULL_MAX_EDGE_PX = 1600
    private const val THUMB_MAX_EDGE_PX = 420
    private const val MAX_BASE64_LENGTH = 240_000

    fun createCameraTempUri(context: Context): Pair<Uri, File> {
        val cacheFolder = File(context.cacheDir, CAMERA_CACHE_DIR).apply { mkdirs() }
        val photoFile = File(cacheFolder, "capture_${UUID.randomUUID()}.jpg")
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            photoFile
        )
        return uri to photoFile
    }

    suspend fun processPhotoUri(context: Context, sourceUri: Uri): Result<ProcessedPhoto> =
        withContext(Dispatchers.IO) {
            runCatching {
                val decoded = decodeOrientedBitmap(context, sourceUri)
                    ?: error("Unable to decode image")

                val fullBitmap = scaleDown(decoded, FULL_MAX_EDGE_PX)
                if (fullBitmap !== decoded) {
                    decoded.recycle()
                }

                val photosDir = File(context.filesDir, ENTRY_PHOTOS_DIR).apply { mkdirs() }
                val destFile = File(photosDir, "entry_${UUID.randomUUID()}.jpg")
                FileOutputStream(destFile).use { out ->
                    fullBitmap.compress(Bitmap.CompressFormat.JPEG, 86, out)
                }

                val thumbBitmap = scaleDown(fullBitmap, THUMB_MAX_EDGE_PX)
                val base64 = compressToBoundedBase64(thumbBitmap)

                if (thumbBitmap !== fullBitmap) {
                    thumbBitmap.recycle()
                }
                fullBitmap.recycle()

                ProcessedPhoto(
                    localPhotoPath = destFile.absolutePath,
                    photoThumbnailBase64 = base64
                )
            }
        }

    fun decodeBase64Bitmap(base64: String?): Bitmap? {
        if (base64.isNullOrBlank()) return null
        return try {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Exception) {
            null
        }
    }

    fun deleteLocalPhotoIfOwned(context: Context, path: String?) {
        if (path.isNullOrBlank()) return
        runCatching {
            val ownedDir = File(context.filesDir, ENTRY_PHOTOS_DIR).canonicalPath
            val target = File(path)
            if (target.canonicalPath.startsWith(ownedDir) && target.exists()) {
                target.delete()
            }
        }
    }

    private fun decodeOrientedBitmap(context: Context, uri: Uri): Bitmap? {
        val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, boundsOptions)
        }
        val sampleSize = calculateInSampleSize(boundsOptions, FULL_MAX_EDGE_PX, FULL_MAX_EDGE_PX)
        val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sampleSize }

        val rawBitmap = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOptions)
        } ?: return null

        val orientation = context.contentResolver.openInputStream(uri)?.use { stream ->
            runCatching {
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL

        val rotationDegrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (rotationDegrees == 0f) return rawBitmap

        val matrix = Matrix().apply { postRotate(rotationDegrees) }
        val rotated = Bitmap.createBitmap(
            rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true
        )
        if (rotated !== rawBitmap) {
            rawBitmap.recycle()
        }
        return rotated
    }

    private fun calculateInSampleSize(
        options: BitmapFactory.Options,
        reqWidth: Int,
        reqHeight: Int
    ): Int {
        val height = options.outHeight
        val width = options.outWidth
        var inSampleSize = 1
        if (height > reqHeight || width > reqWidth) {
            val halfHeight = height / 2
            val halfWidth = width / 2
            while (halfHeight / inSampleSize >= reqHeight && halfWidth / inSampleSize >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    private fun scaleDown(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val longest = max(bitmap.width, bitmap.height)
        if (longest <= maxEdge) return bitmap
        val ratio = maxEdge.toFloat() / longest.toFloat()
        val targetW = (bitmap.width * ratio).roundToInt().coerceAtLeast(1)
        val targetH = (bitmap.height * ratio).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
    }

    private fun compressToBoundedBase64(bitmap: Bitmap): String {
        var quality = 74
        val stream = ByteArrayOutputStream()
        var encoded = ""
        while (quality >= 30) {
            stream.reset()
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)
            encoded = Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
            if (encoded.length <= MAX_BASE64_LENGTH) {
                return encoded
            }
            quality -= 12
        }
        return encoded.take(MAX_BASE64_LENGTH)
    }
}
