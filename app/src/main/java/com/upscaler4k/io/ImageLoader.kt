package com.upscaler4k.io

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Log
import com.upscaler4k.model.MAX_INPUT_EDGE
import com.upscaler4k.model.MAX_INPUT_PIXELS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class LoadedImage(
    val uri: Uri,
    val displayName: String,
    val bitmap: Bitmap,
    val width: Int,
    val height: Int,
    val originalWidth: Int = width,
    val originalHeight: Int = height,
    val wasDownscaledOnLoad: Boolean = false
)

object ImageLoader {

    private const val TAG = "Upscaler4K"
    private const val CACHE_SUBDIR = "picked_images"
    private const val COPY_BUFFER_BYTES = 64 * 1024
    private const val MAX_IMAGE_FILE_SIZE_BYTES = 100L * 1024L * 1024L

    fun cleanupCacheDir(context: Context) {
        runCatching {
            val cacheDir = File(context.cacheDir, CACHE_SUBDIR)
            if (cacheDir.isDirectory) {
                cacheDir.listFiles()?.forEach { child ->
                    if (child.isFile) {
                        child.delete()
                    }
                }
            }
        }
    }

    private data class DecodedBitmapResult(
        val bitmap: Bitmap,
        val originalWidth: Int,
        val originalHeight: Int,
        val wasDownscaled: Boolean
    )

    suspend fun loadFromUri(context: Context, uri: Uri): LoadedImage = withContext(Dispatchers.IO) {
        val tempFile = copyUriToCacheFile(context, uri)
        try {
            val displayName = queryDisplayName(context, uri) ?: "image"
            val srgb = ColorSpace.get(ColorSpace.Named.SRGB)

            val decoded = try {
                decodeWithImageDecoder(tempFile, srgb)
            } catch (e: CancellationException) {
                throw e
            } catch (_: OutOfMemoryError) {
                Log.e(TAG, "ImageDecoder OOM, falling back to BitmapFactory")
                decodeWithBitmapFactory(tempFile, srgb)
            } catch (e: Exception) {
                Log.e(TAG, "ImageDecoder failed (${e.javaClass.simpleName}), falling back to BitmapFactory")
                decodeWithBitmapFactory(tempFile, srgb)
            }

            LoadedImage(
                uri = uri,
                displayName = displayName,
                bitmap = decoded.bitmap,
                width = decoded.bitmap.width,
                height = decoded.bitmap.height,
                originalWidth = decoded.originalWidth,
                originalHeight = decoded.originalHeight,
                wasDownscaledOnLoad = decoded.wasDownscaled
            )
        } finally {
            if (!tempFile.delete() && tempFile.exists()) {
                tempFile.deleteOnExit()
            }
        }
    }

    private fun copyUriToCacheFile(context: Context, uri: Uri): File {
        val cacheDir = File(context.cacheDir, CACHE_SUBDIR).apply { mkdirs() }
        val tempFile = File.createTempFile("picked_", ".tmp", cacheDir)
        try {
            val inputStream = openUriInputStream(context, uri)
                ?: throw IOException("Không thể mở luồng đọc ảnh đã chọn.")

            val bytesCopied = inputStream.use { input ->
                tempFile.outputStream().use { output ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        total += read
                        if (total > MAX_IMAGE_FILE_SIZE_BYTES) {
                            throw IOException("File ảnh vượt quá giới hạn dung lượng tối đa (100MB).")
                        }
                        output.write(buffer, 0, read)
                    }
                    total
                }
            }
            if (bytesCopied <= 0L) {
                throw IOException("Dữ liệu ảnh trống (0 bytes).")
            }
            return tempFile
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }

    private fun openUriInputStream(context: Context, uri: Uri): InputStream? {
        val resolver = context.contentResolver
        val stream = resolver.openInputStream(uri)
        if (stream != null) {
            return stream
        }
        Log.w(TAG, "openInputStream returned null, trying openFileDescriptor")
        val pfd = resolver.openFileDescriptor(uri, "r") ?: return null
        return ParcelFileDescriptor.AutoCloseInputStream(pfd)
    }

    private fun decodeWithImageDecoder(file: File, srgb: ColorSpace): DecodedBitmapResult {
        var originalW = 0
        var originalH = 0
        var wasDownscaled = false

        val source = ImageDecoder.createSource(file)
        var decodedBitmap: Bitmap? = null
        var finalBitmap: Bitmap? = null
        try {
            decodedBitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                originalW = info.size.width
                originalH = info.size.height
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = true
                decoder.setTargetColorSpace(srgb)

                val scale = computeDownscaleFactor(originalW, originalH)
                if (scale < 0.9999f) {
                    val targetW = (originalW * scale).roundToInt().coerceAtLeast(1)
                    val targetH = (originalH * scale).roundToInt().coerceAtLeast(1)
                    decoder.setTargetSize(targetW, targetH)
                    wasDownscaled = true
                }
            }

            if (originalW <= 0 || originalH <= 0) {
                originalW = decodedBitmap.width
                originalH = decodedBitmap.height
            }

            finalBitmap = ensureSrgbMutableBitmap(decodedBitmap, srgb)
            if (finalBitmap !== decodedBitmap && !decodedBitmap.isRecycled) {
                decodedBitmap.recycle()
            }
            decodedBitmap = null

            return DecodedBitmapResult(
                bitmap = finalBitmap,
                originalWidth = originalW,
                originalHeight = originalH,
                wasDownscaled = wasDownscaled
            )
        } catch (t: Throwable) {
            listOfNotNull(finalBitmap, decodedBitmap).distinct().forEach { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
            throw t
        }
    }

    private fun decodeWithBitmapFactory(file: File, srgb: ColorSpace): DecodedBitmapResult {
        val orientation = readExifOrientation(file)

        val boundsOptions = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        // NOTE: decodeFile always returns null when inJustDecodeBounds == true.
        BitmapFactory.decodeFile(file.absolutePath, boundsOptions)

        val rawW = boundsOptions.outWidth
        val rawH = boundsOptions.outHeight
        if (rawW <= 0 || rawH <= 0) {
            throw IOException(
                "Định dạng ảnh không hợp lệ hoặc file bị hỏng (bounds=${rawW}x${rawH}, size=${file.length()} bytes)."
            )
        }

        val swapsAxes = orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
            orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
            orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
            orientation == ExifInterface.ORIENTATION_TRANSVERSE

        val originalUprightW = if (swapsAxes) rawH else rawW
        val originalUprightH = if (swapsAxes) rawW else rawH
        val sampleSize = computeInSampleSize(rawW, rawH)

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = srgb
            inMutable = true
        }

        var rawBitmap: Bitmap? = null
        var orientedBitmap: Bitmap? = null
        var finalBitmap: Bitmap? = null
        try {
            rawBitmap = BitmapFactory.decodeFile(file.absolutePath, decodeOptions)
                ?: throw IOException("BitmapFactory không thể giải mã dữ liệu ảnh (${file.length()} bytes).")

            val decodedUprightW = if (swapsAxes) rawBitmap.height else rawBitmap.width
            val decodedUprightH = if (swapsAxes) rawBitmap.width else rawBitmap.height
            val finalScale = computeDownscaleFactor(decodedUprightW, decodedUprightH)

            val matrix = buildTransformMatrix(orientation, finalScale)
            orientedBitmap = if (matrix.isIdentity) {
                rawBitmap
            } else {
                val transformed = Bitmap.createBitmap(
                    rawBitmap,
                    0,
                    0,
                    rawBitmap.width,
                    rawBitmap.height,
                    matrix,
                    true
                )
                if (transformed !== rawBitmap && !rawBitmap.isRecycled) {
                    rawBitmap.recycle()
                }
                rawBitmap = null
                transformed
            }

            finalBitmap = ensureSrgbMutableBitmap(orientedBitmap, srgb)
            if (finalBitmap !== orientedBitmap && !orientedBitmap.isRecycled) {
                orientedBitmap.recycle()
            }
            orientedBitmap = null

            val wasDownscaled = sampleSize > 1 || finalScale < 0.9999f
            return DecodedBitmapResult(
                bitmap = finalBitmap,
                originalWidth = originalUprightW,
                originalHeight = originalUprightH,
                wasDownscaled = wasDownscaled
            )
        } catch (e: OutOfMemoryError) {
            listOfNotNull(finalBitmap, orientedBitmap, rawBitmap).distinct().forEach { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
            Log.e(TAG, "BitmapFactory OOM decoding picked image")
            throw IOException("Ảnh quá lớn, không đủ bộ nhớ để mở.", e)
        } catch (t: Throwable) {
            listOfNotNull(finalBitmap, orientedBitmap, rawBitmap).distinct().forEach { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
            throw t
        }
    }

    fun queryDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun readExifOrientation(file: File): Int {
        return runCatching {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    }

    private fun computeInSampleSize(rawWidth: Int, rawHeight: Int): Int {
        var sampleSize = 1
        while ((rawWidth / (sampleSize * 2) >= MAX_INPUT_EDGE) ||
            (rawHeight / (sampleSize * 2) >= MAX_INPUT_EDGE) ||
            ((rawWidth / sampleSize).toLong() * (rawHeight / sampleSize).toLong() > MAX_INPUT_PIXELS * 2L)
        ) {
            sampleSize *= 2
        }
        return sampleSize
    }

    private fun computeDownscaleFactor(width: Int, height: Int): Float {
        if (width <= 0 || height <= 0) return 1f
        val longest = maxOf(width, height)
        val edgeScale = if (longest > MAX_INPUT_EDGE) {
            MAX_INPUT_EDGE.toFloat() / longest.toFloat()
        } else {
            1f
        }
        val pixels = width.toLong() * height.toLong()
        val pixelScale = if (pixels > MAX_INPUT_PIXELS) {
            sqrt(MAX_INPUT_PIXELS.toDouble() / pixels.toDouble()).toFloat()
        } else {
            1f
        }
        return minOf(edgeScale, pixelScale).coerceIn(0.01f, 1f)
    }

    private fun buildTransformMatrix(orientation: Int, scale: Float): Matrix {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> Unit
        }
        if (scale < 0.9999f) {
            matrix.postScale(scale, scale)
        }
        return matrix
    }

    private fun ensureSrgbMutableBitmap(source: Bitmap, srgb: ColorSpace): Bitmap {
        val cs = source.colorSpace
        if (cs != null && cs.isSrgb && source.config == Bitmap.Config.ARGB_8888 && source.isMutable) {
            return source
        }
        val converted = Bitmap.createBitmap(
            source.width,
            source.height,
            Bitmap.Config.ARGB_8888,
            true,
            srgb
        )
        val canvas = Canvas(converted)
        canvas.drawBitmap(source, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
        return converted
    }
}
