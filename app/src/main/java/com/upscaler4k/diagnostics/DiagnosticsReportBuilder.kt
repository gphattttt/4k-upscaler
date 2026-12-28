package com.upscaler4k.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.util.Locale

data class AppVersionInfo(
    val versionName: String,
    val versionCode: Long
)

object DiagnosticsReportBuilder {

    fun getAppVersionInfo(context: Context): AppVersionInfo {
        return try {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            AppVersionInfo(
                versionName = pkgInfo.versionName?.takeIf { it.isNotBlank() } ?: "unknown",
                versionCode = pkgInfo.longVersionCode
            )
        } catch (_: Exception) {
            AppVersionInfo(versionName = "unknown", versionCode = 0L)
        }
    }

    fun buildReport(
        context: Context,
        currentBackendInfo: String,
        vulkanDeviceInfo: String
    ): String {
        val version = getAppVersionInfo(context)
        val abis = Build.SUPPORTED_ABIS?.joinToString(", ").orEmpty().ifBlank { "unknown" }
        val socInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val socModel = Build.SOC_MODEL?.takeIf { it.isNotBlank() } ?: "unknown"
            val socMfr = Build.SOC_MANUFACTURER?.takeIf { it.isNotBlank() }
            if (socMfr != null && !socModel.startsWith(socMfr, ignoreCase = true)) {
                "$socMfr $socModel"
            } else {
                socModel
            }
        } else {
            "N/A (API < 31, hardware=${Build.HARDWARE})"
        }

        val ramLine = readRamSummary(context)
        val lastError = DiagnosticsLogger.getLastError()
        val recentLogs = DiagnosticsLogger.getRecentLines()

        return buildString {
            appendLine("=== Upscale 4K — Thông tin máy & Log lỗi ===")
            appendLine("App: v${version.versionName} (versionCode=${version.versionCode})")
            appendLine("Thiết bị: ${Build.MANUFACTURER} / ${Build.MODEL}")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Chip (SOC_MODEL): $socInfo")
            appendLine("ABI (SUPPORTED_ABIS): $abis")
            appendLine("RAM: $ramLine")
            appendLine("Backend hiện tại: $currentBackendInfo")
            appendLine("GPU Vulkan (NCNN): $vulkanDeviceInfo")
            appendLine()
            appendLine("Lỗi gần nhất: ${lastError ?: "Không có"}")
            appendLine()
            appendLine("--- Log gần nhất (${recentLogs.size}/${DiagnosticsLogger.MAX_LINES} dòng) ---")
            if (recentLogs.isEmpty()) {
                appendLine("(Chưa có log xử lý nào)")
            } else {
                recentLogs.forEach { appendLine(it) }
            }
        }.trimEnd()
    }

    private fun readRamSummary(context: Context): String {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am == null) {
                "Không đọc được"
            } else {
                val memInfo = ActivityManager.MemoryInfo()
                am.getMemoryInfo(memInfo)
                val totalGb = memInfo.totalMem / BYTES_PER_GB
                val availGb = memInfo.availMem / BYTES_PER_GB
                val totalMb = memInfo.totalMem / BYTES_PER_MB
                val availMb = memInfo.availMem / BYTES_PER_MB
                String.format(
                    Locale.US,
                    "Trống %.2f GB (%d MB) / Tổng %.2f GB (%d MB)%s",
                    availGb,
                    availMb,
                    totalGb,
                    totalMb,
                    if (memInfo.lowMemory) " [lowMemory]" else ""
                )
            }
        } catch (_: Exception) {
            "Không đọc được"
        }
    }

    private const val BYTES_PER_MB = 1024L * 1024L
    private const val BYTES_PER_GB = 1024.0 * 1024.0 * 1024.0
}
