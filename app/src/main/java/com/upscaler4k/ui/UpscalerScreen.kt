package com.upscaler4k.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.upscaler4k.diagnostics.DiagnosticsReportBuilder
import com.upscaler4k.engine.NcnnUpscalerEngine
import com.upscaler4k.model.ModelCategory
import com.upscaler4k.model.SaveFormat
import com.upscaler4k.model.ScaleTarget
import com.upscaler4k.ui.components.AddModelDialog
import com.upscaler4k.ui.components.BeforeAfterCompare
import com.upscaler4k.ui.components.ModelPickerSheet
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpscalerScreen(
    viewModel: UpscalerViewModel
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val appVersionInfo = remember(context) { DiagnosticsReportBuilder.getAppVersionInfo(context) }

    var showModelSheet by rememberSaveable { mutableStateOf(false) }
    var showAddModelDialog by rememberSaveable { mutableStateOf(false) }
    var isCopyingDiagnostics by remember { mutableStateOf(false) }

    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            viewModel.onImagePicked(uri)
        }
    }

    val documentImagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.onImagePicked(uri)
        }
    }

    val launchDocumentPicker: () -> Unit = {
        try {
            documentImagePicker.launch(arrayOf("image/*"))
        } catch (e: Exception) {
            Log.e("Upscaler4K", "OpenDocument launch failed (${e.javaClass.simpleName})")
            viewModel.onPickerError("Không mở được trình chọn tệp: ${e.javaClass.simpleName}: ${e.message ?: "lỗi không xác định"}")
        }
    }

    val launchPhotoPicker: () -> Unit = {
        try {
            photoPicker.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        } catch (e: Exception) {
            Log.e("Upscaler4K", "PickVisualMedia launch failed (${e.javaClass.simpleName}), falling back to OpenDocument")
            launchDocumentPicker()
        }
    }

    DisposableEffect(state.isProcessing, context) {
        val window = context.findActivity()?.window
        if (state.isProcessing) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    LaunchedEffect(state.statusMessage, state.errorMessage) {
        val isError = state.errorMessage != null
        val message = state.errorMessage ?: state.statusMessage
        if (message != null) {
            snackbarHostState.showSnackbar(
                message = message,
                withDismissAction = isError,
                duration = if (isError) SnackbarDuration.Long else SnackbarDuration.Short
            )
            viewModel.clearMessages()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "Upscale 4K",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Offline • ${state.engineName}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                actions = {
                    if (state.sourceImage != null) {
                        TextButton(
                            onClick = launchPhotoPicker,
                            enabled = !state.isProcessing
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PhotoLibrary,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Đổi ảnh")
                        }
                        IconButton(
                            onClick = launchDocumentPicker,
                            enabled = !state.isProcessing
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.FolderOpen,
                                contentDescription = "Chọn ảnh từ tệp (OpenDocument)"
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. Preview Area
            PreviewCard(
                state = state,
                onPickImage = launchPhotoPicker,
                onPickDocumentImage = launchDocumentPicker,
                onCancel = { viewModel.cancelUpscale() }
            )

            if (!state.isNcnnLinked) {
                NcnnMissingBanner()
            }

            val notice = state.imageNotice
            if (notice != null) {
                ImageNoticeBanner(
                    message = notice,
                    onDismiss = { viewModel.dismissImageNotice() }
                )
            }

            // 2. Model AI selector card
            ModelSelectorCard(
                state = state,
                onOpenPicker = { showModelSheet = true },
                onQuickAdd = { showAddModelDialog = true }
            )

            val missingDesc = state.selectedModel?.missingFilesDescription
            if (missingDesc != null && state.selectedModel != null) {
                WarningBanner(
                    title = missingDesc,
                    message = "Model '${state.selectedModel?.spec?.displayName}' hiện chưa đủ file. Hãy chọn model khác hoặc nạp lại cặp .param / .bin."
                )
            }

            // 3. Output settings card
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    // Scale target
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Mức phóng to",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            val src = state.sourceImage
                            val target = state.targetDimensions
                            if (src != null && target != null) {
                                Text(
                                    text = "${src.width}×${src.height} → ${target.first}×${target.second}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (state.outputExceedsLimit) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    }
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ScaleTarget.entries.forEach { target ->
                                FilterChip(
                                    selected = state.scaleTarget == target,
                                    onClick = { viewModel.onSelectScaleTarget(target) },
                                    enabled = !state.isProcessing,
                                    label = { Text(target.label) }
                                )
                            }
                        }

                        val targetDims = state.targetDimensions
                        if (targetDims != null && state.outputExceedsLimit) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = Color(0xFF451A1A),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = "Kích thước ${targetDims.first}×${targetDims.second} vượt giới hạn an toàn RAM.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color(0xFFFECACA),
                                        modifier = Modifier.weight(1f)
                                    )
                                    TextButton(
                                        onClick = { viewModel.onSelectScaleTarget(ScaleTarget.FIT_4K) },
                                        enabled = !state.isProcessing
                                    ) {
                                        Text("Chuyển Fit 4K")
                                    }
                                }
                            }
                        } else if (targetDims != null && state.isLargeOutputWarning) {
                            Text(
                                text = "Lưu ý: Đầu ra ${targetDims.first}×${targetDims.second} khá lớn, có thể tốn nhiều RAM và thời gian xử lý.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFFBBF24)
                            )
                        }
                    }

                    // Tile size
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Kích thước ô (Tile)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            UpscalerViewModel.SUPPORTED_TILE_SIZES.forEach { size ->
                                FilterChip(
                                    selected = state.tileSize == size,
                                    onClick = { viewModel.onSelectTileSize(size) },
                                    enabled = !state.isProcessing,
                                    label = { Text("${size}px") }
                                )
                            }
                        }
                    }

                    // Blend original slider
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Trộn ảnh gốc",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "${state.blendOriginalPercent}%",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Text(
                            text = "Tăng nhẹ để da người và ảnh chụp tự nhiên hơn.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Slider(
                            value = state.blendOriginalPercent.toFloat(),
                            onValueChange = { viewModel.onBlendChange(it.roundToInt()) },
                            valueRange = 0f..100f,
                            enabled = !state.isProcessing
                        )
                    }
                }
            }

            // 4. Primary Action Button
            Button(
                onClick = { viewModel.startUpscale() },
                enabled = state.sourceImage != null &&
                    !state.isProcessing &&
                    !state.isLoadingImage &&
                    !state.outputExceedsLimit,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.AutoAwesome,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (state.resultBitmap == null) "Phóng to & Làm nét" else "Chạy lại",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }

            // 5. Save Section (visible once result exists)
            if (state.resultBitmap != null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Lưu ảnh vào thư viện",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SaveFormat.entries.forEach { format ->
                                FilterChip(
                                    selected = state.saveFormat == format,
                                    onClick = { viewModel.onSelectSaveFormat(format) },
                                    enabled = !state.isSaving,
                                    label = { Text(format.label) }
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = { viewModel.saveResult() },
                            enabled = !state.isSaving && !state.isProcessing,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            if (state.isSaving) {
                                CircularProgressIndicator(
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Đang lưu...")
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.SaveAlt,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Lưu vào Pictures/Upscaler4K")
                            }
                        }
                    }
                }
            }

            // 6. App Diagnostics & Info Section
            AppInfoDiagnosticsCard(
                isCopying = isCopyingDiagnostics,
                onCopyDiagnostics = {
                    if (isCopyingDiagnostics) return@AppInfoDiagnosticsCard
                    coroutineScope.launch {
                        isCopyingDiagnostics = true
                        try {
                            val report = viewModel.buildDiagnosticsReport()
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            if (clipboard != null) {
                                clipboard.setPrimaryClip(
                                    ClipData.newPlainText("Upscale 4K Diagnostics", report)
                                )
                                snackbarHostState.currentSnackbarData?.dismiss()
                                snackbarHostState.showSnackbar(
                                    message = "Đã copy",
                                    duration = SnackbarDuration.Short
                                )
                            } else {
                                snackbarHostState.currentSnackbarData?.dismiss()
                                snackbarHostState.showSnackbar(
                                    message = "Không thể truy cập Clipboard.",
                                    duration = SnackbarDuration.Short
                                )
                            }
                        } finally {
                            isCopyingDiagnostics = false
                        }
                    }
                }
            )

            // 7. Subtle App Footer
            AppFooter(versionName = appVersionInfo.versionName)
        }
    }

    if (showModelSheet) {
        ModelPickerSheet(
            models = state.models,
            selectedModelId = state.selectedModel?.spec?.id,
            onSelectModel = { viewModel.onSelectModel(it) },
            onDeleteCustomModel = { viewModel.deleteCustomModel(it) },
            onAddModelClick = { showAddModelDialog = true },
            onDismiss = { showModelSheet = false }
        )
    }

    if (showAddModelDialog) {
        AddModelDialog(
            onDismiss = { showAddModelDialog = false },
            onImport = { name, category, scale, tileSize, tilePad, paramUri, binUri ->
                viewModel.importCustomModel(name, category, scale, tileSize, tilePad, paramUri, binUri)
            }
        )
    }
}

@Composable
private fun PreviewCard(
    state: UpscalerUiState,
    onPickImage: () -> Unit,
    onPickDocumentImage: () -> Unit,
    onCancel: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(340.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF0A0D12)),
            contentAlignment = Alignment.Center
        ) {
            val source = state.sourceImage
            val result = state.resultBitmap

            when {
                state.isLoadingImage -> {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "Đang đọc ảnh & chỉnh chiều EXIF...",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                source == null -> {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(20.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Image,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(48.dp)
                        )
                        Text(
                            text = "Chưa chọn ảnh",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "Dùng Android Photo Picker — không xin quyền đọc toàn bộ bộ nhớ.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(onClick = onPickImage) {
                            Icon(
                                imageVector = Icons.Rounded.PhotoLibrary,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Chọn ảnh từ thư viện")
                        }
                        OutlinedButton(onClick = onPickDocumentImage) {
                            Icon(
                                imageVector = Icons.Rounded.FolderOpen,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Chọn từ tệp (HyperOS)")
                        }
                    }
                }

                result != null -> {
                    BeforeAfterCompare(
                        beforeBitmap = source.bitmap,
                        afterBitmap = state.previewResultBitmap ?: result,
                        modifier = Modifier.fillMaxSize()
                    )
                }

                else -> {
                    val sourceImg = remember(source.bitmap) { source.bitmap.asImageBitmap() }
                    Image(
                        bitmap = sourceImg,
                        contentDescription = "Ảnh gốc đã chọn",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                    )
                    Surface(
                        color = Color(0xFF0E1116).copy(alpha = 0.78f),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(10.dp)
                    ) {
                        Text(
                            text = "Gốc: ${source.width} × ${source.height}",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            // Processing overlay scrim
            if (state.isProcessing) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF0A0D12).copy(alpha = 0.76f)),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 28.dp)
                    ) {
                        val pct = (state.progress.fraction * 100f).roundToInt().coerceIn(0, 100)
                        Text(
                            text = "$pct%",
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        LinearProgressIndicator(
                            progress = { state.progress.fraction.coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                        )
                        Text(
                            text = state.progress.message.ifEmpty { "Đang xử lý..." },
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.85f)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        OutlinedButton(
                            onClick = onCancel,
                            enabled = !state.isCancelling,
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error
                            ),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (state.isCancelling) "Đang hủy..." else "Hủy")
                        }
                    }
                }
            }
        }

        val src = state.sourceImage
        val res = state.resultBitmap
        if (src != null && res != null) {
            val elapsed = state.lastElapsedMs?.let {
                if (it < 1000L) "${it}ms" else String.format(Locale.US, "%.2fs", it / 1000f)
            } ?: ""
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "${src.width}×${src.height} → ${res.width}×${res.height}" +
                        if (elapsed.isNotEmpty()) " • $elapsed" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "Kéo thanh giữa • Chạm đúp để zoom",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun NcnnMissingBanner() {
    WarningBanner(
        title = "Chưa liên kết NCNN Android Vulkan (arm64-v8a)",
        message = "Giải nén bản prebuilt vào ${NcnnUpscalerEngine.NCNN_PREBUILT_HINT_PATH} rồi build lại để bật suy luận AI thật."
    )
}

@Composable
private fun WarningBanner(
    title: String,
    message: String
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF452E0A),
        border = BorderStroke(1.dp, Color(0xFFFBBF24).copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = Color(0xFFFBBF24),
                modifier = Modifier.size(20.dp)
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFFFDE68A)
                )
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFFEF3C7)
                )
            }
        }
    }
}

@Composable
private fun ImageNoticeBanner(
    message: String,
    onDismiss: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Đóng thông báo",
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun ModelSelectorCard(
    state: UpscalerUiState,
    onOpenPicker: () -> Unit,
    onQuickAdd: () -> Unit
) {
    val selected = state.selectedModel
    val categoryLabel = when (selected?.spec?.category) {
        ModelCategory.PHOTO -> "Ảnh chụp"
        ModelCategory.ANIME -> "Anime"
        null -> ""
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = !state.isProcessing, onClick = onOpenPicker)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Model AI",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = selected?.spec?.displayName ?: "Đang tải danh sách model...",
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (selected != null) {
                    Spacer(modifier = Modifier.height(2.dp))
                    val statusText = selected.missingFilesDescription ?: "Sẵn sàng"
                    Text(
                        text = "$categoryLabel • ${selected.spec.scale}x • $statusText",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected.isFilesAvailable) {
                            Color(0xFF4ADE80)
                        } else {
                            Color(0xFFFBBF24)
                        }
                    )
                }
            }

            TextButton(
                onClick = onQuickAdd,
                enabled = !state.isProcessing && !state.isImportingModel
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(2.dp))
                Text("Thêm")
            }

            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun AppInfoDiagnosticsCard(
    isCopying: Boolean,
    onCopyDiagnostics: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Thông tin & chẩn đoán",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "Sao chép cấu hình thiết bị, GPU Vulkan và tối đa 50 dòng log kỹ thuật để gửi khi gặp lỗi (không chứa ảnh hay dữ liệu cá nhân).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(
                onClick = onCopyDiagnostics,
                enabled = !isCopying,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
                shape = RoundedCornerShape(12.dp)
            ) {
                if (isCopying) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Đang thu thập...")
                } else {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Copy thông tin máy & log lỗi")
                }
            }
        }
    }
}

@Composable
private fun AppFooter(versionName: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = "Phiên bản v$versionName · Làm bởi Phát · với sự hỗ trợ của AI",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
            textAlign = TextAlign.Center
        )
        Text(
            text = "Chạy offline trên GPU · NCNN & Vulkan",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.62f),
            textAlign = TextAlign.Center
        )
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
