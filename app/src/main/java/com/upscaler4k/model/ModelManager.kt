package com.upscaler4k.model

import android.content.Context
import android.net.Uri
import com.upscaler4k.io.ImageLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Locale

data class ModelPairValidation(
    val errorMessage: String? = null,
    val warningMessage: String? = null
)

class ModelManager(private val context: Context) {

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val modelsDir: File
        get() = File(context.filesDir, MODELS_DIR_NAME)

    private val customCatalogFile: File
        get() = File(modelsDir, CUSTOM_CATALOG_FILE_NAME)

    private val legacyCustomCatalogFile: File
        get() = File(modelsDir, LEGACY_CUSTOM_CATALOG_FILE_NAME)

    suspend fun loadModels(): List<ModelEntry> = withContext(Dispatchers.IO) {
        val bundled = loadBundledModels()
        val custom = loadCustomModels()
        (bundled + custom).distinctBy { it.spec.id }
    }

    fun checkModelFiles(spec: ModelSpec, isCustom: Boolean): Pair<Boolean, Boolean> {
        return if (isCustom || File(spec.paramPath).isAbsolute) {
            val paramFile = File(spec.paramPath)
            val binFile = File(spec.binPath)
            val paramOk = isFileInsideModelsDir(paramFile) &&
                paramFile.isFile &&
                paramFile.length() in 1L..MAX_PARAM_SIZE_BYTES
            val binOk = isFileInsideModelsDir(binFile) &&
                binFile.isFile &&
                binFile.length() in MIN_BIN_SIZE_BYTES..MAX_BIN_SIZE_BYTES
            paramOk to binOk
        } else {
            (isSafeAssetPath(spec.paramPath) && assetExistsAndNonEmpty(spec.paramPath)) to
                (isSafeAssetPath(spec.binPath) && assetExistsAndNonEmpty(spec.binPath))
        }
    }

    suspend fun importModel(
        displayName: String,
        category: ModelCategory,
        scale: Int,
        tileSize: Int,
        tilePad: Int,
        paramUri: Uri,
        binUri: Uri
    ): ModelEntry = withContext(Dispatchers.IO) {
        val trimmedName = sanitizeDisplayName(displayName)
        require(trimmedName.isNotEmpty()) { "Tên model không được để trống." }
        require(scale in 1..8) { "Tỉ lệ phóng to phải nằm trong khoảng 1–8." }
        require(tileSize in 64..1024) { "Kích thước ô phải nằm trong khoảng 64–1024." }
        require(tilePad in 1..64) { "Độ chồng mí (tilePad) phải nằm trong khoảng 1–64." }
        require(paramUri != binUri) { "Không được chọn cùng một file cho cả .param và .bin." }

        val paramDisplayName = sanitizeFileName(
            ImageLoader.queryDisplayName(context, paramUri) ?: paramUri.lastPathSegment
        )
        val binDisplayName = sanitizeFileName(
            ImageLoader.queryDisplayName(context, binUri) ?: binUri.lastPathSegment
        )
        if (paramDisplayName.isNullOrBlank()) {
            throw IllegalArgumentException("Tên file .param không hợp lệ.")
        }
        if (binDisplayName.isNullOrBlank()) {
            throw IllegalArgumentException("Tên file .bin không hợp lệ.")
        }
        val validation = validateSelectedPair(paramDisplayName, binDisplayName, paramUri, binUri)
        if (validation.errorMessage != null) {
            throw IllegalArgumentException(validation.errorMessage)
        }

        if (!modelsDir.exists() && !modelsDir.mkdirs()) {
            throw IOException("Không thể tạo thư mục lưu model.")
        }

        val id = buildUniqueId(trimmedName)
        val paramFile = File(modelsDir, "$id.param")
        val binFile = File(modelsDir, "$id.bin")
        if (!isFileInsideModelsDir(paramFile) || !isFileInsideModelsDir(binFile)) {
            throw SecurityException("Đường dẫn lưu model không hợp lệ.")
        }

        try {
            copyUriToFile(paramUri, paramFile, "file .param", MAX_PARAM_SIZE_BYTES)
            validateParamFile(paramFile)

            copyUriToFile(binUri, binFile, "file .bin", MAX_BIN_SIZE_BYTES)
            validateBinFile(binFile)

            val newSpec = ModelSpec(
                id = id,
                displayName = trimmedName,
                category = category,
                scale = scale,
                tileSize = tileSize,
                tilePad = tilePad,
                paramPath = paramFile.canonicalPath,
                binPath = binFile.canonicalPath
            )

            val existing = readCustomSpecs().toMutableList()
            existing.add(newSpec)
            writeCustomSpecs(existing)

            ModelEntry(
                spec = newSpec,
                isCustom = true,
                isParamAvailable = paramFile.isFile && paramFile.length() > 0L,
                isBinAvailable = binFile.isFile && binFile.length() > 0L
            )
        } catch (e: Exception) {
            paramFile.delete()
            binFile.delete()
            throw e
        }
    }

    suspend fun deleteCustomModel(modelId: String): ModelSpec? = withContext(Dispatchers.IO) {
        val existing = readCustomSpecs()
        val target = existing.find { it.id == modelId } ?: return@withContext null
        val updated = existing.filterNot { it.id == modelId }
        writeCustomSpecs(updated)
        val paramFile = File(target.paramPath)
        val binFile = File(target.binPath)
        if (isFileInsideModelsDir(paramFile)) {
            runCatching { paramFile.delete() }
        }
        if (isFileInsideModelsDir(binFile)) {
            runCatching { binFile.delete() }
        }
        target
    }

    private fun loadBundledModels(): List<ModelEntry> {
        val rawJson = runCatching {
            context.assets.open(BUNDLED_CATALOG_ASSET_PATH).bufferedReader().use { it.readText() }
        }.getOrNull() ?: return emptyList()

        val specs = parseCatalogJson(rawJson)
        return specs.map { spec ->
            val (paramOk, binOk) = checkModelFiles(spec, isCustom = false)
            ModelEntry(
                spec = spec,
                isCustom = false,
                isParamAvailable = paramOk,
                isBinAvailable = binOk
            )
        }
    }

    private fun loadCustomModels(): List<ModelEntry> {
        return readCustomSpecs().map { spec ->
            val (paramOk, binOk) = checkModelFiles(spec, isCustom = true)
            ModelEntry(
                spec = spec,
                isCustom = true,
                isParamAvailable = paramOk,
                isBinAvailable = binOk
            )
        }
    }

    private fun readCustomSpecs(): List<ModelSpec> {
        if (!customCatalogFile.isFile && legacyCustomCatalogFile.isFile) {
            val legacyJson = runCatching { legacyCustomCatalogFile.readText() }.getOrNull()
            if (!legacyJson.isNullOrBlank()) {
                val migrated = parseCatalogJson(legacyJson)
                runCatching {
                    writeCustomSpecs(migrated)
                    legacyCustomCatalogFile.delete()
                }
                return migrated
            }
        }
        if (!customCatalogFile.isFile) return emptyList()
        val rawJson = runCatching { customCatalogFile.readText() }.getOrNull() ?: return emptyList()
        return parseCatalogJson(rawJson)
    }

    private fun writeCustomSpecs(specs: List<ModelSpec>) {
        if (!modelsDir.exists() && !modelsDir.mkdirs()) {
            throw IOException("Không thể tạo thư mục lưu model.")
        }
        val content = json.encodeToString(ModelCatalog(models = specs))
        val tempFile = File(modelsDir, "$CUSTOM_CATALOG_FILE_NAME.tmp")
        tempFile.writeText(content)
        if (!tempFile.renameTo(customCatalogFile)) {
            customCatalogFile.writeText(content)
            tempFile.delete()
        }
    }

    private fun parseCatalogJson(rawJson: String): List<ModelSpec> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return emptyList()
        return runCatching {
            if (trimmed.startsWith("[")) {
                json.decodeFromString<List<ModelSpec>>(trimmed)
            } else {
                json.decodeFromString<ModelCatalog>(trimmed).models
            }
        }.getOrDefault(emptyList())
    }

    private fun assetExistsAndNonEmpty(path: String): Boolean {
        return try {
            context.assets.open(path).use { stream ->
                stream.read() != -1
            }
        } catch (_: FileNotFoundException) {
            false
        } catch (_: IOException) {
            false
        }
    }

    private fun copyUriToFile(uri: Uri, destination: File, label: String, maxBytes: Long) {
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Không thể mở $label đã chọn.")
        inputStream.use { input ->
            destination.outputStream().use { output ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                var totalCopied = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    totalCopied += read
                    if (totalCopied > maxBytes) {
                        val maxMb = maxBytes / (1024L * 1024L)
                        throw IllegalArgumentException(
                            "$label vượt quá giới hạn dung lượng cho phép (tối đa ${maxMb}MB)."
                        )
                    }
                    output.write(buffer, 0, read)
                }
                if (totalCopied <= 0L) {
                    throw IOException("$label bị rỗng.")
                }
            }
        }
    }

    private fun validateParamFile(paramFile: File) {
        val fileSize = paramFile.length()
        if (fileSize <= 0L) {
            throw IllegalArgumentException("File .param bị rỗng.")
        }
        if (fileSize > MAX_PARAM_SIZE_BYTES) {
            throw IllegalArgumentException("File .param vượt quá giới hạn dung lượng tối đa.")
        }
        val headerBytes = ByteArray(4096)
        val bytesRead = paramFile.inputStream().use { it.read(headerBytes) }
        if (bytesRead <= 0) {
            throw IllegalArgumentException("File .param bị rỗng.")
        }
        for (i in 0 until bytesRead) {
            if (headerBytes[i] == 0.toByte()) {
                throw IllegalArgumentException("File .param không hợp lệ (chứa dữ liệu nhị phân).")
            }
        }

        val lines = paramFile.bufferedReader(Charsets.UTF_8).use { reader ->
            buildList {
                repeat(32) {
                    val line = reader.readLine() ?: return@buildList
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) {
                        add(trimmed)
                    }
                }
            }
        }

        if (lines.size < 3) {
            throw IllegalArgumentException("File .param thiếu thông tin header hoặc layer NCNN.")
        }
        if (lines[0] != NCNN_PARAM_MAGIC) {
            throw IllegalArgumentException(
                "File .param không đúng định dạng NCNN (dòng đầu phải là $NCNN_PARAM_MAGIC)."
            )
        }
        val counts = lines[1].split(Regex("\\s+"))
        val layerCount = counts.getOrNull(0)?.toIntOrNull()
        val blobCount = counts.getOrNull(1)?.toIntOrNull()
        if (counts.size < 2 ||
            layerCount == null ||
            blobCount == null ||
            layerCount !in 1..MAX_PARAM_LAYERS ||
            blobCount !in 1..MAX_PARAM_BLOBS
        ) {
            throw IllegalArgumentException("File .param sai thông số số lượng layer/blob ở dòng 2.")
        }

        var hasValidInputLayer = false
        for (i in 2 until lines.size) {
            val tokens = lines[i].split(Regex("\\s+"))
            if (tokens.size < 4) {
                throw IllegalArgumentException("File .param chứa dòng layer không hợp lệ.")
            }
            val bottomCount = tokens[2].toIntOrNull()
            val topCount = tokens[3].toIntOrNull()
            if (bottomCount == null || topCount == null || bottomCount < 0 || topCount < 0) {
                throw IllegalArgumentException("File .param sai số lượng input/output của layer.")
            }
            if (tokens[0] == "Input" && bottomCount == 0 && topCount >= 1 && tokens.size >= 5) {
                hasValidInputLayer = true
            }
        }
        if (!hasValidInputLayer) {
            throw IllegalArgumentException("File .param thiếu layer Input hợp lệ ở phần đầu.")
        }
    }

    private fun validateBinFile(binFile: File) {
        val length = binFile.length()
        if (length < MIN_BIN_SIZE_BYTES) {
            throw IllegalArgumentException("File .bin quá nhỏ hoặc bị hỏng (cần ít nhất $MIN_BIN_SIZE_BYTES byte).")
        }
        if (length > MAX_BIN_SIZE_BYTES) {
            throw IllegalArgumentException("File .bin vượt quá giới hạn dung lượng tối đa.")
        }
        val magicBytes = ByteArray(NCNN_PARAM_MAGIC.length)
        val readCount = binFile.inputStream().use { it.read(magicBytes) }
        if (readCount == NCNN_PARAM_MAGIC.length) {
            val prefix = String(magicBytes, Charsets.US_ASCII)
            if (prefix == NCNN_PARAM_MAGIC) {
                throw IllegalArgumentException("File .bin có vẻ là file .param (đã chọn nhầm file).")
            }
        }
    }

    private fun isFileInsideModelsDir(file: File): Boolean {
        return runCatching {
            val rootPath = modelsDir.canonicalPath
            val targetPath = file.canonicalPath
            targetPath.startsWith(rootPath + File.separator)
        }.getOrDefault(false)
    }

    private fun buildUniqueId(displayName: String): String {
        val slug = displayName
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .take(24)
            .ifEmpty { "custom-model" }
        val baseSuffix = (System.currentTimeMillis() % 1_000_000L).toString(36)
        var attempt = 0
        while (attempt < 100) {
            val candidate = if (attempt == 0) "$slug-$baseSuffix" else "$slug-$baseSuffix-$attempt"
            val p = File(modelsDir, "$candidate.param")
            val b = File(modelsDir, "$candidate.bin")
            if (!p.exists() && !b.exists()) {
                return candidate
            }
            attempt++
        }
        return "$slug-${System.nanoTime().toString(36)}"
    }

    companion object {
        private const val BUNDLED_CATALOG_ASSET_PATH = "models/models.json"
        const val MODELS_DIR_NAME = "models"
        private const val CUSTOM_CATALOG_FILE_NAME = "models.json"
        private const val LEGACY_CUSTOM_CATALOG_FILE_NAME = "custom_models.json"
        private const val NCNN_PARAM_MAGIC = "7767517"
        private const val COPY_BUFFER_BYTES = 64 * 1024
        const val MIN_BIN_SIZE_BYTES = 16L
        const val MAX_PARAM_SIZE_BYTES = 16L * 1024L * 1024L
        const val MAX_BIN_SIZE_BYTES = 256L * 1024L * 1024L
        private const val MAX_PARAM_LAYERS = 50_000
        private const val MAX_PARAM_BLOBS = 100_000
        private const val MAX_DISPLAY_NAME_LENGTH = 80

        fun sanitizeDisplayName(raw: String): String {
            return raw
                .replace(Regex("[\\r\\n\\t\\u0000-\\u001F\\u007F]+"), " ")
                .trim()
                .take(MAX_DISPLAY_NAME_LENGTH)
        }

        fun sanitizeFileName(rawName: String?): String? {
            if (rawName.isNullOrBlank()) return null
            val base = rawName
                .replace('\\', '/')
                .substringAfterLast('/')
                .replace(Regex("[\\r\\n\\t\\u0000-\\u001F\\u007F]+"), "")
                .trim()
            if (base.isEmpty() || base == "." || base == ".." || base.contains("..")) {
                return null
            }
            return base
        }

        fun isSafeAssetPath(path: String): Boolean {
            if (path.isBlank() || path.startsWith("/") || path.startsWith("\\")) return false
            if (path.contains('\\') || path.contains('\u0000')) return false
            return path.split('/').none { segment -> segment.isEmpty() || segment == "." || segment == ".." }
        }

        fun validateSelectedPair(
            paramName: String?,
            binName: String?,
            paramUri: Uri?,
            binUri: Uri?
        ): ModelPairValidation {
            if (paramUri != null && binUri != null && paramUri == binUri) {
                return ModelPairValidation(
                    errorMessage = "Không được chọn cùng một file cho cả .param và .bin."
                )
            }
            val safeParamName = sanitizeFileName(paramName)
            val safeBinName = sanitizeFileName(binName)

            if (paramName != null && safeParamName == null) {
                return ModelPairValidation(
                    errorMessage = "Tên file .param chứa ký tự đường dẫn không hợp lệ."
                )
            }
            if (binName != null && safeBinName == null) {
                return ModelPairValidation(
                    errorMessage = "Tên file .bin chứa ký tự đường dẫn không hợp lệ."
                )
            }
            if (!safeParamName.isNullOrBlank() && !safeParamName.lowercase(Locale.ROOT).endsWith(".param")) {
                return ModelPairValidation(
                    errorMessage = "File cấu trúc đã chọn không có đuôi .param."
                )
            }
            if (!safeBinName.isNullOrBlank() && !safeBinName.lowercase(Locale.ROOT).endsWith(".bin")) {
                return ModelPairValidation(
                    errorMessage = "File trọng số đã chọn không có đuôi .bin."
                )
            }

            if (!safeParamName.isNullOrBlank() && !safeBinName.isNullOrBlank()) {
                val paramStem = safeParamName.substringBeforeLast('.')
                val binStem = safeBinName.substringBeforeLast('.')
                if (!paramStem.equals(binStem, ignoreCase = true)) {
                    return ModelPairValidation(
                        warningMessage = "Tên file .param và .bin không trùng nhau. Hãy kiểm tra chắc chắn hai file thuộc cùng một model."
                    )
                }
            }
            return ModelPairValidation()
        }
    }
}
