cmake_minimum_required(VERSION 3.22.1)
project(upscaler4k_jni LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

set(NCNN_ABI_DIR "")
foreach(CANDIDATE_DIR
    "${CMAKE_CURRENT_SOURCE_DIR}/ncnn/${ANDROID_ABI}"
    "${CMAKE_CURRENT_SOURCE_DIR}/ncnn-android-vulkan/${ANDROID_ABI}"
)
    if(EXISTS "${CANDIDATE_DIR}/lib/cmake/ncnn/ncnnConfig.cmake")
        set(NCNN_ABI_DIR "${CANDIDATE_DIR}")
        break()
    endif()
endforeach()

add_library(upscaler4k_jni SHARED
    tiling_blender.cpp
    upscaler_jni.cpp
)

target_include_directories(upscaler4k_jni PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
)

target_link_libraries(upscaler4k_jni PRIVATE
    jnigraphics
    android
    log
)

target_link_options(upscaler4k_jni PRIVATE
    $<$<CONFIG:Release>:-Wl,--strip-debug>
    $<$<CONFIG:Release>:-Wl,--gc-sections>
)

if(NCNN_ABI_DIR)
    message(STATUS "Upscaler4K: Found NCNN Android Vulkan prebuilt at ${NCNN_ABI_DIR}")
    set(ncnn_DIR "${NCNN_ABI_DIR}/lib/cmake/ncnn")
    find_package(ncnn REQUIRED)

    # ncnn.cmake exports -fno-exceptions;-fno-rtti which overrides app flags needed for try/catch in upscaler_jni.cpp
    get_target_property(NCNN_IFACE_OPTS ncnn INTERFACE_COMPILE_OPTIONS)
    if(NCNN_IFACE_OPTS)
        list(REMOVE_ITEM NCNN_IFACE_OPTS "-fno-exceptions" "-fno-rtti")
        set_target_properties(ncnn PROPERTIES INTERFACE_COMPILE_OPTIONS "${NCNN_IFACE_OPTS}")
    endif()

    target_include_directories(upscaler4k_jni PRIVATE
        "${NCNN_ABI_DIR}/include/ncnn"
    )
    target_link_libraries(upscaler4k_jni PRIVATE ncnn)
    target_compile_definitions(upscaler4k_jni PRIVATE HAS_NCNN_VULKAN=1)
else()
    message(STATUS "Upscaler4K: NCNN Android Vulkan prebuilt not found at ${CMAKE_CURRENT_SOURCE_DIR}/ncnn/${ANDROID_ABI}. Pausing NCNN linkage (HAS_NCNN_VULKAN=0). Extract ncnn-android-vulkan arm64-v8a there to enable NCNN + Vulkan FP16.")
    target_compile_definitions(upscaler4k_jni PRIVATE HAS_NCNN_VULKAN=0)
endif()
