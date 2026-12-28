package com.upscaler4k.engine

import android.content.res.AssetManager
import android.graphics.Bitmap

internal object NcnnNativeBridge {

    const val STATUS_OK = 0
    const val STATUS_CANCELLED = 1
    const val ERR_INVALID_ARGS = -1
    const val ERR_NCNN_NOT_LINKED = -2
    const val ERR_MODEL_LOAD_FAILED = -3
    const val ERR_MODEL_NOT_LOADED = -4
    const val ERR_BITMAP_LOCK_FAILED = -5
    const val ERR_INFERENCE_FAILED = -6
    const val ERR_OUT_OF_MEMORY = -7

    val isLibraryLoaded: Boolean
    val loadError: Throwable?

    init {
        var loaded = false
        var error: Throwable? = null
        try {
            System.loadLibrary("upscaler4k_jni")
            loaded = true
        } catch (t: Throwable) {
            error = t
        }
        isLibraryLoaded = loaded
        loadError = error
    }

    interface ProgressCallback {
        fun onProgress(completedTiles: Int, totalTiles: Int, fraction: Float)
    }

    external fun nativeIsNcnnLinked(): Boolean

    external fun nativeGetVulkanDeviceInfo(): String

    external fun nativeDrainDiagnosticLogs(): Array<String>

    external fun nativeCreate(preferVulkan: Boolean): Long

    external fun nativeGetBackendInfo(handle: Long): String

    external fun nativeIsUsingVulkan(handle: Long): Boolean

    external fun nativeSetForceFp32(handle: Long, forceFp32: Boolean)

    external fun nativeDidFallbackToFp32(handle: Long): Boolean

    external fun nativeLoadModelFromAssets(
        handle: Long,
        assetManager: AssetManager,
        paramAssetPath: String,
        binAssetPath: String
    ): Int

    external fun nativeLoadModelFromFiles(
        handle: Long,
        paramFilePath: String,
        binFilePath: String
    ): Int

    external fun nativeUpscaleBitmap(
        handle: Long,
        inputBitmap: Bitmap,
        outputBitmap: Bitmap,
        tileSize: Int,
        tilePad: Int,
        blendOriginalPercent: Int,
        progressCallback: ProgressCallback?
    ): Int

    external fun nativeResetCancel(handle: Long)

    external fun nativeCancel(handle: Long)

    external fun nativeRelease(handle: Long)
}
