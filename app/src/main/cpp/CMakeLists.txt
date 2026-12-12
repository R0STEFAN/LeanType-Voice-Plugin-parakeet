# Pinned whisper.cpp release: v1.7.4 (commit 1fe009c)
cmake_minimum_required(VERSION 3.22.1)
project(whisper_jni C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Optimization flags for ARM64 mobile performance (NEON, O3)
set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -O3 -DNDEBUG")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -O3 -DNDEBUG")
set(CMAKE_C_FLAGS_DEBUG "-O3 -DNDEBUG")
set(CMAKE_CXX_FLAGS_DEBUG "-O3 -DNDEBUG")
set(CMAKE_C_FLAGS_RELEASE "-O3 -DNDEBUG")
set(CMAKE_CXX_FLAGS_RELEASE "-O3 -DNDEBUG")

set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_NO_OPENMP ON CACHE BOOL "" FORCE)

# The fast arm64 build uses ARMv8.2 dot-product and FP16 instructions, which CPUs before about 2018 (Cortex-A53,
# A57, A72, A73) do not have. The compat build leaves the architecture at the NDK default (ARMv8-a with NEON).
option(VOICE_COMPAT_CPU "arm64 build for every ARMv8-a CPU, without dot-product and FP16 instructions" OFF)
if (ANDROID_ABI STREQUAL "arm64-v8a" AND NOT VOICE_COMPAT_CPU)
    set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "ggml ARM arch" FORCE)
endif()

add_subdirectory(whisper.cpp)

add_library(whisper_jni SHARED whisper_jni.cpp)

target_include_directories(whisper_jni PRIVATE
    whisper.cpp/include
    whisper.cpp/ggml/include
)

target_link_libraries(whisper_jni
    whisper
    log
)

# Parakeet support via transcribe.cpp (pinned submodule, tag v0.6.0). Its GGUF
# schema (general.architecture == "parakeet", stt.* keys) is what the published
# Parakeet GGUFs use, e.g. handy-computer/parakeet-ultra-gguf. transcribe.cpp
# bundles its own ggml, so libparakeet_jni is loaded only in the dedicated
# :parakeet worker process (see AndroidManifest.xml) and never next to
# libwhisper_jni in the main process. 32-bit armeabi-v7a gets no Parakeet
# library: a 0.6B model does not fit its address/RAM budget in practice.
#
# transcribe.cpp is built as an ExternalProject, not add_subdirectory(): both
# whisper.cpp and transcribe.cpp define CMake targets named ggml/ggml-base/
# ggml-cpu, which cannot coexist in one CMake build (CMP0002). The external
# build produces static archives that are imported back as linked libraries.
if (ANDROID_ABI STREQUAL "arm64-v8a" OR ANDROID_ABI STREQUAL "x86_64")
    include(ExternalProject)

    set(_tc_extra_args "")
    # Same CPU gating as the Whisper arm64 build: the fast build needs
    # ARMv8.2 dot-product + FP16, the compat build stays at the NDK default.
    if (ANDROID_ABI STREQUAL "arm64-v8a" AND NOT VOICE_COMPAT_CPU)
        list(APPEND _tc_extra_args "-DGGML_CPU_ARM_ARCH=armv8.2-a+dotprod+fp16")
    endif()
    if (ANDROID_ABI STREQUAL "x86_64")
        # Cross-compiled: no -march=native, but do use the AVX2 tier that
        # every current x86_64 host/emulator CPU has.
        list(APPEND _tc_extra_args
            "-DGGML_NATIVE=OFF" "-DGGML_AVX2=ON" "-DGGML_FMA=ON"
            "-DGGML_F16C=ON" "-DGGML_BMI2=ON")
    endif()

    set(_tc_ndk "${CMAKE_ANDROID_NDK}")
    if (NOT _tc_ndk)
        set(_tc_ndk "${ANDROID_NDK}")
    endif()
    # Outside CMAKE_CURRENT_BINARY_DIR, otherwise AGP sweeps the external
    # build's stray libparakeet.so from its bin/ output into the APK. The
    # compat flag is part of the path so fast/compat builds never share a
    # CMake cache (GGML_CPU_ARM_ARCH differs between them).
    set(_tc_build_dir "${CMAKE_CURRENT_SOURCE_DIR}/.cxx/transcribe-${ANDROID_ABI}-${VOICE_COMPAT_CPU}")
    set(_tc_install_dir "${CMAKE_CURRENT_SOURCE_DIR}/.cxx/transcribe-install-${ANDROID_ABI}-${VOICE_COMPAT_CPU}")

    ExternalProject_Add(transcribe_ext
        SOURCE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/transcribe.cpp"
        BINARY_DIR "${_tc_build_dir}"
        INSTALL_DIR "${_tc_install_dir}"
        UPDATE_DISCONNECTED ON
        CMAKE_COMMAND "${CMAKE_COMMAND}"
        CMAKE_GENERATOR Ninja
        CMAKE_MAKE_PROGRAM "${CMAKE_MAKE_PROGRAM}"
        CMAKE_ARGS
            "-DCMAKE_TOOLCHAIN_FILE=${_tc_ndk}/build/cmake/android.toolchain.cmake"
            "-DANDROID_ABI=${ANDROID_ABI}"
            "-DANDROID_PLATFORM=${ANDROID_PLATFORM}"
            "-DANDROID_STL=c++_static"
            "-DCMAKE_BUILD_TYPE=Release"
            "-DCMAKE_C_FLAGS=-O3 -DNDEBUG"
            "-DCMAKE_CXX_FLAGS=-O3 -DNDEBUG"
            "-DCMAKE_POSITION_INDEPENDENT_CODE=ON"
            "-DCMAKE_INSTALL_PREFIX=${_tc_install_dir}"
            "-DTRANSCRIBE_BUILD_EXAMPLES=OFF"
            "-DTRANSCRIBE_BUILD_TESTS=OFF"
            "-DTRANSCRIBE_BUILD_TOOLS=OFF"
            "-DTRANSCRIBE_METAL=OFF"
            "-DTRANSCRIBE_VULKAN=OFF"
            "-DTRANSCRIBE_CUDA=OFF"
            "-DTRANSCRIBE_HIP=OFF"
            "-DTRANSCRIBE_USE_OPENMP=OFF"
            "-DGGML_OPENMP=OFF"
            "-DTRANSCRIBE_INSTALL=ON"
            ${_tc_extra_args}
        BUILD_BYPRODUCTS
            "${_tc_install_dir}/lib/libtranscribe.a"
            "${_tc_install_dir}/lib/libggml.a"
            "${_tc_install_dir}/lib/libggml-cpu.a"
            "${_tc_install_dir}/lib/libggml-base.a"
    )

    foreach(_tc_lib transcribe ggml ggml-cpu ggml-base)
        string(REPLACE "-" "_" _tc_target "${_tc_lib}")
        add_library(${_tc_target}_ep STATIC IMPORTED GLOBAL)
        set_target_properties(${_tc_target}_ep PROPERTIES
            IMPORTED_LOCATION "${_tc_install_dir}/lib/lib${_tc_lib}.a")
        add_dependencies(${_tc_target}_ep transcribe_ext)
    endforeach()

    add_library(parakeet_jni SHARED parakeet_jni.cpp)

    target_include_directories(parakeet_jni PRIVATE
        transcribe.cpp/include
        transcribe.cpp/ggml/include
    )

    target_link_libraries(parakeet_jni
        transcribe_ep
        ggml_ep
        ggml_cpu_ep
        ggml_base_ep
        log
        dl
    )
endif()
