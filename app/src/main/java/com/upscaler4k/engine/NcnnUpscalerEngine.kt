package com.upscaler4k.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ColorSpace
import android.os.Looper
import com.upscaler4k.diagnostics.DiagnosticsLogger
import com.upscaler4k.model.LARGE_OUTPUT_WARNING_PIXELS
import com.upscaler4k.model.MAX_OUTPUT_EDGE
import com.upscaler4k.model.MAX_OUTPUT_PIXELS
import com.upscaler4k.model.ModelManager
import com.upscaler4k.model.ModelSpec
import com.upscaler4k.model.computeTargetDimensions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

class NcnnUpscalerEngine(
    context: Context,
    private val preferVulkan: Boolean = true
) : UpscalerEngine {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val rememberedFp32Models = ConcurrentHashMap.newKeySet<String>().apply {
        prefs.getStringSet(KEY_FP32_MODELS, emptySet())?.let { addAll(it) }
    }
    private val cancelled = AtomicBoolean(false)
    private val executionLock = ReentrantLock()
    private val handleLock = Any()

    private var nativeHandle: Long = 0L
    private var isBusy: Boolean = false
    private var isReleased: Boolean = false

    @Volatile
    private var forceCpuFallback: Boolean = false

    @Volatile
    private var loadedParamPath: String? = null

    @Volatile
    private var loadedBinPath: String? = null

    @Volatile
    private var loadedHandle: Long = 0L

    @Volatile
    private var loadedForceFp32: Boolean = false

    @Volatile
    private var cachedBackendInfo: String = initialBackendInfo()

    override val isMock: Boolean = false

    val isNcnnLinked: Boolean
        get() = NcnnNativeBridge.isLibraryLoaded && runCatching {
            NcnnNativeBridge.nativeIsNcnnLinked()
        }.getOrDefault(false)

    fun getVulkanDeviceInfo(): String {
        if (!NcnnNativeBridge.isLibraryLoaded) {
            return "Thư viện JNI chưa tải được"
        }
        return runCatching {
            NcnnNativeBridge.nativeGetVulkanDeviceInfo()
        }.getOrElse { error ->
            "Lỗi đọc GPU Vulkan (${error.javaClass.simpleName})"
        }
    }

    fun drainNativeDiagnostics() {
        if (!NcnnNativeBridge.isLibraryLoaded) return
        val lines = runCatching { NcnnNativeBridge.nativeDrainDiagnosticLogs() }.getOrNull() ?: return
        for (line in lines) {
            if (!line.isNullOrBlank()) {
                DiagnosticsLogger.logNativeLine(line)
            }
        }
    }

    override val name: String
        get() = if (!NcnnNativeBridge.isLibraryLoaded) {
            "NCNN JNI chưa tải được"
        } else {
            cachedBackendInfo
        }

    override suspend fun upscale(
        source: Bitmap,
        config: UpscaleConfig,
        onProgress: (UpscaleProgress) -> Unit
    ): UpscaleResult = withContext(Dispatchers.Default) {
        if (!NcnnNativeBridge.isLibraryLoaded) {
            throw IllegalStateException(
                "Không thể tải thư viện native upscaler4k_jni: ${NcnnNativeBridge.loadError?.message ?: "lỗi không xác định"}"
            )
        }
        if (!NcnnNativeBridge.nativeIsNcnnLinked()) {
            throw IllegalStateException(
                "Chưa liên kết thư viện NCNN Android Vulkan (arm64-v8a). " +
                    "Hãy chép gói prebuilt vào thư mục $NCNN_PREBUILT_HINT_PATH rồi build lại."
            )
        }
        if (source.isRecycled) {
            throw IllegalStateException("Ảnh nguồn không còn hợp lệ (đã bị giải phóng bộ nhớ).")
        }

        val srcW = source.width
        val srcH = source.height
        val (outW, outH) = computeTargetDimensions(
            srcWidth = srcW,
            srcHeight = srcH,
            target = config.scaleTarget,
            modelScale = config.model.scale
        )

        if (outW > MAX_OUTPUT_EDGE || outH > MAX_OUTPUT_EDGE || outW.toLong() * outH.toLong() > MAX_OUTPUT_PIXELS) {
            throw IllegalArgumentException(
                "Ảnh đầu ra quá lớn (${outW}×${outH}, giới hạn tối đa ${MAX_OUTPUT_EDGE}px / ${MAX_OUTPUT_PIXELS / 1_000_000L}MP). " +
                    "Hãy chọn Fit 4K hoặc 2x."
            )
        }

        val tileSize = config.tileSize.coerceIn(64, 1024)
        val tilePad = config.tilePad.coerceIn(1, 64)
        val blendOriginalPercent = config.blendOriginalPercent.coerceIn(0, 100)
        val coroutineContext = currentCoroutineContext()
        val startNs = System.nanoTime()
        val modelLabel = config.model.displayName

        cancelled.set(false)
        DiagnosticsLogger.logEvent(
            event = "upscale_start",
            model = modelLabel,
            tileSize = tileSize,
            backendMode = DiagnosticsLogger.normalizeBackendMode(cachedBackendInfo)
        )

        executionLock.lock()
        var pendingReleaseHandle = 0L
        var tempInputBitmap: Bitmap? = null
        var outputBitmap: Bitmap? = null
        var lastNativeStatus: Int? = null
        try {
            synchronized(handleLock) {
                if (isReleased) {
                    throw CancellationException("Phiên xử lý đã đóng")
                }
                isBusy = true
            }

            var activeHandle = ensureSessionLocked()
            NcnnNativeBridge.nativeResetCancel(activeHandle)

            if (cancelled.get() || !coroutineContext.isActive) {
                throw CancellationException("Đã hủy xử lý")
            }

            ensureModelLoadedLocked(activeHandle, config.model)

            if (cancelled.get() || !coroutineContext.isActive) {
                throw CancellationException("Đã hủy xử lý")
            }

            val inputBitmap = if (source.config == Bitmap.Config.ARGB_8888 && source.colorSpace?.isSrgb != false) {
                source
            } else {
                val copy = try {
                    source.copy(Bitmap.Config.ARGB_8888, false)
                } catch (_: OutOfMemoryError) {
                    throw IllegalStateException("Không đủ bộ nhớ để chuẩn bị ảnh đầu vào.")
                } ?: throw IllegalStateException("Không thể chuyển ảnh sang định dạng ARGB_8888.")
                tempInputBitmap = copy
                copy
            }

            outputBitmap = try {
                Bitmap.createBitmap(
                    outW,
                    outH,
                    Bitmap.Config.ARGB_8888,
                    inputBitmap.hasAlpha(),
                    ColorSpace.get(ColorSpace.Named.SRGB)
                )
            } catch (_: OutOfMemoryError) {
                val hint = if (outW.toLong() * outH.toLong() > LARGE_OUTPUT_WARNING_PIXELS) {
                    "Hãy chọn Fit 4K hoặc 2x."
                } else {
                    "Hãy đóng bớt ứng dụng chạy nền rồi thử lại."
                }
                throw IllegalStateException("Không đủ RAM để cấp phát ảnh đầu ra (${outW}×${outH}). $hint")
            }

            fun makeProgressCallback(handleForCancel: Long): NcnnNativeBridge.ProgressCallback {
                return object : NcnnNativeBridge.ProgressCallback {
                    override fun onProgress(completedTiles: Int, totalTiles: Int, fraction: Float) {
                        if (cancelled.get() || !coroutineContext.isActive) {
                            NcnnNativeBridge.nativeCancel(handleForCancel)
                            return
                        }
                        val message = if (completedTiles == 0) {
                            val backendNow = readBackendInfoSafe(handleForCancel)
                            cachedBackendInfo = backendNow
                            when {
                                preferVulkan && !isHandleUsingVulkan(handleForCancel) ->
                                    "Vulkan lỗi — tự chạy lại bằng CPU ($totalTiles ô)..."
                                didHandleFallbackToFp32(handleForCancel) ->
                                    "Tràn FP16 — tự chạy lại bằng Vulkan FP32 ($totalTiles ô)..."
                                else ->
                                    "Chuẩn bị $totalTiles ô (${tileSize}px)..."
                            }
                        } else {
                            "Ô $completedTiles/$totalTiles"
                        }
                        onProgress(
                            UpscaleProgress(
                                fraction = fraction.coerceIn(0f, 1f),
                                completedTiles = completedTiles,
                                totalTiles = totalTiles,
                                message = message
                            )
                        )
                    }
                }
            }

            var status = NcnnNativeBridge.nativeUpscaleBitmap(
                handle = activeHandle,
                inputBitmap = inputBitmap,
                outputBitmap = outputBitmap,
                tileSize = tileSize,
                tilePad = tilePad,
                blendOriginalPercent = blendOriginalPercent,
                progressCallback = makeProgressCallback(activeHandle)
            )
            lastNativeStatus = status
            drainNativeDiagnostics()

            val canFallbackToCpu = status == NcnnNativeBridge.ERR_INFERENCE_FAILED &&
                !cancelled.get() &&
                coroutineContext.isActive &&
                preferVulkan &&
                isHandleUsingVulkan(activeHandle)

            if (canFallbackToCpu) {
                forceCpuFallback = true
                DiagnosticsLogger.logEvent(
                    event = "fallback_cpu_session",
                    model = modelLabel,
                    tileSize = tileSize,
                    backendMode = "CPU fallback",
                    ret = status
                )
                onProgress(
                    UpscaleProgress(
                        fraction = 0f,
                        completedTiles = 0,
                        totalTiles = 0,
                        message = "Vulkan lỗi — tự động chuyển sang CPU..."
                    )
                )

                activeHandle = recreateCpuSessionLocked()
                NcnnNativeBridge.nativeResetCancel(activeHandle)
                ensureModelLoadedLocked(activeHandle, config.model)

                if (cancelled.get() || !coroutineContext.isActive) {
                    throw CancellationException("Đã hủy xử lý")
                }

                outputBitmap.eraseColor(
                    if (outputBitmap.hasAlpha()) Color.TRANSPARENT else Color.BLACK
                )
                status = NcnnNativeBridge.nativeUpscaleBitmap(
                    handle = activeHandle,
                    inputBitmap = inputBitmap,
                    outputBitmap = outputBitmap,
                    tileSize = tileSize,
                    tilePad = tilePad,
                    blendOriginalPercent = blendOriginalPercent,
                    progressCallback = makeProgressCallback(activeHandle)
                )
                lastNativeStatus = status
                drainNativeDiagnostics()
            }

            if (didHandleFallbackToFp32(activeHandle)) {
                rememberModelNeedsFp32(config.model)
                loadedForceFp32 = true
            }

            when (status) {
                NcnnNativeBridge.STATUS_OK -> {
                    if (cancelled.get() || !coroutineContext.isActive) {
                        throw CancellationException("Đã hủy xử lý")
                    }
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    val backendName = readBackendInfoSafe(activeHandle)
                    cachedBackendInfo = backendName
                    DiagnosticsLogger.logEvent(
                        event = "upscale_done",
                        model = modelLabel,
                        tileSize = tileSize,
                        backendMode = DiagnosticsLogger.normalizeBackendMode(backendName),
                        ret = status,
                        detail = "elapsed=${elapsedMs}ms"
                    )
                    val readyBitmap = outputBitmap
                    outputBitmap = null
                    UpscaleResult(
                        bitmap = readyBitmap,
                        elapsedMs = elapsedMs,
                        engineName = backendName,
                        outputWidth = outW,
                        outputHeight = outH
                    )
                }

                NcnnNativeBridge.STATUS_CANCELLED -> {
                    throw CancellationException("Đã hủy xử lý")
                }

                NcnnNativeBridge.ERR_NCNN_NOT_LINKED -> {
                    throw IllegalStateException(
                        "Chưa liên kết thư viện NCNN Android Vulkan (arm64-v8a). " +
                            "Hãy chép gói prebuilt vào thư mục $NCNN_PREBUILT_HINT_PATH rồi build lại."
                    )
                }

                NcnnNativeBridge.ERR_OUT_OF_MEMORY,
                NcnnNativeBridge.ERR_INFERENCE_FAILED -> {
                    clearLoadedModelState()
                    throw IllegalStateException(describeNativeError(status, config.model.displayName))
                }

                else -> {
                    throw IllegalStateException(describeNativeError(status, config.model.displayName))
                }
            }
        } catch (t: Throwable) {
            drainNativeDiagnostics()
            val modeNow = DiagnosticsLogger.normalizeBackendMode(cachedBackendInfo)
            if (t is CancellationException) {
                DiagnosticsLogger.logEvent(
                    event = "upscale_cancelled",
                    model = modelLabel,
                    tileSize = tileSize,
                    backendMode = modeNow,
                    ret = lastNativeStatus ?: NcnnNativeBridge.STATUS_CANCELLED
                )
            } else {
                DiagnosticsLogger.logError(
                    event = "upscale_failed",
                    model = modelLabel,
                    tileSize = tileSize,
                    backendMode = modeNow,
                    ret = lastNativeStatus,
                    throwable = t
                )
            }
            val created = outputBitmap
            if (created != null && !created.isRecycled) {
                created.recycle()
            }
            throw t
        } finally {
            drainNativeDiagnostics()
            val temp = tempInputBitmap
            if (temp != null && !temp.isRecycled) {
                temp.recycle()
            }
            synchronized(handleLock) {
                isBusy = false
                if (isReleased && nativeHandle != 0L) {
                    pendingReleaseHandle = nativeHandle
                    nativeHandle = 0L
                    clearLoadedModelState()
                }
            }
            executionLock.unlock()
            if (pendingReleaseHandle != 0L && NcnnNativeBridge.isLibraryLoaded) {
                runCatching { NcnnNativeBridge.nativeRelease(pendingReleaseHandle) }
            }
        }
    }

    override fun cancel() {
        cancelled.set(true)
        synchronized(handleLock) {
            val handle = nativeHandle
            if (handle != 0L && NcnnNativeBridge.isLibraryLoaded) {
                NcnnNativeBridge.nativeCancel(handle)
            }
        }
    }

    fun clearModelCacheIfMatches(paramPath: String, binPath: String) {
        forgetModelFp32(paramPath, binPath)
        var handleToRelease = 0L
        synchronized(handleLock) {
            if (loadedParamPath == paramPath || loadedBinPath == binPath) {
                clearLoadedModelState()
                if (!isBusy && nativeHandle != 0L) {
                    handleToRelease = nativeHandle
                    nativeHandle = 0L
                }
            }
        }
        if (handleToRelease != 0L && NcnnNativeBridge.isLibraryLoaded) {
            releaseHandleOffMainThread(handleToRelease)
        }
    }

    override fun release() {
        cancelled.set(true)
        var handleToRelease = 0L
        synchronized(handleLock) {
            isReleased = true
            val handle = nativeHandle
            if (handle != 0L && NcnnNativeBridge.isLibraryLoaded) {
                NcnnNativeBridge.nativeCancel(handle)
            }
            if (!isBusy && handle != 0L) {
                handleToRelease = handle
                nativeHandle = 0L
                clearLoadedModelState()
            }
        }
        if (handleToRelease != 0L && NcnnNativeBridge.isLibraryLoaded) {
            releaseHandleOffMainThread(handleToRelease)
        }
    }

    private fun releaseHandleOffMainThread(handle: Long) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Thread(
                { runCatching { NcnnNativeBridge.nativeRelease(handle) } },
                "upscaler-native-release"
            ).apply {
                isDaemon = true
                start()
            }
        } else {
            runCatching { NcnnNativeBridge.nativeRelease(handle) }
        }
    }

    private fun ensureSessionLocked(): Long {
        synchronized(handleLock) {
            if (isReleased) {
                throw CancellationException("Phiên xử lý đã đóng")
            }
            val existing = nativeHandle
            if (existing != 0L) {
                return existing
            }
        }

        val requestVulkan = preferVulkan && !forceCpuFallback
        val created = NcnnNativeBridge.nativeCreate(requestVulkan)
        drainNativeDiagnostics()
        if (created == 0L) {
            throw IllegalStateException("Không thể khởi tạo phiên xử lý native NCNN.")
        }

        val backendInfo = readBackendInfoSafe(created)
        synchronized(handleLock) {
            if (isReleased) {
                runCatching { NcnnNativeBridge.nativeRelease(created) }
                throw CancellationException("Phiên xử lý đã đóng")
            }
            nativeHandle = created
            cachedBackendInfo = backendInfo
        }
        return created
    }

    private fun recreateCpuSessionLocked(): Long {
        var oldHandle = 0L
        synchronized(handleLock) {
            if (isReleased) {
                throw CancellationException("Phiên xử lý đã đóng")
            }
            oldHandle = nativeHandle
            nativeHandle = 0L
            clearLoadedModelState()
        }
        if (oldHandle != 0L) {
            runCatching { NcnnNativeBridge.nativeRelease(oldHandle) }
        }

        val cpuHandle = NcnnNativeBridge.nativeCreate(false)
        if (cpuHandle == 0L) {
            throw IllegalStateException("Vulkan gặp lỗi và không thể khởi tạo phiên CPU dự phòng.")
        }

        val fallbackLabel = CPU_FALLBACK_BACKEND_INFO
        synchronized(handleLock) {
            if (isReleased) {
                runCatching { NcnnNativeBridge.nativeRelease(cpuHandle) }
                throw CancellationException("Phiên xử lý đã đóng")
            }
            nativeHandle = cpuHandle
            cachedBackendInfo = fallbackLabel
        }
        return cpuHandle
    }

    private fun ensureModelLoadedLocked(handle: Long, spec: ModelSpec) {
        val isFilePath = File(spec.paramPath).isAbsolute
        val paramAvailable = if (isFilePath) {
            isSafeCustomModelFile(spec.paramPath, 1L, ModelManager.MAX_PARAM_SIZE_BYTES)
        } else {
            ModelManager.isSafeAssetPath(spec.paramPath) && assetExistsAndNonEmpty(spec.paramPath)
        }
        val binAvailable = if (isFilePath) {
            isSafeCustomModelFile(spec.binPath, ModelManager.MIN_BIN_SIZE_BYTES, ModelManager.MAX_BIN_SIZE_BYTES)
        } else {
            ModelManager.isSafeAssetPath(spec.binPath) && assetExistsAndNonEmpty(spec.binPath)
        }

        if (!paramAvailable || !binAvailable) {
            clearLoadedModelState()
            val missingDetail = when {
                !paramAvailable && !binAvailable -> "cả file .param và .bin"
                !paramAvailable -> "file .param"
                else -> "file .bin"
            }
            throw FileNotFoundException(
                "Thiếu hoặc không hợp lệ $missingDetail của model '${spec.displayName}'."
            )
        }

        val shouldForceFp32 = shouldUseFp32(spec)

        if (loadedHandle == handle &&
            loadedParamPath == spec.paramPath &&
            loadedBinPath == spec.binPath &&
            loadedForceFp32 == shouldForceFp32
        ) {
            return
        }

        NcnnNativeBridge.nativeSetForceFp32(handle, shouldForceFp32)

        val status = if (isFilePath) {
            NcnnNativeBridge.nativeLoadModelFromFiles(
                handle,
                File(spec.paramPath).canonicalPath,
                File(spec.binPath).canonicalPath
            )
        } else {
            NcnnNativeBridge.nativeLoadModelFromAssets(
                handle,
                appContext.assets,
                spec.paramPath,
                spec.binPath
            )
        }

        cachedBackendInfo = readBackendInfoSafe(handle)
        drainNativeDiagnostics()

        when (status) {
            NcnnNativeBridge.STATUS_OK -> {
                loadedHandle = handle
                loadedParamPath = spec.paramPath
                loadedBinPath = spec.binPath
                loadedForceFp32 = shouldForceFp32
                DiagnosticsLogger.logEvent(
                    event = "model_loaded",
                    model = spec.displayName,
                    backendMode = DiagnosticsLogger.normalizeBackendMode(cachedBackendInfo),
                    ret = status
                )
            }

            NcnnNativeBridge.STATUS_CANCELLED -> {
                clearLoadedModelState()
                throw CancellationException("Đã hủy khi nạp model")
            }

            else -> {
                clearLoadedModelState()
                DiagnosticsLogger.logError(
                    event = "model_load_failed",
                    model = spec.displayName,
                    backendMode = DiagnosticsLogger.normalizeBackendMode(cachedBackendInfo),
                    ret = status
                )
                throw IllegalStateException(describeNativeError(status, spec.displayName))
            }
        }
    }

    private fun clearLoadedModelState() {
        loadedHandle = 0L
        loadedParamPath = null
        loadedBinPath = null
        loadedForceFp32 = false
    }

    private fun modelStorageKey(paramPath: String, binPath: String): String = "$paramPath|$binPath"

    private fun shouldUseFp32(spec: ModelSpec): Boolean {
        return spec.forceFp32 || rememberedFp32Models.contains(modelStorageKey(spec.paramPath, spec.binPath))
    }

    private fun rememberModelNeedsFp32(spec: ModelSpec) {
        val key = modelStorageKey(spec.paramPath, spec.binPath)
        if (rememberedFp32Models.add(key)) {
            prefs.edit()
                .putStringSet(KEY_FP32_MODELS, rememberedFp32Models.toSet())
                .apply()
        }
    }

    private fun forgetModelFp32(paramPath: String, binPath: String) {
        val key = modelStorageKey(paramPath, binPath)
        if (rememberedFp32Models.remove(key)) {
            prefs.edit()
                .putStringSet(KEY_FP32_MODELS, rememberedFp32Models.toSet())
                .apply()
        }
    }

    private fun isHandleUsingVulkan(handle: Long): Boolean {
        return runCatching { NcnnNativeBridge.nativeIsUsingVulkan(handle) }.getOrDefault(false)
    }

    private fun didHandleFallbackToFp32(handle: Long): Boolean {
        return runCatching { NcnnNativeBridge.nativeDidFallbackToFp32(handle) }.getOrDefault(false)
    }

    private fun readBackendInfoSafe(handle: Long): String {
        val raw = runCatching { NcnnNativeBridge.nativeGetBackendInfo(handle) }.getOrNull()
        return if (preferVulkan && forceCpuFallback) {
            CPU_FALLBACK_BACKEND_INFO
        } else if (!raw.isNullOrBlank()) {
            raw
        } else {
            "NCNN + Vulkan (FP16)"
        }
    }

    private fun initialBackendInfo(): String {
        if (!NcnnNativeBridge.isLibraryLoaded) {
            return "NCNN JNI chưa tải được"
        }
        val linked = runCatching { NcnnNativeBridge.nativeIsNcnnLinked() }.getOrDefault(false)
        return if (linked) {
            if (preferVulkan) "NCNN + Vulkan (FP16)" else "NCNN + CPU (FP16)"
        } else {
            "NCNN chưa liên kết (thiếu prebuilt)"
        }
    }

    private fun isSafeCustomModelFile(path: String, minBytes: Long, maxBytes: Long): Boolean {
        return runCatching {
            val modelsRoot = File(appContext.filesDir, ModelManager.MODELS_DIR_NAME).canonicalPath
            val file = File(path)
            val canonical = file.canonicalPath
            canonical.startsWith(modelsRoot + File.separator) &&
                file.isFile &&
                file.length() in minBytes..maxBytes
        }.getOrDefault(false)
    }

    private fun assetExistsAndNonEmpty(path: String): Boolean {
        return try {
            appContext.assets.open(path).use { stream ->
                stream.read() != -1
            }
        } catch (_: FileNotFoundException) {
            false
        } catch (_: IOException) {
            false
        }
    }

    private fun describeNativeError(code: Int, modelName: String): String {
        return when (code) {
            NcnnNativeBridge.ERR_INVALID_ARGS -> "Tham số xử lý ảnh không hợp lệ."
            NcnnNativeBridge.ERR_NCNN_NOT_LINKED ->
                "Chưa liên kết thư viện NCNN Android Vulkan (arm64-v8a) tại $NCNN_PREBUILT_HINT_PATH."
            NcnnNativeBridge.ERR_MODEL_LOAD_FAILED ->
                "Không nạp được model '$modelName' (kiểm tra lại cặp file .param / .bin đúng định dạng NCNN)."
            NcnnNativeBridge.ERR_MODEL_NOT_LOADED -> "Model '$modelName' chưa được nạp."
            NcnnNativeBridge.ERR_BITMAP_LOCK_FAILED -> "Không khóa được bộ nhớ pixel Bitmap (cần ARGB_8888)."
            NcnnNativeBridge.ERR_OUT_OF_MEMORY ->
                "Không đủ bộ nhớ native khi xử lý ảnh. Hãy giảm Tile xuống 200px hoặc chọn Fit 4K / 2x."
            NcnnNativeBridge.ERR_INFERENCE_FAILED ->
                "Lỗi khi suy luận AI trên tile (có thể thiếu RAM hoặc driver GPU không tương thích)."
            else -> "Lỗi native không xác định (mã $code)."
        }
    }

    companion object {
        const val NCNN_PREBUILT_HINT_PATH = "app/src/main/cpp/ncnn/arm64-v8a/"
        const val CPU_FALLBACK_BACKEND_INFO = "NCNN + CPU (tự chuyển từ Vulkan)"
        private const val PREFS_NAME = "upscaler4k_engine_prefs"
        private const val KEY_FP32_MODELS = "fp32_overflow_models"
    }
}
