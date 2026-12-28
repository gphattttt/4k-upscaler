package com.upscaler4k.model

import kotlinx.serialization.Serializable
import kotlin.math.roundToInt

@Serializable
enum class ModelCategory {
    PHOTO,
    ANIME
}

@Serializable
data class ModelSpec(
    val id: String,
    val displayName: String,
    val category: ModelCategory,
    val scale: Int = 4,
    val tileSize: Int = 256,
    val tilePad: Int = 12,
    val paramPath: String,
    val binPath: String,
    val forceFp32: Boolean = false
)

@Serializable
data class ModelCatalog(
    val models: List<ModelSpec> = emptyList()
)

data class ModelEntry(
    val spec: ModelSpec,
    val isCustom: Boolean,
    val isParamAvailable: Boolean,
    val isBinAvailable: Boolean
) {
    val isFilesAvailable: Boolean
        get() = isParamAvailable && isBinAvailable

    val missingFilesDescription: String?
        get() = when {
            !isParamAvailable && !isBinAvailable -> "Thiếu cả file .param và .bin"
            !isParamAvailable -> "Thiếu file .param"
            !isBinAvailable -> "Thiếu file .bin"
            else -> null
        }
}

enum class ScaleTarget(val label: String) {
    X2("2x"),
    X4("4x"),
    FIT_4K("Fit 4K")
}

enum class SaveFormat(
    val label: String,
    val mimeType: String,
    val extension: String
) {
    PNG("PNG (gốc)", "image/png", "png"),
    JPEG_95("JPEG 95%", "image/jpeg", "jpg")
}

const val MAX_4K_EDGE = 3840
const val MAX_INPUT_EDGE = 4096
const val MAX_INPUT_PIXELS = 16_777_216L
const val MAX_OUTPUT_EDGE = 8192
const val MAX_OUTPUT_PIXELS = 36_000_000L
const val LARGE_OUTPUT_WARNING_PIXELS = 16_000_000L

fun computeTargetDimensions(
    srcWidth: Int,
    srcHeight: Int,
    target: ScaleTarget,
    modelScale: Int
): Pair<Int, Int> {
    if (srcWidth <= 0 || srcHeight <= 0) return 1 to 1

    return when (target) {
        ScaleTarget.X2 -> (srcWidth * 2) to (srcHeight * 2)
        ScaleTarget.X4 -> (srcWidth * 4) to (srcHeight * 4)
        ScaleTarget.FIT_4K -> {
            val longest = maxOf(srcWidth, srcHeight)
            val safeModelScale = modelScale.coerceAtLeast(1).toFloat()
            val scaleFactor = if (longest >= MAX_4K_EDGE) {
                MAX_4K_EDGE.toFloat() / longest
            } else {
                minOf(safeModelScale, MAX_4K_EDGE.toFloat() / longest)
            }
            val rawW = (srcWidth * scaleFactor).roundToInt().coerceAtLeast(1)
            val rawH = (srcHeight * scaleFactor).roundToInt().coerceAtLeast(1)
            rawW.coerceAtMost(MAX_4K_EDGE) to rawH.coerceAtMost(MAX_4K_EDGE)
        }
    }
}
