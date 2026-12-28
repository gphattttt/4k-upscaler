package com.upscaler4k.io

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.upscaler4k.model.SaveFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SavedImageInfo(
    val uri: Uri,
    val displayName: String,
    val relativePath: String
)

object MediaStoreSaver {

    private const val SUB_FOLDER = "Upscaler4K"

    suspend fun saveBitmap(
        context: Context,
        bitmap: Bitmap,
        baseName: String,
        format: SaveFormat
    ): SavedImageInfo = withContext(Dispatchers.IO) {
        require(!bitmap.isRecycled) { "Ảnh kết quả không còn hợp lệ để lưu." }

        val sanitizedBase = baseName
            .substringBeforeLast('.')
            .replace(Regex("[^a-zA-Z0-9._-]+"), "_")
            .trim('_', '.')
            .take(40)
            .ifEmpty { "image" }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "${sanitizedBase}_4k_${timestamp}.${format.extension}"
        val relativePath = "${Environment.DIRECTORY_PICTURES}/$SUB_FOLDER"

        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, format.mimeType)
            put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Images.Media.ORIENTATION, 0)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val itemUri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Không thể tạo mục lưu ảnh trong MediaStore.")

        var tempOpaqueBitmap: Bitmap? = null
        try {
            val bitmapToSave = if (format == SaveFormat.JPEG_95 && bitmap.hasAlpha()) {
                val opaque = Bitmap.createBitmap(
                    bitmap.width,
                    bitmap.height,
                    Bitmap.Config.ARGB_8888,
                    false,
                    ColorSpace.get(ColorSpace.Named.SRGB)
                )
                val canvas = Canvas(opaque)
                canvas.drawColor(Color.WHITE)
                canvas.drawBitmap(bitmap, 0f, 0f, null)
                tempOpaqueBitmap = opaque
                opaque
            } else {
                bitmap
            }

            val outputStream = resolver.openOutputStream(itemUri)
                ?: throw IOException("Không thể mở luồng ghi ảnh.")
            val compressed = outputStream.use { out ->
                when (format) {
                    SaveFormat.PNG -> bitmapToSave.compress(Bitmap.CompressFormat.PNG, 100, out)
                    SaveFormat.JPEG_95 -> bitmapToSave.compress(Bitmap.CompressFormat.JPEG, 95, out)
                }
            }
            if (!compressed) {
                throw IOException("Nén và lưu ảnh thất bại.")
            }

            val completeValues = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            resolver.update(itemUri, completeValues, null, null)

            SavedImageInfo(
                uri = itemUri,
                displayName = fileName,
                relativePath = relativePath
            )
        } catch (e: Exception) {
            runCatching { resolver.delete(itemUri, null, null) }
            throw e
        } finally {
            val temp = tempOpaqueBitmap
            if (temp != null && !temp.isRecycled) {
                temp.recycle()
            }
        }
    }
}
