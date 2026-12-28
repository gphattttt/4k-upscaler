package com.upscaler4k.engine

import android.graphics.Bitmap
import com.upscaler4k.model.ModelSpec
import com.upscaler4k.model.ScaleTarget

data class UpscaleConfig(
    val model: ModelSpec,
    val scaleTarget: ScaleTarget,
    val tileSize: Int,
    val tilePad: Int,
    val blendOriginalPercent: Int
)

data class UpscaleProgress(
    val fraction: Float,
    val completedTiles: Int,
    val totalTiles: Int,
    val message: String
)

data class UpscaleResult(
    val bitmap: Bitmap,
    val elapsedMs: Long,
    val engineName: String,
    val outputWidth: Int,
    val outputHeight: Int
)

interface UpscalerEngine {
    val name: String
    val isMock: Boolean

    suspend fun upscale(
        source: Bitmap,
        config: UpscaleConfig,
        onProgress: (UpscaleProgress) -> Unit
    ): UpscaleResult

    fun cancel()
    fun release()
}
