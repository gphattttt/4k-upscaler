package com.upscaler4k.ui

import android.graphics.Bitmap
import com.upscaler4k.engine.UpscaleProgress
import com.upscaler4k.io.LoadedImage
import com.upscaler4k.model.LARGE_OUTPUT_WARNING_PIXELS
import com.upscaler4k.model.MAX_OUTPUT_EDGE
import com.upscaler4k.model.MAX_OUTPUT_PIXELS
import com.upscaler4k.model.ModelEntry
import com.upscaler4k.model.SaveFormat
import com.upscaler4k.model.ScaleTarget
import com.upscaler4k.model.computeTargetDimensions

data class UpscalerUiState(
    val models: List<ModelEntry> = emptyList(),
    val selectedModelId: String? = null,
    val sourceImage: LoadedImage? = null,
    val resultBitmap: Bitmap? = null,
    val previewResultBitmap: Bitmap? = null,
    val lastElapsedMs: Long? = null,
    val engineName: String = "NCNN + Vulkan (FP16)",
    val isNcnnLinked: Boolean = true,
    val scaleTarget: ScaleTarget = ScaleTarget.FIT_4K,
    val tileSize: Int = 256,
    val blendOriginalPercent: Int = 0,
    val saveFormat: SaveFormat = SaveFormat.PNG,
    val isLoadingImage: Boolean = false,
    val isProcessing: Boolean = false,
    val isCancelling: Boolean = false,
    val progress: UpscaleProgress = UpscaleProgress(0f, 0, 0, ""),
    val isSaving: Boolean = false,
    val isImportingModel: Boolean = false,
    val imageNotice: String? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null
) {
    val selectedModel: ModelEntry?
        get() = models.find { it.spec.id == selectedModelId } ?: models.firstOrNull()

    val targetDimensions: Pair<Int, Int>?
        get() {
            val src = sourceImage ?: return null
            val modelScale = selectedModel?.spec?.scale ?: 4
            return computeTargetDimensions(
                srcWidth = src.width,
                srcHeight = src.height,
                target = scaleTarget,
                modelScale = modelScale
            )
        }

    val outputExceedsLimit: Boolean
        get() {
            val (w, h) = targetDimensions ?: return false
            return w > MAX_OUTPUT_EDGE || h > MAX_OUTPUT_EDGE || w.toLong() * h.toLong() > MAX_OUTPUT_PIXELS
        }

    val isLargeOutputWarning: Boolean
        get() {
            val (w, h) = targetDimensions ?: return false
            return !outputExceedsLimit && w.toLong() * h.toLong() > LARGE_OUTPUT_WARNING_PIXELS
        }
}
