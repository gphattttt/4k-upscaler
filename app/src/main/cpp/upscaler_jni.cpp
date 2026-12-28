#include <jni.h>

#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/bitmap.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <deque>
#include <limits>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <unordered_set>
#include <vector>

#include "tiling_blender.h"

#if HAS_NCNN_VULKAN
#include "allocator.h"
#include "cpu.h"
#include "gpu.h"
#include "mat.h"
#include "net.h"
#endif

#if HAS_NCNN_VULKAN && defined(__ANDROID__) && defined(_LIBCPP_VERSION) && _LIBCPP_VERSION < 200000
// Prebuilt NCNN 20261020 / glslang was compiled with LLVM 20+ libc++ (NDK r29+)
// which emits calls to std::__ndk1::__hash_memory. Provide a hidden local fallback
// when building with NDK r28 (LLVM 19 libc++); automatically disabled on NDK r29+.
namespace std {
inline namespace __ndk1 {
__attribute__((visibility("hidden")))
size_t __hash_memory(const void* ptr, size_t size) noexcept {
    const auto* bytes = static_cast<const uint8_t*>(ptr);
    uint64_t h = 14695981039346656037ULL ^ static_cast<uint64_t>(size);
    for (size_t i = 0; i < size; ++i) {
        h ^= static_cast<uint64_t>(bytes[i]);
        h *= 1099511628211ULL;
    }
    h ^= h >> 33;
    h *= 0xff51afd7ed558ccdULL;
    h ^= h >> 33;
    h *= 0xc4ceb9fe1a85ec53ULL;
    h ^= h >> 33;
    return static_cast<size_t>(h);
}
} // namespace __ndk1
} // namespace std
#endif

namespace {

constexpr const char* kLogTag = "Upscaler4K_JNI";

constexpr jint STATUS_OK = 0;
constexpr jint STATUS_CANCELLED = 1;
constexpr jint ERR_INVALID_ARGS = -1;
constexpr jint ERR_NCNN_NOT_LINKED = -2;
constexpr jint ERR_MODEL_LOAD_FAILED = -3;
constexpr jint ERR_MODEL_NOT_LOADED = -4;
constexpr jint ERR_BITMAP_LOCK_FAILED = -5;
constexpr jint ERR_INFERENCE_FAILED = -6;
constexpr jint ERR_OUT_OF_MEMORY = -7;

// Internal status code used to trigger Vulkan FP16 -> Vulkan FP32 -> CPU fallback.
constexpr jint ERR_NON_FINITE_OUTPUT = -100;

// Hard native safety limits to guard against integer overflow and excessive memory allocation.
constexpr uint32_t kMaxNativeEdge = 8192U;
constexpr uint64_t kMaxNativePixels = 36000000ULL;
constexpr int kMinTileSize = 64;
constexpr int kMaxTileSize = 1024;
constexpr int kMinTilePad = 1;
constexpr int kMaxTilePad = 64;
constexpr int kMaxTileOutEdge = 16384;
constexpr uint64_t kMaxTileOutPixels = 36000000ULL;

// Memory pressure & periodic allocator trim thresholds to keep peak RSS far below Android LMK / MMUD limits.
constexpr int kRamLogIntervalTiles = 5;
constexpr int kAllocatorPeriodicClearTiles = 5;
constexpr long long kAllocatorClearRssThresholdKb = 2200LL * 1024LL;   // 2.2 GB VmRSS
constexpr long long kAllocatorClearAvailMemThresholdKb = 1536LL * 1024LL; // 1.5 GB MemAvailable

struct ProcessMemorySnapshot {
    long long vmRssKb = -1;
    long long vmHwmKb = -1;
    long long memAvailKb = -1;
};

ProcessMemorySnapshot readProcessMemorySnapshot() {
    ProcessMemorySnapshot snap;

    if (FILE* statusFile = std::fopen("/proc/self/status", "r")) {
        char line[256];
        while (std::fgets(line, sizeof(line), statusFile) != nullptr) {
            if (snap.vmRssKb < 0 && std::strncmp(line, "VmRSS:", 6) == 0) {
                long long val = -1;
                if (std::sscanf(line + 6, "%lld", &val) == 1) {
                    snap.vmRssKb = val;
                }
            } else if (snap.vmHwmKb < 0 && std::strncmp(line, "VmHWM:", 6) == 0) {
                long long val = -1;
                if (std::sscanf(line + 6, "%lld", &val) == 1) {
                    snap.vmHwmKb = val;
                }
            }
            if (snap.vmRssKb >= 0 && snap.vmHwmKb >= 0) {
                break;
            }
        }
        std::fclose(statusFile);
    }

    if (FILE* meminfoFile = std::fopen("/proc/meminfo", "r")) {
        char line[256];
        while (std::fgets(line, sizeof(line), meminfoFile) != nullptr) {
            if (std::strncmp(line, "MemAvailable:", 13) == 0) {
                long long val = -1;
                if (std::sscanf(line + 13, "%lld", &val) == 1) {
                    snap.memAvailKb = val;
                }
                break;
            }
        }
        std::fclose(meminfoFile);
    }

    return snap;
}

double kbToMb(long long kb) {
    return (kb >= 0) ? (static_cast<double>(kb) / 1024.0) : -1.0;
}

bool checkedMulSize(size_t a, size_t b, size_t& out) {
    if (a != 0 && b > std::numeric_limits<size_t>::max() / a) {
        return false;
    }
    out = a * b;
    return true;
}

bool checkedMul3Size(size_t a, size_t b, size_t c, size_t& out) {
    size_t ab = 0;
    if (!checkedMulSize(a, b, ab)) {
        return false;
    }
    return checkedMulSize(ab, c, out);
}

const char* safeBaseName(const char* path) {
    if (path == nullptr || path[0] == '\0') {
        return "<unknown>";
    }
    const char* slash = std::strrchr(path, '/');
    const char* bslash = std::strrchr(path, '\\');
    const char* sep = (slash != nullptr && bslash != nullptr)
        ? std::max(slash, bslash)
        : (slash != nullptr ? slash : bslash);
    return (sep != nullptr && sep[1] != '\0') ? (sep + 1) : path;
}

enum class ComputeMode {
    VulkanFp16 = 0,
    VulkanFp32 = 1,
    Cpu = 2
};

const char* computeModeName(ComputeMode mode) {
    switch (mode) {
        case ComputeMode::VulkanFp16:
            return "VulkanFP16";
        case ComputeMode::VulkanFp32:
            return "VulkanFP32";
        case ComputeMode::Cpu:
        default:
            return "CPU";
    }
}

int computeEffectiveTilePad(int tileSize, int requestedTilePad) {
    const int safePad = std::clamp(requestedTilePad, kMinTilePad, kMaxTilePad);
    if (tileSize >= 384) {
        return std::min(safePad, 8);
    }
    return safePad;
}

int nextLowerTileSize(int currentTileSize) {
    static constexpr int kTileSizeLadder[] = {400, 256, 192, 128};
    for (int candidate : kTileSizeLadder) {
        if (candidate < currentTileSize) {
            return candidate;
        }
    }
    return 0;
}

enum class ModelSourceType {
    None = 0,
    Assets = 1,
    Files = 2
};

std::mutex gFp32ModelsMutex;
std::unordered_set<std::string> gFp32Models;

std::string makeModelKey(ModelSourceType sourceType, const char* paramPath, const char* binPath) {
    const char* prefix = (sourceType == ModelSourceType::Assets) ? "asset:" : "file:";
    return std::string(prefix) + (paramPath != nullptr ? paramPath : "") + "|" + (binPath != nullptr ? binPath : "");
}

bool isModelRememberedFp32(const std::string& modelKey) {
    if (modelKey.empty()) {
        return false;
    }
    std::lock_guard<std::mutex> lock(gFp32ModelsMutex);
    return gFp32Models.find(modelKey) != gFp32Models.end();
}

void rememberModelNeedsFp32(const std::string& modelKey) {
    if (modelKey.empty()) {
        return;
    }
    std::lock_guard<std::mutex> lock(gFp32ModelsMutex);
    gFp32Models.insert(modelKey);
}

constexpr size_t kMaxDiagLogs = 50;
std::mutex gDiagLogsMutex;
std::deque<std::string> gDiagLogs;

void recordDiagLog(const char* fmt, ...) {
    char buf[384];
    va_list args;
    va_start(args, fmt);
    std::vsnprintf(buf, sizeof(buf), fmt, args);
    va_end(args);
    buf[sizeof(buf) - 1] = '\0';

    std::lock_guard<std::mutex> lock(gDiagLogsMutex);
    if (gDiagLogs.size() >= kMaxDiagLogs) {
        gDiagLogs.pop_front();
    }
    gDiagLogs.emplace_back(buf);
}

#if HAS_NCNN_VULKAN
std::mutex gVulkanMutex;
int gVulkanRefCount = 0;
bool gVulkanAvailable = false;

std::mutex gVulkanInfoMutex;
bool gHasCachedVulkanInfo = false;
std::string gCachedVulkanInfo;

bool acquireVulkanInstance() {
    std::lock_guard<std::mutex> lock(gVulkanMutex);
    if (gVulkanRefCount == 0) {
        const int rc = ncnn::create_gpu_instance();
        gVulkanAvailable = (rc == 0);
        if (!gVulkanAvailable) {
            __android_log_print(
                ANDROID_LOG_WARN,
                kLogTag,
                "ncnn::create_gpu_instance failed (rc=%d), falling back to CPU",
                rc
            );
            recordDiagLog("vulkan init failed | mode=CPU fallback | ret=%d", rc);
        }
    }
    ++gVulkanRefCount;
    return gVulkanAvailable;
}

void releaseVulkanInstance() {
    std::lock_guard<std::mutex> lock(gVulkanMutex);
    if (gVulkanRefCount > 0) {
        --gVulkanRefCount;
        if (gVulkanRefCount == 0 && gVulkanAvailable) {
            ncnn::destroy_gpu_instance();
            gVulkanAvailable = false;
        }
    }
}

std::string queryVulkanDeviceInfo() {
    std::lock_guard<std::mutex> infoLock(gVulkanInfoMutex);
    if (gHasCachedVulkanInfo) {
        return gCachedVulkanInfo;
    }

    const bool vulkanReady = acquireVulkanInstance();
    std::string result;
    if (!vulkanReady) {
        result = "Không khả dụng (Vulkan chưa hỗ trợ hoặc khởi tạo thất bại)";
    } else {
        const int gpuCount = ncnn::get_gpu_count();
        const int gpuIndex = (gpuCount > 0) ? ncnn::get_default_gpu_index() : -1;
        if (gpuCount <= 0 || gpuIndex < 0 || gpuIndex >= gpuCount) {
            result = "Không tìm thấy GPU Vulkan khả dụng";
        } else {
            const ncnn::GpuInfo& gpuInfo = ncnn::get_gpu_info(gpuIndex);
            const char* rawName = gpuInfo.device_name();
            const std::string deviceName =
                (rawName != nullptr && rawName[0] != '\0') ? rawName : "Unknown GPU";
            const uint32_t apiVer = gpuInfo.api_version();
            const uint32_t major = (apiVer >> 22) & 0x7FU;
            const uint32_t minor = (apiVer >> 12) & 0x3FFU;
            const uint32_t patch = apiVer & 0xFFFU;
            const bool fp16Packed = gpuInfo.support_fp16_packed();
            const bool fp16Storage = gpuInfo.support_fp16_storage();
            const bool fp16Arithmetic = gpuInfo.support_fp16_arithmetic();
            const bool fp16Supported = fp16Packed || fp16Storage || fp16Arithmetic;

            char buf[384];
            std::snprintf(
                buf,
                sizeof(buf),
                "%s (Vulkan %u.%u.%u) | FP16: %s (packed=%s, storage=%s, arithmetic=%s)",
                deviceName.c_str(),
                major,
                minor,
                patch,
                fp16Supported ? "Có" : "Không",
                fp16Packed ? "Có" : "Không",
                fp16Storage ? "Có" : "Không",
                fp16Arithmetic ? "Có" : "Không"
            );
            result = buf;
        }
    }
    releaseVulkanInstance();

    gCachedVulkanInfo = result;
    gHasCachedVulkanInfo = true;
    return result;
}
#endif

struct UpscalerSession {
    std::atomic<bool> cancelled{false};
    std::mutex workMutex;
    mutable std::mutex infoMutex;
    bool modelLoaded = false;
    bool preferVulkan = true;
    bool holdsVulkanRef = false;
    std::atomic<bool> usingVulkan{false};
    std::atomic<bool> forceFp32{false};
    std::atomic<bool> fp16OverflowFallback{false};
    std::atomic<int> computeMode{static_cast<int>(ComputeMode::Cpu)};
    std::string backendInfo;

    ModelSourceType loadedSourceType = ModelSourceType::None;
    jobject assetManagerGlobalRef = nullptr;
    AAssetManager* assetManager = nullptr;
    std::string loadedParamPath;
    std::string loadedBinPath;
    std::string loadedModelKey;

#if HAS_NCNN_VULKAN
    ncnn::Net net;
    int inputBlobIndex = -1;
    int outputBlobIndex = -1;
#endif
};

ComputeMode getComputeMode(const UpscalerSession* session) {
    return static_cast<ComputeMode>(session->computeMode.load());
}

const char* diagModeName(const UpscalerSession* session, ComputeMode mode) {
    switch (mode) {
        case ComputeMode::VulkanFp16:
            return "Vulkan FP16";
        case ComputeMode::VulkanFp32:
            return "Vulkan FP32";
        case ComputeMode::Cpu:
        default:
            return (session != nullptr && session->preferVulkan) ? "CPU fallback" : "CPU";
    }
}

void setComputeMode(UpscalerSession* session, ComputeMode mode) {
    session->computeMode.store(static_cast<int>(mode));
    session->usingVulkan.store(mode == ComputeMode::VulkanFp16 || mode == ComputeMode::VulkanFp32);
}

void setBackendInfo(UpscalerSession* session, const std::string& info) {
    std::lock_guard<std::mutex> lock(session->infoMutex);
    session->backendInfo = info;
}

std::string getBackendInfo(const UpscalerSession* session) {
    std::lock_guard<std::mutex> lock(session->infoMutex);
    return session->backendInfo;
}

void clearAssetManagerRef(JNIEnv* env, UpscalerSession* session) {
    if (session == nullptr) {
        return;
    }
    if (session->assetManagerGlobalRef != nullptr && env != nullptr) {
        env->DeleteGlobalRef(session->assetManagerGlobalRef);
    }
    session->assetManagerGlobalRef = nullptr;
    session->assetManager = nullptr;
}

class ScopedJniUtf {
public:
    ScopedJniUtf(JNIEnv* env, jstring str) : env_(env), str_(str) {
        if (env_ != nullptr && str_ != nullptr) {
            chars_ = env_->GetStringUTFChars(str_, nullptr);
        }
    }

    ~ScopedJniUtf() {
        if (env_ != nullptr && str_ != nullptr && chars_ != nullptr) {
            env_->ReleaseStringUTFChars(str_, chars_);
        }
    }

    ScopedJniUtf(const ScopedJniUtf&) = delete;
    ScopedJniUtf& operator=(const ScopedJniUtf&) = delete;

    const char* c_str() const { return chars_; }
    bool valid() const { return chars_ != nullptr; }

private:
    JNIEnv* env_ = nullptr;
    jstring str_ = nullptr;
    const char* chars_ = nullptr;
};

class ScopedBitmapLock {
public:
    ScopedBitmapLock(JNIEnv* env, jobject bitmap) : env_(env), bitmap_(bitmap) {
        if (env_ == nullptr || bitmap_ == nullptr) {
            return;
        }
        if (AndroidBitmap_getInfo(env_, bitmap_, &info_) != ANDROID_BITMAP_RESULT_SUCCESS) {
            return;
        }
        if (info_.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
            __android_log_print(ANDROID_LOG_ERROR, kLogTag, "Unsupported bitmap format: %d", info_.format);
            return;
        }
        if (AndroidBitmap_lockPixels(env_, bitmap_, &pixels_) != ANDROID_BITMAP_RESULT_SUCCESS) {
            pixels_ = nullptr;
            return;
        }
        locked_ = true;
    }

    ~ScopedBitmapLock() {
        if (locked_ && env_ != nullptr && bitmap_ != nullptr) {
            AndroidBitmap_unlockPixels(env_, bitmap_);
        }
    }

    ScopedBitmapLock(const ScopedBitmapLock&) = delete;
    ScopedBitmapLock& operator=(const ScopedBitmapLock&) = delete;

    bool isLocked() const { return locked_; }
    const AndroidBitmapInfo& info() const { return info_; }
    uint8_t* pixels() const { return static_cast<uint8_t*>(pixels_); }

private:
    JNIEnv* env_ = nullptr;
    jobject bitmap_ = nullptr;
    AndroidBitmapInfo info_{};
    void* pixels_ = nullptr;
    bool locked_ = false;
};

UpscalerSession* toSession(jlong handle) {
    return reinterpret_cast<UpscalerSession*>(handle);
}

void clearBitmapPixels(const ScopedBitmapLock& dstLock) {
    uint8_t* pixels = dstLock.pixels();
    if (pixels == nullptr) {
        return;
    }
    size_t rowBytes = 0;
    if (!checkedMulSize(static_cast<size_t>(dstLock.info().width), 4U, rowBytes)) {
        return;
    }
    const size_t stride = dstLock.info().stride;
    if (stride < rowBytes) {
        return;
    }
    for (uint32_t y = 0; y < dstLock.info().height; ++y) {
        std::memset(pixels + static_cast<size_t>(y) * stride, 0, rowBytes);
    }
}

bool extractTileRgba(
    const uint8_t* srcRgba,
    int srcW,
    int srcH,
    size_t srcStrideBytes,
    int inX0,
    int inY0,
    int inW,
    int inH,
    std::vector<uint8_t>& outTileRgba
) {
    if (srcRgba == nullptr ||
        inX0 < 0 || inY0 < 0 ||
        inW <= 0 || inH <= 0 ||
        inX0 > srcW - inW || inY0 > srcH - inH) {
        return false;
    }
    size_t rowBytes = 0;
    size_t totalBytes = 0;
    if (!checkedMulSize(static_cast<size_t>(inW), 4U, rowBytes) ||
        !checkedMulSize(rowBytes, static_cast<size_t>(inH), totalBytes) ||
        srcStrideBytes < static_cast<size_t>(srcW) * 4U) {
        return false;
    }
    outTileRgba.resize(totalBytes);
    for (int y = 0; y < inH; ++y) {
        const uint8_t* srcRow = srcRgba + static_cast<size_t>(inY0 + y) * srcStrideBytes + static_cast<size_t>(inX0) * 4U;
        uint8_t* dstRow = outTileRgba.data() + static_cast<size_t>(y) * rowBytes;
        for (int x = 0; x < inW; ++x) {
            const uint8_t* p = srcRow + static_cast<size_t>(x) * 4U;
            uint8_t* d = dstRow + static_cast<size_t>(x) * 4U;
            const uint8_t a = p[3];
            if (a == 255) {
                d[0] = p[0];
                d[1] = p[1];
                d[2] = p[2];
                d[3] = 255;
            } else if (a == 0) {
                d[0] = 0;
                d[1] = 0;
                d[2] = 0;
                d[3] = 0;
            } else {
                d[0] = static_cast<uint8_t>(std::min(255, (static_cast<int>(p[0]) * 255 + a / 2) / a));
                d[1] = static_cast<uint8_t>(std::min(255, (static_cast<int>(p[1]) * 255 + a / 2) / a));
                d[2] = static_cast<uint8_t>(std::min(255, (static_cast<int>(p[2]) * 255 + a / 2) / a));
                d[3] = a;
            }
        }
    }
    return true;
}

#if HAS_NCNN_VULKAN
ComputeMode configureNetOptions(
    ncnn::Net& net,
    ComputeMode requestedMode,
    bool vulkanReady,
    bool preferVulkan,
    bool cpuFp32Only,
    std::string& outBackendInfo
) {
    net.opt = ncnn::Option();

    const int gpuCount = vulkanReady ? ncnn::get_gpu_count() : 0;
    const int gpuIndex = (gpuCount > 0) ? ncnn::get_default_gpu_index() : -1;
    const bool canUseVulkan = vulkanReady && gpuCount > 0 && gpuIndex >= 0 && gpuIndex < gpuCount;

    ComputeMode actualMode = ComputeMode::Cpu;
    if (canUseVulkan && requestedMode == ComputeMode::VulkanFp16) {
        actualMode = ComputeMode::VulkanFp16;
    } else if (canUseVulkan && requestedMode == ComputeMode::VulkanFp32) {
        actualMode = ComputeMode::VulkanFp32;
    } else {
        actualMode = ComputeMode::Cpu;
    }

    // Must be applied BEFORE load_param / load_model.
    // lightmode recycles intermediate blobs immediately during layer execution.
    // Disable Winograd (2x3/4x3/6x3) & SGEMM to prevent multi-GB workspace/weight spikes on
    // deep RRDBNet models (e.g. Nomos8kSC / UltraSharp at tileSize=400 in FP32) with zero quality loss.
    // Disable Net-owned local pool allocators so host pools never linger across tiles/sessions.
    net.opt.lightmode = true;
    net.opt.use_winograd_convolution = false;
    net.opt.use_winograd23_convolution = false;
    net.opt.use_winograd43_convolution = false;
    net.opt.use_winograd63_convolution = false;
    net.opt.use_sgemm_convolution = false;
    net.opt.use_local_pool_allocator = false;
    net.opt.num_threads = std::max(1, std::min(4, ncnn::get_big_cpu_count()));

    if (actualMode == ComputeMode::VulkanFp16) {
        net.opt.use_vulkan_compute = true;
        net.opt.use_fp16_packed = true;
        net.opt.use_fp16_storage = true;
        net.opt.use_fp16_arithmetic = true;
        net.set_vulkan_device(gpuIndex);
        const ncnn::GpuInfo& gpuInfo = ncnn::get_gpu_info(gpuIndex);
        const char* rawName = gpuInfo.device_name();
        const std::string deviceName = (rawName != nullptr && rawName[0] != '\0') ? rawName : "GPU";
        outBackendInfo = "NCNN + Vulkan FP16 (" + deviceName + ")";
    } else if (actualMode == ComputeMode::VulkanFp32) {
        net.opt.use_vulkan_compute = true;
        net.opt.use_fp16_packed = false;
        net.opt.use_fp16_storage = false;
        net.opt.use_fp16_arithmetic = false;
        net.opt.use_fp16_uniform = false;
        net.opt.use_cooperative_matrix = false;
        net.set_vulkan_device(gpuIndex);
        const ncnn::GpuInfo& gpuInfo = ncnn::get_gpu_info(gpuIndex);
        const char* rawName = gpuInfo.device_name();
        const std::string deviceName = (rawName != nullptr && rawName[0] != '\0') ? rawName : "GPU";
        outBackendInfo = "NCNN + Vulkan FP32 (" + deviceName + ")";
    } else {
        net.opt.use_vulkan_compute = false;
        const bool useCpuFp16 = !cpuFp32Only;
        net.opt.use_fp16_packed = useCpuFp16;
        net.opt.use_fp16_storage = useCpuFp16;
        net.opt.use_fp16_arithmetic = false;
        if (preferVulkan) {
            outBackendInfo = "NCNN + CPU (tự chuyển từ Vulkan)";
        } else if (cpuFp32Only) {
            outBackendInfo = "NCNN + CPU (FP32)";
        } else {
            outBackendInfo = "NCNN + CPU (FP16)";
        }
    }
    return actualMode;
}

jint finalizeLoadedNet(UpscalerSession* session) {
    const auto& inputs = session->net.input_indexes();
    const auto& outputs = session->net.output_indexes();
    if (inputs.empty() || outputs.empty()) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "Model missing input/output blobs");
        session->net.clear();
        return ERR_MODEL_LOAD_FAILED;
    }
    session->inputBlobIndex = inputs[0];
    session->outputBlobIndex = outputs[0];
    session->modelLoaded = true;
    return STATUS_OK;
}

jint loadFromAssetsAttempt(
    UpscalerSession* session,
    AAssetManager* mgr,
    const char* paramPath,
    const char* binPath
) {
    if (session->net.load_param(mgr, paramPath) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "load_param from assets failed: %s", safeBaseName(paramPath));
        session->net.clear();
        return ERR_MODEL_LOAD_FAILED;
    }
    if (session->cancelled.load()) {
        session->net.clear();
        return STATUS_CANCELLED;
    }
    if (session->net.load_model(mgr, binPath) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "load_model from assets failed: %s", safeBaseName(binPath));
        session->net.clear();
        return ERR_MODEL_LOAD_FAILED;
    }
    return finalizeLoadedNet(session);
}

jint loadFromFilesAttempt(
    UpscalerSession* session,
    const char* paramPath,
    const char* binPath
) {
    if (session->net.load_param(paramPath) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "load_param from file failed: %s", safeBaseName(paramPath));
        session->net.clear();
        return ERR_MODEL_LOAD_FAILED;
    }
    if (session->cancelled.load()) {
        session->net.clear();
        return STATUS_CANCELLED;
    }
    if (session->net.load_model(binPath) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "load_model from file failed: %s", safeBaseName(binPath));
        session->net.clear();
        return ERR_MODEL_LOAD_FAILED;
    }
    return finalizeLoadedNet(session);
}

jint loadCurrentModelWithMode(
    UpscalerSession* session,
    ComputeMode requestedMode,
    bool cpuFp32Only
) {
    if (session == nullptr || session->loadedSourceType == ModelSourceType::None) {
        return ERR_MODEL_LOAD_FAILED;
    }

    session->net.clear();
    session->modelLoaded = false;
    session->inputBlobIndex = -1;
    session->outputBlobIndex = -1;

    const bool vulkanReady = session->holdsVulkanRef && gVulkanAvailable;
    std::string backendInfo;
    const ComputeMode actualMode = configureNetOptions(
        session->net,
        requestedMode,
        vulkanReady,
        session->preferVulkan,
        cpuFp32Only,
        backendInfo
    );
    setComputeMode(session, actualMode);
    setBackendInfo(session, backendInfo);

    if (session->loadedSourceType == ModelSourceType::Assets) {
        if (session->assetManager == nullptr) {
            return ERR_MODEL_LOAD_FAILED;
        }
        return loadFromAssetsAttempt(
            session,
            session->assetManager,
            session->loadedParamPath.c_str(),
            session->loadedBinPath.c_str()
        );
    }

    if (session->loadedSourceType == ModelSourceType::Files) {
        return loadFromFilesAttempt(
            session,
            session->loadedParamPath.c_str(),
            session->loadedBinPath.c_str()
        );
    }

    return ERR_MODEL_LOAD_FAILED;
}

jint loadCurrentModelWithFallback(UpscalerSession* session) {
    const bool rememberedFp32 = isModelRememberedFp32(session->loadedModelKey);
    const bool forceFp32 = session->forceFp32.load();
    const bool wantsFp32 = forceFp32 || rememberedFp32;
    session->fp16OverflowFallback.store(false);

    ComputeMode initialMode = ComputeMode::Cpu;
    if (session->preferVulkan && session->holdsVulkanRef && gVulkanAvailable) {
        initialMode = wantsFp32 ? ComputeMode::VulkanFp32 : ComputeMode::VulkanFp16;
        if (wantsFp32) {
            __android_log_print(
                ANDROID_LOG_INFO,
                kLogTag,
                "Loading model directly in Vulkan FP32 (%s, forceFp32=%d, remembered=%d)",
                safeBaseName(session->loadedParamPath.c_str()),
                forceFp32 ? 1 : 0,
                rememberedFp32 ? 1 : 0
            );
        }
    }

    jint status = loadCurrentModelWithMode(session, initialMode, wantsFp32);
    if (status == ERR_MODEL_LOAD_FAILED && !session->cancelled.load()) {
        if (getComputeMode(session) == ComputeMode::VulkanFp16) {
            __android_log_print(
                ANDROID_LOG_WARN,
                kLogTag,
                "Model load failed on Vulkan FP16 (%s); retrying with Vulkan FP32",
                safeBaseName(session->loadedParamPath.c_str())
            );
            recordDiagLog("model load fallback | mode=Vulkan FP32 | ret=%d", status);
            status = loadCurrentModelWithMode(session, ComputeMode::VulkanFp32, true);
        }
        if (status == ERR_MODEL_LOAD_FAILED &&
            !session->cancelled.load() &&
            getComputeMode(session) == ComputeMode::VulkanFp32) {
            __android_log_print(
                ANDROID_LOG_WARN,
                kLogTag,
                "Model load failed on Vulkan FP32 (%s); retrying on CPU FP32",
                safeBaseName(session->loadedParamPath.c_str())
            );
            recordDiagLog("model load fallback | mode=CPU fallback | ret=%d", status);
            status = loadCurrentModelWithMode(session, ComputeMode::Cpu, true);
        }
    }
    return status;
}

class ScopedVkTileAllocators {
public:
    explicit ScopedVkTileAllocators(const ncnn::VulkanDevice* vkdev) : vkdev_(vkdev) {
        if (vkdev_ != nullptr && vkdev_->is_valid()) {
            blobAllocator_ = std::make_unique<ncnn::VkBlobAllocator>(vkdev_);
            stagingAllocator_ = std::make_unique<ncnn::VkStagingAllocator>(vkdev_);
        }
    }

    ~ScopedVkTileAllocators() {
        clear(false);
    }

    ScopedVkTileAllocators(const ScopedVkTileAllocators&) = delete;
    ScopedVkTileAllocators& operator=(const ScopedVkTileAllocators&) = delete;

    bool valid() const {
        return blobAllocator_ != nullptr && stagingAllocator_ != nullptr;
    }

    ncnn::VkBlobAllocator* blob() const { return blobAllocator_.get(); }
    ncnn::VkStagingAllocator* staging() const { return stagingAllocator_.get(); }

    void clear(bool waitIdle) {
        if (waitIdle && vkdev_ != nullptr && vkdev_->is_valid() && ncnn::vkDeviceWaitIdle != nullptr) {
            const VkDevice dev = vkdev_->vkdevice();
            if (dev != VK_NULL_HANDLE) {
                ncnn::vkDeviceWaitIdle(dev);
            }
        }
        if (stagingAllocator_) {
            stagingAllocator_->clear();
        }
        if (blobAllocator_) {
            blobAllocator_->clear();
        }
    }

private:
    const ncnn::VulkanDevice* vkdev_ = nullptr;
    std::unique_ptr<ncnn::VkBlobAllocator> blobAllocator_;
    std::unique_ptr<ncnn::VkStagingAllocator> stagingAllocator_;
};

class ScopedCpuTileAllocators {
public:
    ScopedCpuTileAllocators() {
        blobAllocator_ = std::make_unique<ncnn::PoolAllocator>();
        workspaceAllocator_ = std::make_unique<ncnn::PoolAllocator>();
        blobAllocator_->set_size_compare_ratio(0.5f);
        blobAllocator_->set_size_drop_threshold(4);
        workspaceAllocator_->set_size_compare_ratio(0.5f);
        workspaceAllocator_->set_size_drop_threshold(4);
    }

    ~ScopedCpuTileAllocators() {
        clear();
    }

    ScopedCpuTileAllocators(const ScopedCpuTileAllocators&) = delete;
    ScopedCpuTileAllocators& operator=(const ScopedCpuTileAllocators&) = delete;

    ncnn::PoolAllocator* blob() const { return blobAllocator_.get(); }
    ncnn::PoolAllocator* workspace() const { return workspaceAllocator_.get(); }

    void clear() {
        if (workspaceAllocator_) {
            workspaceAllocator_->clear();
        }
        if (blobAllocator_) {
            blobAllocator_->clear();
        }
    }

private:
    std::unique_ptr<ncnn::PoolAllocator> blobAllocator_;
    std::unique_ptr<ncnn::PoolAllocator> workspaceAllocator_;
};

void logMemorySnapshot(
    const char* stage,
    ComputeMode mode,
    int tileNum,
    int totalTiles,
    const ProcessMemorySnapshot& snap,
    const ncnn::VulkanDevice* vkdev,
    bool alsoRecordDiag
) {
    const double rssMb = kbToMb(snap.vmRssKb);
    const double hwmMb = kbToMb(snap.vmHwmKb);
    const double availMb = kbToMb(snap.memAvailKb);

    if (vkdev != nullptr && vkdev->is_valid()) {
        const uint32_t heapBudgetMb = vkdev->get_heap_budget();
        __android_log_print(
            ANDROID_LOG_INFO,
            kLogTag,
            "[%s] RAM %s (tile %d/%d): VmRSS=%.1fMB, VmHWM=%.1fMB, MemAvail=%.1fMB, vkHeapBudget=%uMB",
            computeModeName(mode),
            stage,
            tileNum,
            totalTiles,
            rssMb,
            hwmMb,
            availMb,
            heapBudgetMb
        );
        if (alsoRecordDiag) {
            recordDiagLog(
                "ram %s | tile=%d/%d | rss=%.0fMB | hwm=%.0fMB | avail=%.0fMB | vkBudget=%uMB",
                stage,
                tileNum,
                totalTiles,
                rssMb,
                hwmMb,
                availMb,
                heapBudgetMb
            );
        }
    } else {
        __android_log_print(
            ANDROID_LOG_INFO,
            kLogTag,
            "[%s] RAM %s (tile %d/%d): VmRSS=%.1fMB, VmHWM=%.1fMB, MemAvail=%.1fMB",
            computeModeName(mode),
            stage,
            tileNum,
            totalTiles,
            rssMb,
            hwmMb,
            availMb
        );
        if (alsoRecordDiag) {
            recordDiagLog(
                "ram %s | tile=%d/%d | rss=%.0fMB | hwm=%.0fMB | avail=%.0fMB",
                stage,
                tileNum,
                totalTiles,
                rssMb,
                hwmMb,
                availMb
            );
        }
    }
}

struct TileCleanupGuard {
    ncnn::Mat& inMat;
    ncnn::Mat& outMat;
    ncnn::Extractor& extractor;

    ~TileCleanupGuard() {
        outMat.release();
        inMat.release();
        extractor.clear();
    }
};

jint runModelTile(
    UpscalerSession* session,
    const std::vector<uint8_t>& tileRgba,
    int inW,
    int inH,
    ncnn::VkBlobAllocator* blobVkAllocator,
    ncnn::VkStagingAllocator* stagingVkAllocator,
    ncnn::Allocator* cpuBlobAllocator,
    ncnn::Allocator* cpuWorkspaceAllocator,
    std::vector<float>& outTileRgb,
    int& outTileW,
    int& outTileH,
    int& outNcnnRet
) {
    outTileW = 0;
    outTileH = 0;
    outNcnnRet = 0;

    if (session == nullptr || !session->modelLoaded) {
        outNcnnRet = ERR_MODEL_NOT_LOADED;
        return ERR_MODEL_NOT_LOADED;
    }

    ncnn::Mat in = ncnn::Mat::from_pixels(tileRgba.data(), ncnn::Mat::PIXEL_RGBA2RGB, inW, inH);
    if (in.empty()) {
        __android_log_print(
            ANDROID_LOG_ERROR,
            kLogTag,
            "ncnn::Mat::from_pixels allocation failed for tile %dx%d",
            inW,
            inH
        );
        outNcnnRet = -100;
        in.release();
        return ERR_OUT_OF_MEMORY;
    }

    const float normVals[3] = {1.0f / 255.0f, 1.0f / 255.0f, 1.0f / 255.0f};
    in.substract_mean_normalize(nullptr, normVals);

    ncnn::Extractor ex = session->net.create_extractor();
    ncnn::Mat out;
    TileCleanupGuard cleanupGuard{in, out, ex};

    ex.set_light_mode(true);
    if (blobVkAllocator != nullptr) {
        ex.set_blob_vkallocator(blobVkAllocator);
        ex.set_workspace_vkallocator(blobVkAllocator);
    }
    if (stagingVkAllocator != nullptr) {
        ex.set_staging_vkallocator(stagingVkAllocator);
    }
    if (cpuBlobAllocator != nullptr) {
        ex.set_blob_allocator(cpuBlobAllocator);
    }
    if (cpuWorkspaceAllocator != nullptr) {
        ex.set_workspace_allocator(cpuWorkspaceAllocator);
    }

    const int inputRet = ex.input(session->inputBlobIndex, in);
    if (inputRet != 0) {
        __android_log_print(
            ANDROID_LOG_ERROR,
            kLogTag,
            "ncnn Extractor input failed (ret=%d, in=%dx%d)",
            inputRet,
            inW,
            inH
        );
        outNcnnRet = inputRet;
        return (inputRet == -100) ? ERR_OUT_OF_MEMORY : ERR_INFERENCE_FAILED;
    }

    const int extractRet = ex.extract(session->outputBlobIndex, out);
    // Drop input Mat and Extractor internal blobs immediately once output Mat is extracted.
    in.release();
    ex.clear();

    if (extractRet != 0) {
        __android_log_print(
            ANDROID_LOG_ERROR,
            kLogTag,
            "ncnn Extractor extract failed (ret=%d, in=%dx%d)",
            extractRet,
            inW,
            inH
        );
        outNcnnRet = extractRet;
        return (extractRet == -100) ? ERR_OUT_OF_MEMORY : ERR_INFERENCE_FAILED;
    }

    if (out.empty() || out.c < 3 || out.w <= 0 || out.h <= 0 ||
        out.elemsize != sizeof(float) || out.elempack != 1) {
        __android_log_print(
            ANDROID_LOG_ERROR,
            kLogTag,
            "ncnn Extractor returned empty/invalid output (w=%d, h=%d, c=%d, elemsize=%zu, elempack=%d)",
            out.w,
            out.h,
            out.c,
            out.elemsize,
            out.elempack
        );
        outNcnnRet = -1;
        return ERR_INFERENCE_FAILED;
    }

    if (out.w > kMaxTileOutEdge ||
        out.h > kMaxTileOutEdge ||
        static_cast<uint64_t>(out.w) * static_cast<uint64_t>(out.h) > kMaxTileOutPixels) {
        __android_log_print(
            ANDROID_LOG_ERROR,
            kLogTag,
            "ncnn Extractor output dimensions exceed safe limits (w=%d, h=%d)",
            out.w,
            out.h
        );
        outNcnnRet = -1;
        return ERR_OUT_OF_MEMORY;
    }

    outTileW = out.w;
    outTileH = out.h;
    size_t totalValues = 0;
    if (!checkedMul3Size(static_cast<size_t>(outTileW), static_cast<size_t>(outTileH), 3U, totalValues)) {
        outNcnnRet = -100;
        return ERR_OUT_OF_MEMORY;
    }
    outTileRgb.resize(totalValues);

    size_t nonFiniteCount = 0;
    {
        const ncnn::Mat ch0 = out.channel(0);
        const ncnn::Mat ch1 = out.channel(1);
        const ncnn::Mat ch2 = out.channel(2);

        for (int y = 0; y < outTileH; ++y) {
            const float* rRow = ch0.row(y);
            const float* gRow = ch1.row(y);
            const float* bRow = ch2.row(y);
            float* dstRow = outTileRgb.data() + static_cast<size_t>(y) * static_cast<size_t>(outTileW) * 3;
            for (int x = 0; x < outTileW; ++x) {
                const float r = rRow[x];
                const float g = gRow[x];
                const float b = bRow[x];
                if (std::isfinite(r)) {
                    dstRow[x * 3 + 0] = std::clamp(r, 0.0f, 1.0f) * 255.0f;
                } else {
                    dstRow[x * 3 + 0] = 0.0f;
                    ++nonFiniteCount;
                }
                if (std::isfinite(g)) {
                    dstRow[x * 3 + 1] = std::clamp(g, 0.0f, 1.0f) * 255.0f;
                } else {
                    dstRow[x * 3 + 1] = 0.0f;
                    ++nonFiniteCount;
                }
                if (std::isfinite(b)) {
                    dstRow[x * 3 + 2] = std::clamp(b, 0.0f, 1.0f) * 255.0f;
                } else {
                    dstRow[x * 3 + 2] = 0.0f;
                    ++nonFiniteCount;
                }
            }
        }
    }

    // Release temporary ncnn::Mat buffers and clear extractor immediately after each tile.
    out.release();
    in.release();
    ex.clear();

    if (nonFiniteCount > 0) {
        const ComputeMode mode = getComputeMode(session);
        if (mode == ComputeMode::VulkanFp16) {
            __android_log_print(
                ANDROID_LOG_WARN,
                kLogTag,
                "Vulkan FP16 output contained %zu/%zu non-finite values; retrying with Vulkan FP32",
                nonFiniteCount,
                totalValues
            );
            return ERR_NON_FINITE_OUTPUT;
        }
        if (mode == ComputeMode::VulkanFp32) {
            __android_log_print(
                ANDROID_LOG_ERROR,
                kLogTag,
                "Vulkan FP32 output contained %zu/%zu non-finite values; triggering CPU fallback",
                nonFiniteCount,
                totalValues
            );
            return ERR_NON_FINITE_OUTPUT;
        }
        __android_log_print(
            ANDROID_LOG_WARN,
            kLogTag,
            "CPU output contained %zu/%zu non-finite values; clamping to 0",
            nonFiniteCount,
            totalValues
        );
    }

    return STATUS_OK;
}
#else
jint runModelTile(
    UpscalerSession*,
    const std::vector<uint8_t>&,
    int,
    int,
    std::vector<float>&,
    int&,
    int&,
    int&
) {
    return ERR_NCNN_NOT_LINKED;
}
#endif

jint emitProgress(
    JNIEnv* env,
    jobject callback,
    jmethodID onProgressMethod,
    UpscalerSession* session,
    int completedTiles,
    int totalTiles,
    float fraction
) {
    if (callback == nullptr || onProgressMethod == nullptr) {
        return STATUS_OK;
    }
    env->CallVoidMethod(
        callback,
        onProgressMethod,
        static_cast<jint>(completedTiles),
        static_cast<jint>(totalTiles),
        static_cast<jfloat>(std::clamp(fraction, 0.0f, 1.0f))
    );
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return session->cancelled.load() ? STATUS_CANCELLED : ERR_INFERENCE_FAILED;
    }
    return STATUS_OK;
}

#if HAS_NCNN_VULKAN
jint runUpscalePass(
    JNIEnv* env,
    UpscalerSession* session,
    const ScopedBitmapLock& srcLock,
    const ScopedBitmapLock& dstLock,
    const upscaler4k::TilePlan& plan,
    int effectiveTileSize,
    int effectiveTilePad,
    float blendOriginal,
    jobject progressCallback,
    jmethodID onProgressMethod,
    int& outLastNcnnRet
) {
    outLastNcnnRet = 0;

    const int srcW = static_cast<int>(srcLock.info().width);
    const int srcH = static_cast<int>(srcLock.info().height);
    const int outW = static_cast<int>(dstLock.info().width);
    const int outH = static_cast<int>(dstLock.info().height);
    const int totalTiles = static_cast<int>(plan.tiles.size());
    const ComputeMode mode = getComputeMode(session);
    const bool useVulkan = (mode == ComputeMode::VulkanFp16 || mode == ComputeMode::VulkanFp32);
    const ncnn::VulkanDevice* vkdev = useVulkan ? session->net.vulkan_device() : nullptr;

    recordDiagLog(
        "pass start | mode=%s | tileSize=%d | tilePad=%d | tiles=%d",
        diagModeName(session, mode),
        effectiveTileSize,
        effectiveTilePad,
        totalTiles
    );

    if (vkdev != nullptr && vkdev->is_valid()) {
        const uint32_t heapBudgetMb = vkdev->get_heap_budget();
        const uint64_t maxStorageRangeMb =
            static_cast<uint64_t>(vkdev->info.physicalDeviceProperties().limits.maxStorageBufferRange) /
            (1024ULL * 1024ULL);
        __android_log_print(
            ANDROID_LOG_INFO,
            kLogTag,
            "[%s] upscale pass start: %dx%d -> %dx%d, tiles=%d (%dx%d), tileSize=%d, tilePad=%d, lightmode=%d, winograd=%d, sgemm=%d, localPool=%d, heapBudget=%uMB, maxStorageBuffer=%lluMB",
            computeModeName(mode),
            srcW,
            srcH,
            outW,
            outH,
            totalTiles,
            plan.tilesX,
            plan.tilesY,
            effectiveTileSize,
            effectiveTilePad,
            session->net.opt.lightmode ? 1 : 0,
            session->net.opt.use_winograd_convolution ? 1 : 0,
            session->net.opt.use_sgemm_convolution ? 1 : 0,
            session->net.opt.use_local_pool_allocator ? 1 : 0,
            heapBudgetMb,
            static_cast<unsigned long long>(maxStorageRangeMb)
        );
    } else {
        __android_log_print(
            ANDROID_LOG_INFO,
            kLogTag,
            "[%s] upscale pass start: %dx%d -> %dx%d, tiles=%d (%dx%d), tileSize=%d, tilePad=%d, lightmode=%d, winograd=%d, sgemm=%d, localPool=%d",
            computeModeName(mode),
            srcW,
            srcH,
            outW,
            outH,
            totalTiles,
            plan.tilesX,
            plan.tilesY,
            effectiveTileSize,
            effectiveTilePad,
            session->net.opt.lightmode ? 1 : 0,
            session->net.opt.use_winograd_convolution ? 1 : 0,
            session->net.opt.use_sgemm_convolution ? 1 : 0,
            session->net.opt.use_local_pool_allocator ? 1 : 0
        );
    }

    logMemorySnapshot("before_pass", mode, 0, totalTiles, readProcessMemorySnapshot(), vkdev, true);

    std::unique_ptr<ScopedVkTileAllocators> vkAllocators;
    std::unique_ptr<ScopedCpuTileAllocators> cpuAllocators;
    std::unique_ptr<upscaler4k::BandAccumulator> accumulator;

    auto releasePassAllocators = [&](bool waitIdle) {
        if (vkAllocators) {
            vkAllocators->clear(waitIdle);
        }
        if (cpuAllocators) {
            cpuAllocators->clear();
        }
    };

    try {
        if (vkdev != nullptr && vkdev->is_valid()) {
            vkAllocators = std::make_unique<ScopedVkTileAllocators>(vkdev);
        } else {
            cpuAllocators = std::make_unique<ScopedCpuTileAllocators>();
        }
        accumulator = std::make_unique<upscaler4k::BandAccumulator>(outW, plan.bandHeight);

        jint progressStatus = emitProgress(env, progressCallback, onProgressMethod, session, 0, totalTiles, 0.0f);
        if (progressStatus != STATUS_OK) {
            releasePassAllocators(false);
            accumulator->clear();
            return progressStatus;
        }

        std::vector<uint8_t> tileRgba;
        std::vector<float> tileOutRgb;
        int completedTiles = 0;
        int flushedY = 0;
        int prevTileInW = 0;
        int prevTileInH = 0;

        for (int ty = 0; ty < plan.tilesY; ++ty) {
            for (int tx = 0; tx < plan.tilesX; ++tx) {
                if (session->cancelled.load()) {
                    releasePassAllocators(false);
                    accumulator->clear();
                    return STATUS_CANCELLED;
                }

                const upscaler4k::TileSpec& tile =
                    plan.tiles[static_cast<size_t>(ty) * static_cast<size_t>(plan.tilesX) + static_cast<size_t>(tx)];
                const int inW = tile.inX1 - tile.inX0;
                const int inH = tile.inY1 - tile.inY0;
                const int tileNum = completedTiles + 1;

                // When tile dimensions change (e.g. top-left 408x408 -> top-edge 416x408 -> interior 416x416),
                // clear pooled blocks BEFORE allocating the new shape so VkBlobAllocator never strands
                // multi-hundred-MB blocks that cannot fit slightly larger tiles.
                if (prevTileInW > 0 && (inW != prevTileInW || inH != prevTileInH)) {
                    releasePassAllocators(true);
                    __android_log_print(
                        ANDROID_LOG_INFO,
                        kLogTag,
                        "[%s] Cleared tile allocators on tile shape change (%dx%d -> %dx%d) before tile %d/%d",
                        computeModeName(mode),
                        prevTileInW,
                        prevTileInH,
                        inW,
                        inH,
                        tileNum,
                        totalTiles
                    );
                }
                prevTileInW = inW;
                prevTileInH = inH;

                if (!extractTileRgba(
                        srcLock.pixels(),
                        srcW,
                        srcH,
                        srcLock.info().stride,
                        tile.inX0,
                        tile.inY0,
                        inW,
                        inH,
                        tileRgba)) {
                    releasePassAllocators(false);
                    accumulator->clear();
                    return ERR_INVALID_ARGS;
                }

                __android_log_print(
                    ANDROID_LOG_INFO,
                    kLogTag,
                    "[%s] tile %d/%d start (tileSize=%d, tilePad=%d, in=%dx%d)",
                    computeModeName(mode),
                    tileNum,
                    totalTiles,
                    effectiveTileSize,
                    effectiveTilePad,
                    inW,
                    inH
                );

                int tileOutW = 0;
                int tileOutH = 0;
                int tileNcnnRet = 0;
                const jint inferStatus = runModelTile(
                    session,
                    tileRgba,
                    inW,
                    inH,
                    vkAllocators ? vkAllocators->blob() : nullptr,
                    vkAllocators ? vkAllocators->staging() : nullptr,
                    cpuAllocators ? cpuAllocators->blob() : nullptr,
                    cpuAllocators ? cpuAllocators->workspace() : nullptr,
                    tileOutRgb,
                    tileOutW,
                    tileOutH,
                    tileNcnnRet
                );
                outLastNcnnRet = tileNcnnRet;

                __android_log_print(
                    inferStatus == STATUS_OK ? ANDROID_LOG_INFO : ANDROID_LOG_WARN,
                    kLogTag,
                    "[%s] tile %d/%d done (tileSize=%d, ret=%d, status=%d, out=%dx%d)",
                    computeModeName(mode),
                    tileNum,
                    totalTiles,
                    effectiveTileSize,
                    tileNcnnRet,
                    inferStatus,
                    tileOutW,
                    tileOutH
                );

                if (inferStatus != STATUS_OK || tileOutW <= 0 || tileOutH <= 0) {
                    recordDiagLog(
                        "tile failed %d/%d | mode=%s | tileSize=%d | status=%d | ret=%d",
                        tileNum,
                        totalTiles,
                        diagModeName(session, mode),
                        effectiveTileSize,
                        inferStatus,
                        tileNcnnRet
                    );
                    std::vector<float>().swap(tileOutRgb);
                    releasePassAllocators(true);
                    accumulator->clear();
                    return (inferStatus != STATUS_OK) ? inferStatus : ERR_INFERENCE_FAILED;
                }

                if (session->cancelled.load()) {
                    std::vector<float>().swap(tileOutRgb);
                    releasePassAllocators(false);
                    accumulator->clear();
                    return STATUS_CANCELLED;
                }

                accumulator->accumulateTile(tile, srcW, srcH, outW, outH, tileOutRgb.data(), tileOutW, tileOutH);
                // Release tile float buffer immediately after accumulating into the streaming ring buffer.
                std::vector<float>().swap(tileOutRgb);

                ++completedTiles;

                const ProcessMemorySnapshot memAfterTile = readProcessMemorySnapshot();
                const bool shouldLogRam =
                    (completedTiles == 1) ||
                    (completedTiles % kRamLogIntervalTiles == 0) ||
                    (completedTiles == totalTiles);
                if (shouldLogRam) {
                    logMemorySnapshot(
                        completedTiles == 1 ? "after_tile_1" : "after_tile",
                        mode,
                        completedTiles,
                        totalTiles,
                        memAfterTile,
                        vkdev,
                        completedTiles == 1
                    );
                }

                const bool rssAboveThreshold =
                    memAfterTile.vmRssKb >= kAllocatorClearRssThresholdKb;
                const bool availBelowThreshold =
                    memAfterTile.memAvailKb > 0 &&
                    memAfterTile.memAvailKb <= kAllocatorClearAvailMemThresholdKb;
                const bool periodicClearDue =
                    (completedTiles % kAllocatorPeriodicClearTiles == 0) &&
                    (completedTiles < totalTiles);

                if ((rssAboveThreshold || availBelowThreshold || periodicClearDue) &&
                    completedTiles < totalTiles) {
                    releasePassAllocators(true);
                    if (rssAboveThreshold || availBelowThreshold) {
                        const ProcessMemorySnapshot memAfterClear = readProcessMemorySnapshot();
                        __android_log_print(
                            ANDROID_LOG_INFO,
                            kLogTag,
                            "[%s] Trimmed allocators after tile %d/%d (pressure: rss=%.1fMB->%.1fMB, avail=%.1fMB->%.1fMB)",
                            computeModeName(mode),
                            completedTiles,
                            totalTiles,
                            kbToMb(memAfterTile.vmRssKb),
                            kbToMb(memAfterClear.vmRssKb),
                            kbToMb(memAfterTile.memAvailKb),
                            kbToMb(memAfterClear.memAvailKb)
                        );
                    }
                }

                const float fraction = static_cast<float>(completedTiles) / static_cast<float>(totalTiles);
                progressStatus = emitProgress(env, progressCallback, onProgressMethod, session, completedTiles, totalTiles, fraction);
                if (progressStatus != STATUS_OK) {
                    releasePassAllocators(false);
                    accumulator->clear();
                    return progressStatus;
                }
            }

            const int flushEndY = plan.rowFlushEndY[static_cast<size_t>(ty)];
            if (flushEndY > flushedY) {
                accumulator->flushRows(
                    flushedY,
                    flushEndY,
                    srcLock.pixels(),
                    srcW,
                    srcH,
                    srcLock.info().stride,
                    dstLock.pixels(),
                    outW,
                    outH,
                    dstLock.info().stride,
                    blendOriginal
                );
                flushedY = flushEndY;
            }
        }

        if (flushedY < outH) {
            accumulator->flushRows(
                flushedY,
                outH,
                srcLock.pixels(),
                srcW,
                srcH,
                srcLock.info().stride,
                dstLock.pixels(),
                outW,
                outH,
                dstLock.info().stride,
                blendOriginal
            );
        }

        std::vector<uint8_t>().swap(tileRgba);
        std::vector<float>().swap(tileOutRgb);
        releasePassAllocators(true);
        accumulator->clear();
        logMemorySnapshot("after_pass", mode, completedTiles, totalTiles, readProcessMemorySnapshot(), vkdev, true);
        return session->cancelled.load() ? STATUS_CANCELLED : STATUS_OK;
    } catch (const std::bad_alloc&) {
        outLastNcnnRet = -100;
        recordDiagLog(
            "pass OOM | mode=%s | tileSize=%d | ret=%d",
            diagModeName(session, mode),
            effectiveTileSize,
            outLastNcnnRet
        );
        releasePassAllocators(true);
        if (accumulator) {
            accumulator->clear();
        }
        __android_log_print(
            ANDROID_LOG_ERROR,
            kLogTag,
            "[%s] Out of memory during upscale pass (tileSize=%d, tilePad=%d)",
            computeModeName(mode),
            effectiveTileSize,
            effectiveTilePad
        );
        return ERR_OUT_OF_MEMORY;
    } catch (...) {
        outLastNcnnRet = -1;
        recordDiagLog(
            "pass exception | mode=%s | tileSize=%d | ret=%d",
            diagModeName(session, mode),
            effectiveTileSize,
            outLastNcnnRet
        );
        releasePassAllocators(true);
        if (accumulator) {
            accumulator->clear();
        }
        __android_log_print(
            ANDROID_LOG_ERROR,
            kLogTag,
            "[%s] Unexpected native error during upscale pass (tileSize=%d, tilePad=%d)",
            computeModeName(mode),
            effectiveTileSize,
            effectiveTilePad
        );
        return ERR_INFERENCE_FAILED;
    }
}
#endif

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_upscaler4k_engine_NcnnNativeBridge_nativeIsNcnnLinked(JNIEnv*, jobject) {
#if HAS_NCNN_VULKAN
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

JNIEXPORT jlong JNICALL
Java_com_upscaler4k_engine_NcnnNativeBridge_nativeCreate(JNIEnv*, jobject, jboolean preferVulkan) {
    try {
        auto* session = new UpscalerSession();
        session->preferVulkan = (preferVulkan == JNI_TRUE);
#if HAS_NCNN_VULKAN
        bool vulkanReady = false;
        if (session->preferVulkan) {
            vulkanReady = acquireVulkanInstance();
            session->holdsVulkanRef = true;
        } else {
            session->holdsVulkanRef = false;
        }
        std::string backendInfo;
        const ComputeMode initialMode = session->preferVulkan ? ComputeMode::VulkanFp16 : ComputeMode::Cpu;
        const ComputeMode actualMode = configureNetOptions(
            session->net,
            initialMode,
            vulkanReady,
            session->preferVulkan,
            false,
            backendInfo
        );
        setComputeMode(session, actualMode);
        setBackendInfo(session, backendInfo);
#else
        session->holdsVulkanRef = false;
        setComputeMode(session, ComputeMode::Cpu);
        setBackendInfo(session, "NCNN chưa liên kết (thiếu prebuilt)");
#endif
        return reinterpret_cast<jlong>(session);
    } catch (const std::bad_alloc&) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "Failed to allocate UpscalerSession");
        return 0;
    } catch (...) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "Unexpected error creating UpscalerSession");
        return 0;
    }
}

JNIEXPORT jstring JNICALL
Java_com_upscaler4k_engine_NcnnNativeBridge_nativeGetBackendInfo(JNIEnv* env, jobject, jlong handle) {
    auto* session = toSession(handle);
    if (session == nullptr) {
#if HAS_NCNN_VULKAN
        return env->NewStringUTF("NCNN + Vulkan (FP16)");
#else
        return env->NewStringUTF("NCNN chưa liên kết (thiếu prebuilt)");
#endif
    }
    const std::string info = getBackendInfo(session);
    return env->NewStringUTF(info.c_str());
}

JNIEXPORT jboolean JNICALL
Java_com_upscaler4k_engine_NcnnNativeBridge_nativeIsUsingVulkan(JNIEnv*, jobject, jlong handle) {
    auto* session = toSession(handle);
    if (session == nullptr) {
        return JNI_FALSE;
    }
    return session->usingVulkan.load() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_upscaler4k_engine_NcnnNativeBridge_nativeSetForceFp32(JNIEnv*, jobject, jlong handle, jboolean forceFp32) {
    auto* session = toSession(handle);
    if (session != nullptr) {
        session->forceFp32.store(forceFp32 == JNI_TRUE);
    }
}

JNIEXPORT jboolean JNICALL
Java_com_upscaler4k_engine_NcnnNativeBridge_nativeDidFallbackToFp32(JNIEnv*, jobject, jlong handle) {
    auto* session = toSession(handle);
    if (session == nullptr) {
        return JNI_FALSE;
    }
    return session->fp16OverflowFallback.load() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_upscaler4k_engine_NcnnNativeBridge_nativeLoadModelFromAssets(
    JNIEnv* env,
    jobject,
    jlong handle,
    jobject assetManagerObj,
    jstring paramAssetPath,
    jstring binAssetPath
) {
    auto* session = toSession(handle);
    if (session == nullptr || assetManagerObj == nullptr || paramAssetPath == nullptr || binAssetPath == nullptr) {
        return ERR_INVALID_ARGS;
    }

#if !HAS_NCNN_VULKAN
    (void)env;
    return ERR_NCNN_NOT_LINKED;
#else
    std::lock_guard<std::mutex> lock(session->workMutex);
    try {
        if (session->cancelled.load()) {
            return STATUS_CANCELLED;
        }

        AAssetManager* mgr = AAssetManager_fromJava(env, assetManagerObj);
        ScopedJniUtf paramPath(env, paramAssetPath);
        ScopedJniUtf binPath(env, binAssetPath);
        if (mgr == nullptr || !paramPath.valid() || !binPath.valid()) {
            return ERR_INVALID_ARGS;
        }

        jobject newAssetMgrRef = env->NewGlobalRef(assetManagerObj);
        if (newAssetMgrRef == nullptr) {
            return ERR_OUT_OF_MEMORY;
        }

        clearAssetManagerRef(env, session);
        session->assetManagerGlobalRef = newAssetMgrRef;
        session->assetManager = mgr;
        session->loadedSourceType = ModelSourceType::Assets;
        session->loadedParamPath = paramPath.c_str();
        session->loadedBinPath = binPath.c_str();
        session->loadedModelKey = makeModelKey(ModelSourceType::Assets, paramPath.c_str(), binPath.c_str());

        return loadCurrentModelWithFallback(session);
    } catch (const std::bad_alloc&) {
        session->net.clear();
        session->modelLoaded = false;
        return ERR_OUT_OF_MEMORY;
    } catch (...) {
        session->net.clear();
        session->modelLoaded = false;
        return ERR_MODEL_LOAD_FAILED;
    }
#endif
}

JNIEXPORT jint JNICALL
Java_com_upscaler4k_engine_NcnnNativeBridge_nativeLoadModelFromFiles(
    JNIEnv* env,
    jobject,
    jlong handle,
    jstring paramFilePath,
    jstring binFilePath
) {
    auto* session = toSession(handle);
    if (session == nullptr || paramFilePath == nullptr || binFilePath == nullptr) {
        return ERR_INVALID_ARGS;
    }

#if !HAS_NCNN_VULKAN
    (void)env;
    return ERR_NCNN_NOT_LINKED;
#else
    std::lock_guard<std::mutex> lock(session->workMutex);
    try {
        if (session->cancelled.load()) {
            return STATUS_CANCELLED;
        }

        ScopedJniUtf paramPath(env, paramFilePath);
        ScopedJniUtf binPath(env, binFilePath);
        if (!paramPath.valid() || !binPath.valid()) {
            return ERR_INVALID_ARGS;
        }

        clearAssetManagerRef(env, session);
        session->loadedSourceType = ModelSourceType::Files;
        session->loadedParamPath = paramPath.c_str();
        session->loadedBinPath = binPath.c_str();
        session->loadedModelKey = makeModelKey(ModelSourceType::Files, paramPath.c_str(), binPath.c_str());

        return loadCurrentModelWithFallback(session);
    } catch (const std::bad_alloc&) {
        session->net.clear();
        session->modelLoaded = false;
        return ERR_OUT_OF_MEMORY;
    } catch (...) {
        session->net.clear();
        session->modelLoaded = false;
        return ERR_MODEL_LOAD_FAILED;
    }
#endif
}

JNIEXPORT jint JNICALL
Java_com_upscaler4k_engine_NcnnNativeBridge_nativeUpscaleBitmap(
    JNIEnv* env,
    jobject,
    jlong handle,
    jobject inputBitmap,
    jobject outputBitmap,
    jint tileSize,
    jint tilePad,
    jint blendOriginalPercent,
    jobject progressCallback
) {
    auto* session = toSession(handle);
    if (session == nullptr || inputBitmap == nullptr || outputBitmap == nullptr) {
        return ERR_INVALID_ARGS;
    }

    std::lock_guard<std::mutex> lock(session->workMutex);

    if (session->cancelled.load()) {
        return STATUS_CANCELLED;
    }

#if !HAS_NCNN_VULKAN
    (void)env;
    (void)tileSize;
    (void)tilePad;
    (void)blendOriginalPercent;
    (void)progressCallback;
    return ERR_NCNN_NOT_LINKED;
#else
    if (!session->modelLoaded) {
        return ERR_MODEL_NOT_LOADED;
    }

    try {
        ScopedBitmapLock srcLock(env, inputBitmap);
        ScopedBitmapLock dstLock(env, outputBitmap);
        if (!srcLock.isLocked() || !dstLock.isLocked()) {
            return ERR_BITMAP_LOCK_FAILED;
        }

        const uint32_t rawSrcW = srcLock.info().width;
        const uint32_t rawSrcH = srcLock.info().height;
        const uint32_t rawOutW = dstLock.info().width;
        const uint32_t rawOutH = dstLock.info().height;

        if (rawSrcW == 0 || rawSrcH == 0 || rawOutW == 0 || rawOutH == 0 ||
            rawSrcW > kMaxNativeEdge || rawSrcH > kMaxNativeEdge ||
            rawOutW > kMaxNativeEdge || rawOutH > kMaxNativeEdge) {
            return ERR_INVALID_ARGS;
        }

        const uint64_t srcPixels = static_cast<uint64_t>(rawSrcW) * static_cast<uint64_t>(rawSrcH);
        const uint64_t outPixels = static_cast<uint64_t>(rawOutW) * static_cast<uint64_t>(rawOutH);
        if (srcPixels > kMaxNativePixels || outPixels > kMaxNativePixels) {
            return ERR_INVALID_ARGS;
        }

        size_t srcMinRowBytes = 0;
        size_t dstMinRowBytes = 0;
        if (!checkedMulSize(static_cast<size_t>(rawSrcW), 4U, srcMinRowBytes) ||
            !checkedMulSize(static_cast<size_t>(rawOutW), 4U, dstMinRowBytes) ||
            srcLock.info().stride < srcMinRowBytes ||
            dstLock.info().stride < dstMinRowBytes) {
            return ERR_INVALID_ARGS;
        }

        const int srcW = static_cast<int>(rawSrcW);
        const int srcH = static_cast<int>(rawSrcH);
        const int outW = static_cast<int>(rawOutW);
        const int outH = static_cast<int>(rawOutH);

        const int requestedTileSize = std::clamp(static_cast<int>(tileSize), kMinTileSize, kMaxTileSize);
        const int requestedTilePad = std::clamp(static_cast<int>(tilePad), kMinTilePad, kMaxTilePad);
        const float blendOriginal = std::clamp(static_cast<float>(blendOriginalPercent), 0.0f, 100.0f) / 100.0f;

        jmethodID onProgressMethod = nullptr;
        if (progressCallback != nullptr) {
            jclass cbClass = env->GetObjectClass(progressCallback);
            if (cbClass != nullptr) {
                onProgressMethod = env->GetMethodID(cbClass, "onProgress", "(IIF)V");
                env->DeleteLocalRef(cbClass);
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    onProgressMethod = nullptr;
                }
            }
        }

        int currentTileSize = requestedTileSize;
        jint status = ERR_INFERENCE_FAILED;
        while (true) {
            if (session->cancelled.load()) {
                status = STATUS_CANCELLED;
                break;
            }

            const int effectiveTilePad = computeEffectiveTilePad(currentTileSize, requestedTilePad);
            if (effectiveTilePad != requestedTilePad) {
                __android_log_print(
                    ANDROID_LOG_INFO,
                    kLogTag,
                    "Auto-reducing tilePad from %d to %d for tileSize=%d",
                    requestedTilePad,
                    effectiveTilePad,
                    currentTileSize
                );
            }

            const upscaler4k::TilePlan plan =
                upscaler4k::buildTilePlan(srcW, srcH, outW, outH, currentTileSize, effectiveTilePad);
            if (plan.tiles.empty()) {
                status = ERR_INVALID_ARGS;
                break;
            }

            int lastNcnnRet = 0;
            status = runUpscalePass(
                env,
                session,
                srcLock,
                dstLock,
                plan,
                currentTileSize,
                effectiveTilePad,
                blendOriginal,
                progressCallback,
                onProgressMethod,
                lastNcnnRet
            );

            if (status == STATUS_OK) {
                recordDiagLog(
                    "pass done | mode=%s | tileSize=%d | ret=0",
                    diagModeName(session, getComputeMode(session)),
                    currentTileSize
                );
                break;
            }
            if (status == STATUS_CANCELLED) {
                recordDiagLog(
                    "pass cancelled | mode=%s | tileSize=%d | ret=%d",
                    diagModeName(session, getComputeMode(session)),
                    currentTileSize,
                    status
                );
                break;
            }
            if (session->cancelled.load()) {
                status = STATUS_CANCELLED;
                break;
            }
            if (status != ERR_NON_FINITE_OUTPUT &&
                status != ERR_INFERENCE_FAILED &&
                status != ERR_OUT_OF_MEMORY) {
                break;
            }

            const ComputeMode failedMode = getComputeMode(session);

            // On GPU inference/allocation failure, safely step down tileSize (400 -> 256 -> 192 -> 128) and retry.
            if ((status == ERR_INFERENCE_FAILED || status == ERR_OUT_OF_MEMORY) &&
                (failedMode == ComputeMode::VulkanFp16 || failedMode == ComputeMode::VulkanFp32)) {
                const int smallerTileSize = nextLowerTileSize(currentTileSize);
                if (smallerTileSize > 0) {
                    __android_log_print(
                        ANDROID_LOG_WARN,
                        kLogTag,
                        "[%s] GPU tile error (status=%d, ret=%d) at tileSize=%d; stepping down tileSize %d -> %d and retrying",
                        computeModeName(failedMode),
                        status,
                        lastNcnnRet,
                        currentTileSize,
                        currentTileSize,
                        smallerTileSize
                    );
                    recordDiagLog(
                        "tileSize stepdown %d->%d | mode=%s | status=%d | ret=%d",
                        currentTileSize,
                        smallerTileSize,
                        diagModeName(session, failedMode),
                        status,
                        lastNcnnRet
                    );
                    clearBitmapPixels(dstLock);

                    if (!session->modelLoaded) {
                        const jint reloadStatus = loadCurrentModelWithMode(
                            session,
                            failedMode,
                            failedMode == ComputeMode::VulkanFp32
                        );
                        if (reloadStatus == STATUS_CANCELLED || session->cancelled.load()) {
                            status = STATUS_CANCELLED;
                            break;
                        }
                        if (reloadStatus == STATUS_OK) {
                            currentTileSize = smallerTileSize;
                            continue;
                        }
                        // Fall through to backend fallback if reloading on GPU failed.
                    } else {
                        currentTileSize = smallerTileSize;
                        continue;
                    }
                }
            }

            // On CPU OOM, also try stepping down tileSize before giving up.
            if (status == ERR_OUT_OF_MEMORY && failedMode == ComputeMode::Cpu) {
                const int smallerTileSize = nextLowerTileSize(currentTileSize);
                if (smallerTileSize > 0) {
                    __android_log_print(
                        ANDROID_LOG_WARN,
                        kLogTag,
                        "[CPU] OOM at tileSize=%d; stepping down tileSize %d -> %d and retrying",
                        currentTileSize,
                        currentTileSize,
                        smallerTileSize
                    );
                    recordDiagLog(
                        "tileSize stepdown %d->%d | mode=%s | status=%d | ret=%d",
                        currentTileSize,
                        smallerTileSize,
                        diagModeName(session, failedMode),
                        status,
                        lastNcnnRet
                    );
                    clearBitmapPixels(dstLock);
                    currentTileSize = smallerTileSize;
                    continue;
                }
            }

            if (failedMode == ComputeMode::VulkanFp16) {
                if (status == ERR_NON_FINITE_OUTPUT) {
                    rememberModelNeedsFp32(session->loadedModelKey);
                    session->fp16OverflowFallback.store(true);
                    recordDiagLog(
                        "fallback Vulkan FP16->Vulkan FP32 (fp16 overflow) | tileSize=%d | ret=%d",
                        currentTileSize,
                        status
                    );
                } else {
                    __android_log_print(
                        ANDROID_LOG_WARN,
                        kLogTag,
                        "Vulkan FP16 inference failed at tileSize=%d (status=%d, ret=%d); retrying with Vulkan FP32",
                        currentTileSize,
                        status,
                        lastNcnnRet
                    );
                    recordDiagLog(
                        "fallback Vulkan FP16->Vulkan FP32 | tileSize=%d | status=%d | ret=%d",
                        currentTileSize,
                        status,
                        lastNcnnRet
                    );
                }

                clearBitmapPixels(dstLock);
                jint reloadStatus = loadCurrentModelWithMode(session, ComputeMode::VulkanFp32, true);
                if (reloadStatus == STATUS_CANCELLED || session->cancelled.load()) {
                    status = STATUS_CANCELLED;
                    break;
                }
                if (reloadStatus == STATUS_OK) {
                    __android_log_print(
                        ANDROID_LOG_INFO,
                        kLogTag,
                        "Reloaded model in %s (%s); restarting upscale pass at tileSize=%d",
                        getBackendInfo(session).c_str(),
                        safeBaseName(session->loadedParamPath.c_str()),
                        currentTileSize
                    );
                    continue;
                }

                if (getComputeMode(session) != ComputeMode::Cpu) {
                    __android_log_print(
                        ANDROID_LOG_WARN,
                        kLogTag,
                        "Failed to reload model in Vulkan FP32 (status=%d); falling back to CPU FP32",
                        reloadStatus
                    );
                    reloadStatus = loadCurrentModelWithMode(session, ComputeMode::Cpu, true);
                    if (reloadStatus == STATUS_CANCELLED || session->cancelled.load()) {
                        status = STATUS_CANCELLED;
                        break;
                    }
                    if (reloadStatus == STATUS_OK) {
                        __android_log_print(
                            ANDROID_LOG_INFO,
                            kLogTag,
                            "Reloaded model on CPU FP32 (%s); restarting upscale pass at tileSize=%d",
                            safeBaseName(session->loadedParamPath.c_str()),
                            currentTileSize
                        );
                        continue;
                    }
                }

                status = (status == ERR_OUT_OF_MEMORY) ? ERR_OUT_OF_MEMORY : ERR_INFERENCE_FAILED;
                break;
            }

            if (failedMode == ComputeMode::VulkanFp32) {
                if (status != ERR_NON_FINITE_OUTPUT) {
                    __android_log_print(
                        ANDROID_LOG_ERROR,
                        kLogTag,
                        "Vulkan FP32 inference failed at tileSize=%d (status=%d, ret=%d); triggering CPU fallback",
                        currentTileSize,
                        status,
                        lastNcnnRet
                    );
                }
                recordDiagLog(
                    "fallback Vulkan FP32->CPU fallback | tileSize=%d | status=%d | ret=%d",
                    currentTileSize,
                    status,
                    lastNcnnRet
                );

                clearBitmapPixels(dstLock);
                const jint reloadStatus = loadCurrentModelWithMode(session, ComputeMode::Cpu, true);
                if (reloadStatus == STATUS_CANCELLED || session->cancelled.load()) {
                    status = STATUS_CANCELLED;
                    break;
                }
                if (reloadStatus == STATUS_OK) {
                    __android_log_print(
                        ANDROID_LOG_INFO,
                        kLogTag,
                        "Reloaded model on CPU FP32 (%s); restarting upscale pass at tileSize=%d",
                        safeBaseName(session->loadedParamPath.c_str()),
                        currentTileSize
                    );
                    continue;
                }

                status = (status == ERR_OUT_OF_MEMORY) ? ERR_OUT_OF_MEMORY : ERR_INFERENCE_FAILED;
                break;
            }

            // Already running on CPU; no further fallback possible.
            if (status == ERR_OUT_OF_MEMORY) {
                session->net.clear();
                session->modelLoaded = false;
                session->inputBlobIndex = -1;
                session->outputBlobIndex = -1;
            } else {
                status = ERR_INFERENCE_FAILED;
            }
            break;
        }

        return status;
    } catch (const std::bad_alloc&) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "Out of memory during native upscale; clearing net");
        session->net.clear();
        session->modelLoaded = false;
        session->inputBlobIndex = -1;
        session->outputBlobIndex = -1;
        return ERR_OUT_OF_MEMORY;
    } catch (...) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "Unexpected native error during upscale");
        return ERR_INFERENCE_FAILED;
    }
#endif
}

JNIEXPORT void JNICALL
Java_com_upscaler4k_engine_NcnnNativeBridge_nativeResetCancel(JNIEnv*, jobject, jlong handle) {
    auto* session = toSession(handle);
    if (session != nullptr) {
        session->cancelled.store(false);
    }
}

JNIEXPORT void JNICALL
Java_com_upscaler4k_engine_NcnnNativeBridge_nativeCancel(JNIEnv*, jobject, jlong handle) {
    auto* session = toSession(handle);
    if (session != nullptr) {
        session->cancelled.store(true);
    }
}

JNIEXPORT jstring JNICALL
Java_com_upscaler4k_engine_NcnnNativeBridge_nativeGetVulkanDeviceInfo(JNIEnv* env, jobject) {
#if HAS_NCNN_VULKAN
    try {
        const std::string info = queryVulkanDeviceInfo();
        return env->NewStringUTF(info.c_str());
    } catch (...) {
        return env->NewStringUTF("Không thể đọc thông tin GPU Vulkan");
    }
#else
    return env->NewStringUTF("NCNN chưa liên kết (không có thông tin Vulkan)");
#endif
}

JNIEXPORT jobjectArray JNICALL
Java_com_upscaler4k_engine_NcnnNativeBridge_nativeDrainDiagnosticLogs(JNIEnv* env, jobject) {
    std::vector<std::string> snapshot;
    {
        std::lock_guard<std::mutex> lock(gDiagLogsMutex);
        snapshot.reserve(gDiagLogs.size());
        while (!gDiagLogs.empty()) {
            snapshot.push_back(std::move(gDiagLogs.front()));
            gDiagLogs.pop_front();
        }
    }

    jclass stringClass = env->FindClass("java/lang/String");
    if (stringClass == nullptr || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(snapshot.size()), stringClass, nullptr);
    if (result == nullptr || env->ExceptionCheck()) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(stringClass);
        return nullptr;
    }
    for (size_t i = 0; i < snapshot.size(); ++i) {
        jstring line = env->NewStringUTF(snapshot[i].c_str());
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            if (line != nullptr) env->DeleteLocalRef(line);
            break;
        }
        if (line != nullptr) {
            env->SetObjectArrayElement(result, static_cast<jsize>(i), line);
            env->DeleteLocalRef(line);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                break;
            }
        }
    }
    env->DeleteLocalRef(stringClass);
    return result;
}

JNIEXPORT void JNICALL
Java_com_upscaler4k_engine_NcnnNativeBridge_nativeRelease(JNIEnv* env, jobject, jlong handle) {
    auto* session = toSession(handle);
    if (session == nullptr) {
        return;
    }
    session->cancelled.store(true);
    const bool holdsVulkanRef = session->holdsVulkanRef;
    {
        std::lock_guard<std::mutex> lock(session->workMutex);
#if HAS_NCNN_VULKAN
        // Always clear Net before destroying the Vulkan GPU instance.
        session->net.clear();
        session->modelLoaded = false;
        session->inputBlobIndex = -1;
        session->outputBlobIndex = -1;
#endif
        clearAssetManagerRef(env, session);
    }
    delete session;
#if HAS_NCNN_VULKAN
    if (holdsVulkanRef) {
        releaseVulkanInstance();
    }
#else
    (void)holdsVulkanRef;
#endif
}

} // extern "C"
