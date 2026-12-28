package com.upscaler4k.ui.components

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.upscaler4k.io.ImageLoader
import com.upscaler4k.model.ModelCategory
import com.upscaler4k.model.ModelManager

@Composable
fun AddModelDialog(
    onDismiss: () -> Unit,
    onImport: (
        displayName: String,
        category: ModelCategory,
        scale: Int,
        tileSize: Int,
        tilePad: Int,
        paramUri: Uri,
        binUri: Uri
    ) -> Unit
) {
    val context = LocalContext.current

    var displayName by rememberSaveable { mutableStateOf("") }
    var categoryName by rememberSaveable { mutableStateOf(ModelCategory.PHOTO.name) }
    var scale by rememberSaveable { mutableIntStateOf(4) }
    var tileSize by rememberSaveable { mutableIntStateOf(256) }
    var paramUriString by rememberSaveable { mutableStateOf<String?>(null) }
    var paramName by rememberSaveable { mutableStateOf<String?>(null) }
    var binUriString by rememberSaveable { mutableStateOf<String?>(null) }
    var binName by rememberSaveable { mutableStateOf<String?>(null) }

    val category = runCatching { ModelCategory.valueOf(categoryName) }.getOrDefault(ModelCategory.PHOTO)
    val paramUri = paramUriString?.let { runCatching { Uri.parse(it) }.getOrNull() }
    val binUri = binUriString?.let { runCatching { Uri.parse(it) }.getOrNull() }

    val paramPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val rawName = ImageLoader.queryDisplayName(context, uri) ?: uri.lastPathSegment
            val resolvedName = ModelManager.sanitizeFileName(rawName) ?: rawName ?: "model.param"
            paramUriString = uri.toString()
            paramName = resolvedName
            if (displayName.isBlank()) {
                displayName = ModelManager.sanitizeDisplayName(resolvedName.substringBeforeLast('.'))
            }
        }
    }

    val binPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val rawName = ImageLoader.queryDisplayName(context, uri) ?: uri.lastPathSegment
            val resolvedName = ModelManager.sanitizeFileName(rawName) ?: rawName ?: "model.bin"
            binUriString = uri.toString()
            binName = resolvedName
            if (displayName.isBlank()) {
                displayName = ModelManager.sanitizeDisplayName(resolvedName.substringBeforeLast('.'))
            }
        }
    }

    val validation = ModelManager.validateSelectedPair(
        paramName = paramName,
        binName = binName,
        paramUri = paramUri,
        binUri = binUri
    )

    val canSubmit = displayName.isNotBlank() &&
        paramUri != null &&
        binUri != null &&
        validation.errorMessage == null

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Thêm model từ máy") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = displayName,
                    onValueChange = { displayName = it },
                    label = { Text("Tên hiển thị") },
                    placeholder = { Text("Ví dụ: Chân dung nét nhẹ (x4)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Loại ảnh", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = category == ModelCategory.PHOTO,
                            onClick = { categoryName = ModelCategory.PHOTO.name },
                            label = { Text("Ảnh chụp") }
                        )
                        FilterChip(
                            selected = category == ModelCategory.ANIME,
                            onClick = { categoryName = ModelCategory.ANIME.name },
                            label = { Text("Anime") }
                        )
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Tỉ lệ gốc của model", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(2, 4).forEach { value ->
                            FilterChip(
                                selected = scale == value,
                                onClick = { scale = value },
                                label = { Text("${value}x") }
                            )
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Kích thước ô mặc định", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(200, 256, 400).forEach { size ->
                            FilterChip(
                                selected = tileSize == size,
                                onClick = { tileSize = size },
                                label = { Text("$size") }
                            )
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = { paramPicker.launch(arrayOf("*/*")) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = paramName?.let { ".param: $it" } ?: "Chọn file .param",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    OutlinedButton(
                        onClick = { binPicker.launch(arrayOf("*/*")) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = binName?.let { ".bin: $it" } ?: "Chọn file .bin",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                val errorMsg = validation.errorMessage
                if (errorMsg != null) {
                    Text(
                        text = errorMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                val warningMsg = validation.warningMessage
                if (warningMsg != null) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = Color(0xFF452E0A),
                        border = BorderStroke(1.dp, Color(0xFFFBBF24).copy(alpha = 0.6f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = warningMsg,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFFEF3C7),
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val pUri = paramUri ?: return@Button
                    val bUri = binUri ?: return@Button
                    onImport(displayName.trim(), category, scale, tileSize, 16, pUri, bUri)
                    onDismiss()
                },
                enabled = canSubmit
            ) {
                Text("Nhập model")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Đóng")
            }
        }
    )
}
