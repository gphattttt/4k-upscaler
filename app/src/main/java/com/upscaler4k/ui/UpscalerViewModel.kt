package com.upscaler4k.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.upscaler4k.diagnostics.DiagnosticsLogger
import com.upscaler4k.diagnostics.DiagnosticsReportBuilder
import com.upscaler4k.engine.NcnnUpscalerEngine
import com.upscaler4k.engine.UpscaleConfig
import com.upscaler4k.engine.UpscaleProgress
import com.upscaler4k.io.ImageLoader
import com.upscaler4k.io.MediaStoreSaver
import com.upscaler4k.model.MAX_OUTPUT_EDGE
import com.upscaler4k.model.MAX_OUTPUT_PIXELS
import com.upscaler4k.model.ModelCategory
import com.upscaler4k.model.ModelManager
import com.upscaler4k.model.SaveFormat
import com.upscaler4k.model.ScaleTarget
import com.upscaler4k.model.computeTargetDimensions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

class UpscalerViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val modelManager = ModelManager(appContext)
    private val engine = NcnnUpscalerEngine(appContext)

    private val _uiState = MutableStateFlow(
        UpscalerUiState(
            engineName = engine.name,
            isNcnnLinked = engine.isNcnnLinked
        )
    )
    val uiState: StateFlow<UpscalerUiState> = _uiState.asStateFlow()

    private val runIdCounter = AtomicLong(0L)

    @Volatile
    private var activeRunId: Long = 0L

    private var activeLoadJob: Job? = null
    private var activeUpscaleJob: Job? = null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            ImageLoader.cleanupCacheDir(appContext)
        }
        refreshModels()
    }

    private fun refreshModels(selectModelId: String? = null) {
        viewModelScope.launch {
            val loaded = modelManager.loadModels()
            _uiState.update { state ->
                val targetId = when {
                    selectModelId != null && loaded.any { it.spec.id == selectModelId } -> selectModelId
                    state.selectedModelId != null && loaded.any { it.spec.id == state.selectedModelId } -> state.selectedModelId
                    else -> loaded.firstOrNull()?.spec?.id
                }
                val chosenTile = loaded.find { it.spec.id == targetId }?.spec?.tileSize
                val syncedTile = if (state.selectedModelId == null && chosenTile in SUPPORTED_TILE_SIZES) {
                    chosenTile ?: state.tileSize
                } else {
                    state.tileSize
                }
                state.copy(
                    models = loaded,
                    selectedModelId = targetId,
                    tileSize = syncedTile,
                    engineName = engine.name
                )
            }
        }
    }

    fun onImagePicked(uri: Uri) {
        activeLoadJob?.cancel()
        cancelUpscale(silent = true)
        activeLoadJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoadingImage = true,
                    errorMessage = null,
                    statusMessage = null,
                    imageNotice = null
                )
            }
            try {
                val loaded = ImageLoader.loadFromUri(appContext, uri)
                _uiState.update { state ->
                    val modelScale = state.selectedModel?.spec?.scale ?: 4
                    val (projW, projH) = computeTargetDimensions(
                        srcWidth = loaded.width,
                        srcHeight = loaded.height,
                        target = state.scaleTarget,
                        modelScale = modelScale
                    )
                    val exceeds = projW > MAX_OUTPUT_EDGE ||
                        projH > MAX_OUTPUT_EDGE ||
                        projW.toLong() * projH.toLong() > MAX_OUTPUT_PIXELS
                    val adjustedTarget = if (exceeds && state.scaleTarget != ScaleTarget.FIT_4K) {
                        ScaleTarget.FIT_4K
                    } else {
                        state.scaleTarget
                    }

                    val noticeParts = buildList {
                        if (loaded.wasDownscaledOnLoad) {
                            add(
                                "Ảnh gốc ${loaded.originalWidth}×${loaded.originalHeight} quá lớn — đã tự thu gọn về ${loaded.width}×${loaded.height} để tránh tràn RAM."
                            )
                        }
                        if (adjustedTarget != state.scaleTarget) {
                            add(
                                "Đầu ra ${state.scaleTarget.label} vượt giới hạn (${projW}×${projH}) — đã tự chuyển sang Fit 4K."
                            )
                        }
                    }

                    state.copy(
                        sourceImage = loaded,
                        resultBitmap = null,
                        previewResultBitmap = null,
                        lastElapsedMs = null,
                        scaleTarget = adjustedTarget,
                        isLoadingImage = false,
                        imageNotice = noticeParts.joinToString("\n").ifEmpty { null }
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                Log.e(TAG, "Load image failed (OOM)")
                DiagnosticsLogger.logError(event = "image_load_oom", throwable = e)
                _uiState.update {
                    it.copy(
                        isLoadingImage = false,
                        errorMessage = "Không mở được ảnh: ${formatExceptionDetail(e)}"
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Load image failed (${e.javaClass.simpleName})")
                DiagnosticsLogger.logError(event = "image_load_failed", throwable = e)
                _uiState.update {
                    it.copy(
                        isLoadingImage = false,
                        errorMessage = "Không mở được ảnh: ${formatExceptionDetail(e)}"
                    )
                }
            }
        }
    }

    fun onPickerError(message: String) {
        DiagnosticsLogger.logError(event = "picker_error", detail = "photo/document picker failed")
        _uiState.update { it.copy(errorMessage = message) }
    }

    fun onSelectModel(modelId: String) {
        _uiState.update { state ->
            val model = state.models.find { it.spec.id == modelId } ?: return@update state
            val newTile = if (model.spec.tileSize in SUPPORTED_TILE_SIZES) {
                model.spec.tileSize
            } else {
                state.tileSize
            }
            state.copy(
                selectedModelId = modelId,
                tileSize = newTile
            )
        }
    }

    fun onSelectScaleTarget(target: ScaleTarget) {
        _uiState.update { it.copy(scaleTarget = target) }
    }

    fun onSelectTileSize(tileSize: Int) {
        _uiState.update { it.copy(tileSize = tileSize) }
    }

    fun onBlendChange(percent: Int) {
        _uiState.update { it.copy(blendOriginalPercent = percent.coerceIn(0, 100)) }
    }

    fun onSelectSaveFormat(format: SaveFormat) {
        _uiState.update { it.copy(saveFormat = format) }
    }

    fun dismissImageNotice() {
        _uiState.update { it.copy(imageNotice = null) }
    }

    fun startUpscale() {
        val snapshot = _uiState.value
        val source = snapshot.sourceImage
        if (source == null) {
            _uiState.update { it.copy(errorMessage = "Vui lòng chọn ảnh trước.") }
            return
        }
        val modelEntry = snapshot.selectedModel
        if (modelEntry == null) {
            _uiState.update { it.copy(errorMessage = "Chưa có model nào được cấu hình.") }
            return
        }
        if (snapshot.isProcessing) return

        val previousJob = activeUpscaleJob
        val myRunId = runIdCounter.incrementAndGet()
        activeRunId = myRunId

        val config = UpscaleConfig(
            model = modelEntry.spec,
            scaleTarget = snapshot.scaleTarget,
            tileSize = snapshot.tileSize,
            tilePad = modelEntry.spec.tilePad,
            blendOriginalPercent = snapshot.blendOriginalPercent
        )

        activeUpscaleJob = viewModelScope.launch {
            // Release previous result/preview references before allocating the new output Bitmap and NCNN buffers.
            _uiState.update {
                it.copy(
                    isProcessing = true,
                    isCancelling = false,
                    resultBitmap = null,
                    previewResultBitmap = null,
                    lastElapsedMs = null,
                    progress = UpscaleProgress(0f, 0, 0, "Đang kiểm tra model..."),
                    errorMessage = null,
                    statusMessage = null
                )
            }
            try {
                if (previousJob != null) {
                    previousJob.cancelAndJoin()
                }
                if (activeRunId != myRunId || !isActive) {
                    return@launch
                }

                val (paramOk, binOk) = withContext(Dispatchers.IO) {
                    modelManager.checkModelFiles(modelEntry.spec, modelEntry.isCustom)
                }
                if (!paramOk || !binOk) {
                    refreshModels()
                    val missingDetail = when {
                        !paramOk && !binOk -> "Thiếu cả file .param và .bin"
                        !paramOk -> "Thiếu file .param"
                        else -> "Thiếu file .bin"
                    }
                    DiagnosticsLogger.logError(
                        event = "model_files_missing",
                        model = modelEntry.spec.displayName,
                        tileSize = snapshot.tileSize,
                        detail = missingDetail
                    )
                    if (activeRunId == myRunId) {
                        _uiState.update {
                            it.copy(
                                isProcessing = false,
                                isCancelling = false,
                                progress = UpscaleProgress(0f, 0, 0, ""),
                                errorMessage = "$missingDetail của model '${modelEntry.spec.displayName}'. Vui lòng kiểm tra lại hoặc chọn model khác."
                            )
                        }
                    }
                    return@launch
                }

                val (outW, outH) = computeTargetDimensions(
                    srcWidth = source.width,
                    srcHeight = source.height,
                    target = config.scaleTarget,
                    modelScale = modelEntry.spec.scale
                )
                if (outW > MAX_OUTPUT_EDGE || outH > MAX_OUTPUT_EDGE || outW.toLong() * outH.toLong() > MAX_OUTPUT_PIXELS) {
                    if (activeRunId == myRunId) {
                        _uiState.update {
                            it.copy(
                                isProcessing = false,
                                isCancelling = false,
                                progress = UpscaleProgress(0f, 0, 0, ""),
                                errorMessage = "Ảnh đầu ra quá lớn (${outW}×${outH}). Hãy chọn Fit 4K hoặc 2x."
                            )
                        }
                    }
                    return@launch
                }

                _uiState.update { state ->
                    if (activeRunId == myRunId && state.isProcessing) {
                        state.copy(progress = UpscaleProgress(0f, 0, 0, "Đang khởi tạo..."))
                    } else {
                        state
                    }
                }

                val result = engine.upscale(
                    source = source.bitmap,
                    config = config,
                    onProgress = { progress ->
                        if (activeRunId == myRunId) {
                            _uiState.update { state ->
                                if (activeRunId == myRunId && state.isProcessing && !state.isCancelling) {
                                    state.copy(progress = progress)
                                } else {
                                    state
                                }
                            }
                        }
                    }
                )

                var unpublishedResult: Bitmap? = result.bitmap
                var unpublishedPreview: Bitmap? = null
                try {
                    if (activeRunId != myRunId || !isActive) {
                        return@launch
                    }

                    val previewBitmap = withContext(Dispatchers.Default) {
                        buildSafePreviewBitmap(result.bitmap)
                    }
                    if (previewBitmap !== result.bitmap) {
                        unpublishedPreview = previewBitmap
                    }

                    if (activeRunId != myRunId || !isActive) {
                        return@launch
                    }

                    val cpuFallbackNotice = if (result.engineName == NcnnUpscalerEngine.CPU_FALLBACK_BACKEND_INFO) {
                        "Thiết bị không hỗ trợ Vulkan hoặc GPU gặp lỗi — đã tự động chuyển sang chạy CPU."
                    } else {
                        null
                    }

                    unpublishedResult = null
                    unpublishedPreview = null
                    _uiState.update { state ->
                        val mergedNotice = cpuFallbackNotice ?: state.imageNotice
                        state.copy(
                            isProcessing = false,
                            isCancelling = false,
                            resultBitmap = result.bitmap,
                            previewResultBitmap = previewBitmap,
                            lastElapsedMs = result.elapsedMs,
                            engineName = result.engineName,
                            imageNotice = mergedNotice,
                            progress = UpscaleProgress(
                                1f,
                                state.progress.totalTiles,
                                state.progress.totalTiles,
                                "Hoàn tất"
                            ),
                            statusMessage = "Xong (${result.outputWidth}×${result.outputHeight}) • ${formatElapsed(result.elapsedMs)}"
                        )
                    }
                } finally {
                    val strayPreview = unpublishedPreview
                    if (strayPreview != null && !strayPreview.isRecycled) {
                        strayPreview.recycle()
                    }
                    val strayResult = unpublishedResult
                    if (strayResult != null && !strayResult.isRecycled) {
                        strayResult.recycle()
                    }
                }
            } catch (_: CancellationException) {
                if (activeRunId == myRunId) {
                    _uiState.update {
                        it.copy(
                            isProcessing = false,
                            isCancelling = false,
                            progress = UpscaleProgress(0f, 0, 0, ""),
                            statusMessage = "Đã hủy xử lý"
                        )
                    }
                }
            } catch (e: OutOfMemoryError) {
                DiagnosticsLogger.logError(
                    event = "upscale_oom",
                    model = modelEntry.spec.displayName,
                    tileSize = snapshot.tileSize,
                    backendMode = DiagnosticsLogger.normalizeBackendMode(engine.name),
                    throwable = e
                )
                if (activeRunId == myRunId) {
                    _uiState.update {
                        it.copy(
                            isProcessing = false,
                            isCancelling = false,
                            progress = UpscaleProgress(0f, 0, 0, ""),
                            errorMessage = "Không đủ bộ nhớ để xuất ảnh. Hãy chọn Fit 4K hoặc 2x."
                        )
                    }
                }
            } catch (e: Exception) {
                if (activeRunId == myRunId) {
                    _uiState.update {
                        it.copy(
                            isProcessing = false,
                            isCancelling = false,
                            engineName = engine.name,
                            progress = UpscaleProgress(0f, 0, 0, ""),
                            errorMessage = e.message ?: "Xử lý ảnh thất bại."
                        )
                    }
                }
            } finally {
                if (activeRunId == myRunId) {
                    activeUpscaleJob = null
                }
            }
        }
    }

    fun cancelUpscale(silent: Boolean = false) {
        if (activeUpscaleJob == null && !_uiState.value.isProcessing) return
        if (silent) {
            activeRunId = runIdCounter.incrementAndGet()
            engine.cancel()
            activeUpscaleJob?.cancel()
            activeUpscaleJob = null
            _uiState.update {
                it.copy(
                    isProcessing = false,
                    isCancelling = false,
                    progress = UpscaleProgress(0f, 0, 0, "")
                )
            }
        } else {
            _uiState.update { state ->
                if (state.isProcessing) {
                    state.copy(
                        isCancelling = true,
                        progress = state.progress.copy(message = "Đang hủy...")
                    )
                } else {
                    state
                }
            }
            engine.cancel()
            activeUpscaleJob?.cancel()
        }
    }

    fun saveResult() {
        val snapshot = _uiState.value
        val result = snapshot.resultBitmap ?: return
        if (snapshot.isSaving) return
        val baseName = snapshot.sourceImage?.displayName ?: "image"

        viewModelScope.launch {
            _uiState.update { it.copy(isSaving = true, errorMessage = null, statusMessage = null) }
            try {
                val info = MediaStoreSaver.saveBitmap(
                    context = appContext,
                    bitmap = result,
                    baseName = baseName,
                    format = snapshot.saveFormat
                )
                _uiState.update {
                    it.copy(
                        isSaving = false,
                        statusMessage = "Đã lưu: ${info.displayName} vào ${info.relativePath}"
                    )
                }
            } catch (e: OutOfMemoryError) {
                DiagnosticsLogger.logError(event = "save_image_oom", throwable = e)
                _uiState.update {
                    it.copy(
                        isSaving = false,
                        errorMessage = "Không đủ RAM để nén lưu ảnh. Hãy thử chọn JPEG 95%."
                    )
                }
            } catch (e: Exception) {
                DiagnosticsLogger.logError(event = "save_image_failed", throwable = e)
                _uiState.update {
                    it.copy(
                        isSaving = false,
                        errorMessage = "Lưu ảnh thất bại: ${e.message ?: "lỗi không xác định"}"
                    )
                }
            }
        }
    }

    fun importCustomModel(
        displayName: String,
        category: ModelCategory,
        scale: Int,
        tileSize: Int,
        tilePad: Int,
        paramUri: Uri,
        binUri: Uri
    ) {
        viewModelScope.launch {
            _uiState.update { it.copy(isImportingModel = true, errorMessage = null, statusMessage = null) }
            try {
                val entry = modelManager.importModel(
                    displayName = displayName,
                    category = category,
                    scale = scale,
                    tileSize = tileSize,
                    tilePad = tilePad,
                    paramUri = paramUri,
                    binUri = binUri
                )
                refreshModels(selectModelId = entry.spec.id)
                _uiState.update {
                    it.copy(
                        isImportingModel = false,
                        tileSize = if (entry.spec.tileSize in SUPPORTED_TILE_SIZES) entry.spec.tileSize else it.tileSize,
                        statusMessage = "Đã thêm model: ${entry.spec.displayName}"
                    )
                }
            } catch (e: Exception) {
                DiagnosticsLogger.logError(
                    event = "import_model_failed",
                    model = displayName,
                    tileSize = tileSize,
                    throwable = e
                )
                _uiState.update {
                    it.copy(
                        isImportingModel = false,
                        errorMessage = "Không thể nhập model: ${e.message ?: "lỗi không xác định"}"
                    )
                }
            }
        }
    }

    fun deleteCustomModel(modelId: String) {
        if (_uiState.value.isProcessing) {
            _uiState.update { it.copy(errorMessage = "Không thể xóa model khi đang xử lý ảnh.") }
            return
        }
        viewModelScope.launch {
            try {
                val deletedSpec = modelManager.deleteCustomModel(modelId)
                if (deletedSpec != null) {
                    engine.clearModelCacheIfMatches(deletedSpec.paramPath, deletedSpec.binPath)
                    refreshModels()
                    _uiState.update {
                        it.copy(
                            engineName = engine.name,
                            statusMessage = "Đã xóa model tùy chỉnh: ${deletedSpec.displayName}"
                        )
                    }
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(errorMessage = "Không xóa được model: ${e.message ?: "lỗi không xác định"}")
                }
            }
        }
    }

    fun clearMessages() {
        _uiState.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    suspend fun buildDiagnosticsReport(): String = withContext(Dispatchers.Default) {
        engine.drainNativeDiagnostics()
        DiagnosticsReportBuilder.buildReport(
            context = appContext,
            currentBackendInfo = engine.name,
            vulkanDeviceInfo = engine.getVulkanDeviceInfo()
        )
    }

    override fun onCleared() {
        activeRunId = runIdCounter.incrementAndGet()
        activeLoadJob?.cancel()
        activeUpscaleJob?.cancel()
        engine.release()
        Thread(
            { ImageLoader.cleanupCacheDir(appContext) },
            "upscaler-cache-cleanup"
        ).apply {
            isDaemon = true
            start()
        }
        super.onCleared()
    }

    private fun buildSafePreviewBitmap(source: Bitmap): Bitmap {
        val maxEdge = maxOf(source.width, source.height)
        if (source.byteCount <= MAX_PREVIEW_BYTES && maxEdge <= MAX_DIRECT_PREVIEW_EDGE) {
            return source
        }
        val candidates = listOf(DOWNSCALED_PREVIEW_EDGE, FALLBACK_PREVIEW_EDGE)
        for (limitEdge in candidates) {
            val scale = (limitEdge.toFloat() / maxEdge.toFloat()).coerceAtMost(1f)
            val targetW = (source.width * scale).roundToInt().coerceAtLeast(1)
            val targetH = (source.height * scale).roundToInt().coerceAtLeast(1)
            try {
                val preview = Bitmap.createBitmap(
                    targetW,
                    targetH,
                    Bitmap.Config.ARGB_8888,
                    source.hasAlpha(),
                    ColorSpace.get(ColorSpace.Named.SRGB)
                )
                val canvas = Canvas(preview)
                canvas.drawBitmap(
                    source,
                    null,
                    Rect(0, 0, targetW, targetH),
                    Paint(Paint.FILTER_BITMAP_FLAG)
                )
                return preview
            } catch (_: OutOfMemoryError) {
                // Retry with smaller preview edge
            }
        }
        return source
    }

    private fun formatElapsed(ms: Long): String {
        return if (ms < 1000L) "${ms}ms" else String.format(Locale.US, "%.2fs", ms / 1000f)
    }

    private fun formatExceptionDetail(error: Throwable): String {
        val message = error.message?.takeIf { it.isNotBlank() } ?: "không có thông điệp"
        return "${error.javaClass.simpleName}: $message"
    }

    companion object {
        private const val TAG = "Upscaler4K"
        val SUPPORTED_TILE_SIZES = listOf(200, 256, 400)
        private const val MAX_DIRECT_PREVIEW_EDGE = 4096
        private const val DOWNSCALED_PREVIEW_EDGE = 2560
        private const val FALLBACK_PREVIEW_EDGE = 1600
        private const val MAX_PREVIEW_BYTES = 64 * 1024 * 1024
    }
}
