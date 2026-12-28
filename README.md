# Upscale 4K (Android — Offline GPU)

Ứng dụng Android phóng to và làm nét ảnh lên **4K** chạy **100% offline trực tiếp trên GPU điện thoại** (NCNN + Vulkan), hoàn toàn miễn phí, không quảng cáo, không theo dõi và **không gửi ảnh đi bất cứ đâu**.

- **Riêng tư tuyệt đối:** Không cần `INTERNET`, không xin quyền đọc toàn bộ bộ nhớ kiểu cũ (`READ/WRITE_EXTERNAL_STORAGE`). Chọn ảnh qua **Android Photo Picker** (hoặc `OpenDocument`) và lưu ảnh qua **MediaStore** vào `Pictures/Upscaler4K`.
- **Nhúng native trực tiếp:** Tích hợp lõi AI **NCNN + Vulkan** bằng C++17/JNI, không gọi file thực thi rời (`Runtime.exec` / `ProcessBuilder`).

---

## So sánh Trước / Sau (Before / After)

| Ảnh mẫu | Trước (Before) | Sau (After — Upscale 4K) |
| :--- | :---: | :---: |
| **Mẫu 1 — Chi tiết / Phong cảnh** (`sample1`) | ![Before 1](picture/before/sample1.jpeg) | ![After 1](picture/after/sample1.png) |

---

## Tính năng nổi bật

- **Chọn & Import model tùy chỉnh:** Hỗ trợ chọn sẵn các model NCNN đóng gói trong `models.json` và tự nạp thêm cặp file `.param` + `.bin` từ bộ nhớ máy ngay trong app (có kiểm tra header NCNN, đuôi file, giới hạn dung lượng và chống Path Traversal).
- **Mức phóng to linh hoạt:** `Fit 4K` (tự cân cạnh dài tối đa `3840px`), `2x`, hoặc `4x` kèm cảnh báo/giới hạn an toàn RAM.
- **Cắt ô ghép mượt (Tiling + Cross-fade) & Trộn ảnh gốc:**
  - Tùy chọn **Tile Size** (`200px` / `256px` / `400px`) giúp không tràn RAM và không lộ đường kẻ lưới khi ghép.
  - Thanh **Trộn ảnh gốc (`Original Blend` 0–100%)** giúp pha nhẹ ảnh gốc để da người và ảnh chụp tự nhiên, tránh nét giả.
- **Cơ chế tự bảo vệ đa tầng (`Vulkan FP16 → FP32 → CPU fallback`):**
  - Mặc định chạy **Vulkan FP16** cho tốc độ tối đa trên GPU.
  - Nếu gặp lỗi cấp phát/suy luận trên GPU, tự động hạ dần `Tile Size` (`400 → 256 → 192 → 128`).
  - Nếu phát hiện tràn số FP16 (`NaN`/`Inf`), tự chuyển sang **Vulkan FP32** và ghi nhớ model đó để lần sau chạy thẳng FP32.
  - Nếu thiết bị không hỗ trợ Vulkan hoặc GPU vẫn lỗi, tự chuyển an toàn về **CPU**.
- **Trải nghiệm xem & lưu ảnh chuẩn xác:**
  - Thanh kéo so sánh **Trước / Sau** ngay trên màn hình, hỗ trợ phóng to (pinch / chạm đúp) để soi chi tiết.
  - Tự xoay đúng chiều theo **EXIF**, giữ chuẩn màu **sRGB**, lưu ra **PNG (chất lượng gốc)** hoặc **JPEG 95%**.
  - Xử lý chạy nền có **% tiến độ thật** theo từng ô và nút **Hủy** dọn sạch bộ nhớ tức thì.
- **Chẩn đoán lỗi an toàn:** Nút **Copy thông tin máy & log lỗi** sao chép cấu hình thiết bị, thông tin GPU Vulkan và tối đa 50 dòng log kỹ thuật (không chứa ảnh, URI hay tên file cá nhân).

---

## Hướng dẫn sử dụng & Lưu ý thiết bị

### Yêu cầu thiết bị
- **Hệ điều hành:** Android 10 trở lên (`minSdk = 29`, `targetSdk = 35`).
- **Kiến trúc CPU:** Chỉ hỗ trợ 64-bit **`arm64-v8a`**.
- **Thiết bị đã kiểm thử chính:** **Xiaomi 15T Pro** (MediaTek Dimensity 9400+, GPU Immortalis-G925 MC12, 12GB RAM).

### Gợi ý chọn thông số (`Scale` & `Tile Size`)
- **Mức phóng to (`Scale`):**
  - **`Fit 4K`** *(khuyên dùng)*: Phù hợp nhất cho đa số ảnh chụp, xuất nét chuẩn 4K (`≤ 3840px`) mà vẫn nhẹ RAM.
  - **`2x` / `4x`**: Dùng cho ảnh nhỏ (ví dụ `500–1000px`). Với ảnh gốc đã lớn sẵn, app sẽ tự chặn hoặc gợi ý về `Fit 4K` nếu kích thước đầu ra vượt ngưỡng an toàn.
- **Kích thước ô (`Tile Size`):**
  - **`256px`** *(mặc định cân bằng)*: Tối ưu tốc độ và mức tiêu thụ VRAM/RAM cho hầu hết thiết bị.
  - **`200px`**: Nên dùng nếu máy ít RAM hơn (6–8GB) hoặc khi xử lý model nặng ở chế độ FP32.
  - **`400px`**: Nhanh hơn trên flagship nhiều RAM/GPU mạnh; nếu GPU quá tải app sẽ tự hạ xuống `256 → 192 → 128`.
- **Trộn ảnh gốc (`Original Blend`):** Thử `10% – 25%` với ảnh chân dung/chụp thật để giữ bề mặt da và hạt ảnh tự nhiên.
- **Mẹo trên HyperOS / MIUI:** Nếu trình chọn ảnh mặc định không hiện thư mục mong muốn, hãy dùng nút **Chọn từ tệp (`OpenDocument`)**.

---

## Hướng dẫn tự build từ mã nguồn

### 1. Môi trường yêu cầu
- **JDK:** 17
- **Android SDK:** Compile/Target SDK `35`
- **Android NDK:** `28.2.13676358`
- **CMake:** `3.22.1`

### 2. Cấu hình khóa ký ứng dụng (chỉ cần khi build Release)
Sao chép file mẫu `keystore.properties.example` thành `keystore.properties` ở thư mục gốc dự án rồi điền thông tin keystore của bạn:

```bash
cp keystore.properties.example keystore.properties
```

```properties
storeFile=release-keystore.jks
storePassword=YOUR_STORE_PASSWORD
keyAlias=upscaler4k
keyPassword=YOUR_KEY_PASSWORD
```

> **Lưu ý bảo mật:** File `keystore.properties` và các file `*.jks` / `*.keystore` đã được chặn trong `.gitignore`. Tuyệt đối không commit khóa ký lên Git.

### 3. Đặt thư viện NCNN Android Vulkan prebuilt (`arm64-v8a`)
Thư mục prebuilt NCNN được loại trừ khỏi Git để giữ repository gọn nhẹ. Hãy tải gói **`ncnn-YYYYMMDD-android-vulkan.zip`** từ [Tencent/ncnn Releases](https://github.com/Tencent/ncnn/releases), sau đó giải nén thư mục `arm64-v8a` vào đúng đường dẫn:

```text
app/src/main/cpp/ncnn/arm64-v8a/
├── include/
│   ├── glslang/
│   └── ncnn/
└── lib/
    ├── cmake/ncnn/ncnnConfig.cmake
    ├── libncnn.a
    └── ...
```

### 4. Đặt các file trọng số model (`.param` & `.bin`)
Các file trọng số `.bin` (~69 MB tổng cộng) được ignore trong `.gitignore` để tránh đẩy file nhị phân lớn lên GitHub (các file `.param` và [`models.json`](app/src/main/assets/models/models.json) vẫn được giữ làm cấu trúc chuẩn).

Tải các file `.bin` (và `.param` tương ứng nếu cần) từ nguồn trong mục [Credits](#credits) và đặt đúng theo đường dẫn khai báo trong `app/src/main/assets/models/models.json`:

```text
app/src/main/assets/models/
├── models.json
├── models-RealeSR-general-v3/
│   ├── x4.param
│   └── x4.bin
├── models-ESRGAN-Nomos8kSC/
│   ├── x4.param
│   └── x4.bin
└── models-ESRGAN-UltraSharp-fp16/
    ├── x4.param
    └── x4.bin
```

> Ngoài ra, bạn cũng có thể build app không kèm sẵn `.bin` rồi nạp trực tiếp model `.param` + `.bin` ngay trong ứng dụng qua mục **Thêm model từ máy**.

### 5. Build APK
```bash
# Build bản Debug (arm64-v8a)
./gradlew assembleDebug

# Build bản Release (cần keystore.properties)
./gradlew assembleRelease
```

---

## Credits & Nguồn tham khảo

Dự án này được xây dựng dựa trên các thư viện và model mã nguồn mở sau:

- **[Tencent `ncnn`](https://github.com/Tencent/ncnn)** — Framework suy luận mạng nơ-ron hiệu năng cao tối ưu cho thiết bị di động và GPU Vulkan.
- **[`tumuyan2/realsr-models` (Hugging Face)](https://huggingface.co/tumuyan2/realsr-models)** & **[`RealSR-NCNN-Android`](https://github.com/tumuyan2/RealSR-NCNN-Android)** — Nguồn chuyển đổi và đóng gói các model siêu phân giải sang định dạng NCNN (`.param` / `.bin`).
- **3 model mặc định sử dụng trong ứng dụng (tải từ Hugging Face `tumuyan2/realsr-models`):**
  - **`realesr-general-v3`** — Thuộc dự án [Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) (`xinntao`).
  - **`ESRGAN-Nomos8kSC`** — Tác giả **Philip Hofmann (Phips / Helaman)** ([Hugging Face](https://huggingface.co/Phips/4xNomos8kSC) · [OpenModelDB](https://openmodeldb.info/models/4x-Nomos8kSC), giấy phép CC BY 4.0).
  - **`ESRGAN-UltraSharp-fp16`** — Tác giả **Kim2091** ([Hugging Face](https://huggingface.co/Kim2091/UltraSharp/tree/main/NCNN), giấy phép CC BY-NC-SA 4.0).

## Giấy phép
"Mã nguồn ứng dụng được phát hành theo giấy phép MIT. Các model AI giữ nguyên giấy phép gốc từ tác giả tương ứng (Real-ESRGAN / OpenModelDB / tumuyan2).
---

*Phát triển bởi Phát, với sự hỗ trợ của AI trong quá trình xây dựng, rà soát và tối ưu ứng dụng.*
