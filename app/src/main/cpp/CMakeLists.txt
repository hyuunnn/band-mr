cmake_minimum_required(VERSION 3.24)
project(bandmr_bsroformer LANGUAGES C CXX ASM)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

include(FetchContent)

# Static ggml linked into a single libbsroformer_jni.so
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_CUDA OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN ON CACHE BOOL "" FORCE)
set(GGML_OPENCL ON CACHE BOOL "" FORCE)
# Enable Qualcomm Hexagon NPU backend only when HEXAGON_SDK_ROOT is provided (Linux x86_64 / Windows CI).
# Local macOS ARM64 builds omit HEXAGON_SDK_ROOT and continue building Vulkan + OpenCL + CPU cleanly.
if(NOT HEXAGON_SDK_ROOT AND DEFINED ENV{HEXAGON_SDK_ROOT} AND NOT "$ENV{HEXAGON_SDK_ROOT}" STREQUAL "")
    set(HEXAGON_SDK_ROOT "$ENV{HEXAGON_SDK_ROOT}" CACHE PATH "" FORCE)
endif()
if(NOT HEXAGON_TOOLS_ROOT AND DEFINED ENV{HEXAGON_TOOLS_ROOT} AND NOT "$ENV{HEXAGON_TOOLS_ROOT}" STREQUAL "")
    set(HEXAGON_TOOLS_ROOT "$ENV{HEXAGON_TOOLS_ROOT}" CACHE PATH "" FORCE)
endif()
if(HEXAGON_SDK_ROOT AND EXISTS "${HEXAGON_SDK_ROOT}")
    set(BANDMR_ENABLE_HEXAGON ON)
    set(GGML_HEXAGON ON CACHE BOOL "" FORCE)
    if(NOT PREBUILT_LIB_DIR)
        set(PREBUILT_LIB_DIR "android_aarch64" CACHE STRING "" FORCE)
    endif()
else()
    set(BANDMR_ENABLE_HEXAGON OFF)
    set(GGML_HEXAGON OFF CACHE BOOL "" FORCE)
endif()
# The Adreno binary kernel library is published for Windows on ARM64 only.
set(GGML_OPENCL_USE_ADRENO_BIN_KERNELS OFF CACHE BOOL "" FORCE)
set(GGML_OPENCL_ADRENO_BIN_KERNELS_FETCH OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
# Enable baseline arm64-v8a NEON tinyBLAS GEMM for CPU F16xF32 / F32xF32 matmuls (no optional ARM ISA flags).
set(GGML_LLAMAFILE ON CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)

# Locate glslc: prefer modern host glslc (supports KHR_cooperative_matrix & integer_dot_product),
# falling back to NDK bundled shader-tools.
if(NOT Vulkan_GLSLC_EXECUTABLE)
    find_program(HOST_GLSLC_EXECUTABLE
        NAMES glslc
        PATHS /opt/homebrew/bin /usr/local/bin /usr/bin
        NO_CMAKE_FIND_ROOT_PATH
    )
    if(HOST_GLSLC_EXECUTABLE)
        set(Vulkan_GLSLC_EXECUTABLE "${HOST_GLSLC_EXECUTABLE}" CACHE FILEPATH "" FORCE)
    elseif(ANDROID_NDK)
        file(GLOB NDK_GLSLC_CANDIDATES "${ANDROID_NDK}/shader-tools/*/glslc*")
        list(LENGTH NDK_GLSLC_CANDIDATES NDK_GLSLC_COUNT)
        if(NDK_GLSLC_COUNT GREATER 0)
            list(GET NDK_GLSLC_CANDIDATES 0 NDK_GLSLC_PATH)
            set(Vulkan_GLSLC_EXECUTABLE "${NDK_GLSLC_PATH}" CACHE FILEPATH "" FORCE)
        endif()
    endif()
endif()

# Locate Vulkan C++ headers (vulkan.hpp)
if(NOT Vulkan_INCLUDE_DIR)
    if(EXISTS "/opt/homebrew/include/vulkan/vulkan.hpp")
        set(Vulkan_INCLUDE_DIR "/opt/homebrew/include" CACHE PATH "" FORCE)
    elseif(EXISTS "/usr/local/include/vulkan/vulkan.hpp")
        set(Vulkan_INCLUDE_DIR "/usr/local/include" CACHE PATH "" FORCE)
    else()
        FetchContent_Declare(
            vulkan_headers
            GIT_REPOSITORY https://github.com/KhronosGroup/Vulkan-Headers.git
            GIT_TAG v1.4.304
            GIT_SHALLOW TRUE
            SOURCE_SUBDIR headers-only
        )
        FetchContent_MakeAvailable(vulkan_headers)
        set(Vulkan_INCLUDE_DIR "${vulkan_headers_SOURCE_DIR}/include" CACHE PATH "" FORCE)
    endif()
endif()

# CMake clears FetchContent's package redirects on every configure, even if
# find_package cached the redirect directory on the previous run.
if(NOT SPIRV-Headers_DIR OR SPIRV-Headers_DIR STREQUAL CMAKE_FIND_PACKAGE_REDIRECTS_DIR)
    if(EXISTS "/opt/homebrew/share/cmake/SPIRV-Headers/SPIRV-HeadersConfig.cmake")
        set(SPIRV-Headers_DIR "/opt/homebrew/share/cmake/SPIRV-Headers" CACHE PATH "" FORCE)
        set(CMAKE_FIND_ROOT_PATH_MODE_PACKAGE BOTH)
    elseif(EXISTS "/usr/local/share/cmake/SPIRV-Headers/SPIRV-HeadersConfig.cmake")
        set(SPIRV-Headers_DIR "/usr/local/share/cmake/SPIRV-Headers" CACHE PATH "" FORCE)
        set(CMAKE_FIND_ROOT_PATH_MODE_PACKAGE BOTH)
    else()
        FetchContent_Declare(
            SPIRV-Headers
            GIT_REPOSITORY https://github.com/KhronosGroup/SPIRV-Headers.git
            GIT_TAG vulkan-sdk-1.4.304.0
            GIT_SHALLOW TRUE
            OVERRIDE_FIND_PACKAGE
        )
        set(SPIRV_HEADERS_ENABLE_TESTS OFF CACHE BOOL "" FORCE)
        set(SPIRV_HEADERS_ENABLE_INSTALL OFF CACHE BOOL "" FORCE)
        FetchContent_MakeAvailable(SPIRV-Headers)
    endif()
endif()

# ggml-opencl is compiled against the Khronos headers and linked to a loader that opens the
# device's libOpenCL.so at runtime, so the JNI library still loads on devices without OpenCL.
# SOURCE_SUBDIR names a directory without a CMakeLists.txt: only the headers are fetched.
FetchContent_Declare(
    opencl_headers
    GIT_REPOSITORY https://github.com/KhronosGroup/OpenCL-Headers.git
    GIT_TAG v2024.10.24
    GIT_SHALLOW TRUE
    SOURCE_SUBDIR headers-only
)
FetchContent_MakeAvailable(opencl_headers)
set(OpenCL_INCLUDE_DIR "${opencl_headers_SOURCE_DIR}" CACHE PATH "" FORCE)
set(OpenCL_LIBRARY bandmr_opencl CACHE STRING "" FORCE)

add_library(bandmr_opencl STATIC
    opencl/cl_loader.cpp
    opencl/cl_trampolines.S
)
target_include_directories(bandmr_opencl PRIVATE ${OpenCL_INCLUDE_DIR})
target_compile_definitions(bandmr_opencl PRIVATE CL_TARGET_OPENCL_VERSION=300)
target_compile_options(bandmr_opencl PRIVATE -fvisibility=hidden)
target_link_libraries(bandmr_opencl PRIVATE ${CMAKE_DL_LIBS} log)

# Provide a host toolchain for ggml-vulkan's ExternalProject(vulkan-shaders-gen) so it uses the
# host compiler and inherits AGP's Ninja (CMAKE_MAKE_PROGRAM) even when ninja is not on system PATH.
if(CMAKE_CROSSCOMPILING AND NOT GGML_VULKAN_SHADERS_GEN_TOOLCHAIN)
    find_program(BANDMR_HOST_C_COMPILER NAMES clang gcc cc PATHS /usr/bin /usr/local/bin NO_DEFAULT_PATH NO_CMAKE_FIND_ROOT_PATH)
    find_program(BANDMR_HOST_CXX_COMPILER NAMES clang++ g++ c++ PATHS /usr/bin /usr/local/bin NO_DEFAULT_PATH NO_CMAKE_FIND_ROOT_PATH)
    if(NOT BANDMR_HOST_C_COMPILER)
        find_program(BANDMR_HOST_C_COMPILER NAMES gcc clang cc NO_CMAKE_FIND_ROOT_PATH)
    endif()
    if(NOT BANDMR_HOST_CXX_COMPILER)
        find_program(BANDMR_HOST_CXX_COMPILER NAMES g++ clang++ c++ NO_CMAKE_FIND_ROOT_PATH)
    endif()
    file(WRITE "${CMAKE_BINARY_DIR}/bandmr-host-toolchain.cmake"
        "set(CMAKE_C_COMPILER \"${BANDMR_HOST_C_COMPILER}\" CACHE FILEPATH \"\" FORCE)\n"
        "set(CMAKE_CXX_COMPILER \"${BANDMR_HOST_CXX_COMPILER}\" CACHE FILEPATH \"\" FORCE)\n"
        "set(CMAKE_MAKE_PROGRAM \"${CMAKE_MAKE_PROGRAM}\" CACHE FILEPATH \"\" FORCE)\n"
    )
    set(GGML_VULKAN_SHADERS_GEN_TOOLCHAIN "${CMAKE_BINARY_DIR}/bandmr-host-toolchain.cmake" CACHE FILEPATH "" FORCE)
endif()

# Fetch pinned ggml commit (verified with BSRoformer.cpp + Android Vulkan)
if(DEFINED GGML_DIR AND EXISTS "${GGML_DIR}/CMakeLists.txt")
    if(BANDMR_ENABLE_HEXAGON)
        message(WARNING "Using local GGML_DIR (${GGML_DIR}); skipping automatic ggml-hexagon-power-release.patch application")
    endif()
    add_subdirectory("${GGML_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/ggml" EXCLUDE_FROM_ALL)
    set(BANDMR_GGML_HEXAGON_BIN_DIR "${CMAKE_CURRENT_BINARY_DIR}/ggml/src/ggml-hexagon")
else()
    FetchContent_Declare(
        ggml
        GIT_REPOSITORY https://github.com/ggml-org/ggml.git
        GIT_TAG 4b326040f9303c302abf1ab9703261be2286b167
        GIT_SHALLOW FALSE
    )
    FetchContent_MakeAvailable(ggml)
    set(BANDMR_GGML_HEXAGON_BIN_DIR "${ggml_BINARY_DIR}/src/ggml-hexagon")

    if(BANDMR_ENABLE_HEXAGON)
        # Upstream ggml-hexagon(4b326040) keeps dev_ctx->sess alive in the process singleton after
        # ggml_backend_free() with HTP_POWER_MODE_BURST (sleep_disable=TRUE, HVX/HMX ON, DDR perf ON),
        # drawing ~0.6W idle on SM8750 and blocking CDSP deep sleep (llama.cpp#35320).
        # Patch fetched ggml-hexagon idempotently so sessions and HAP power votes are fully released on close.
        # Note: applied after FetchContent_MakeAvailable (patch touches C/C++ sources only;
        # upgrading GIT_TAG on a cached build dir requires a clean build).
        set(BANDMR_HEXAGON_PATCH "${CMAKE_CURRENT_SOURCE_DIR}/patches/ggml-hexagon-power-release.patch")
        set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${BANDMR_HEXAGON_PATCH}")
        find_package(Git REQUIRED)
        execute_process(
            COMMAND ${GIT_EXECUTABLE} -c safe.directory=* -C "${ggml_SOURCE_DIR}"
                apply --reverse --check "${BANDMR_HEXAGON_PATCH}"
            RESULT_VARIABLE _hex_patch_applied
            OUTPUT_QUIET ERROR_QUIET
        )
        if(NOT _hex_patch_applied EQUAL 0)
            execute_process(
                COMMAND ${GIT_EXECUTABLE} -c safe.directory=* -C "${ggml_SOURCE_DIR}"
                    apply --check "${BANDMR_HEXAGON_PATCH}"
                RESULT_VARIABLE _hex_patch_clean
                OUTPUT_QUIET ERROR_QUIET
            )
            if(NOT _hex_patch_clean EQUAL 0 AND EXISTS "${ggml_SOURCE_DIR}/.git")
                execute_process(
                    COMMAND ${GIT_EXECUTABLE} -c safe.directory=* -C "${ggml_SOURCE_DIR}"
                        checkout -- src/ggml-hexagon
                    RESULT_VARIABLE _hex_patch_reset
                    ERROR_VARIABLE _hex_patch_reset_err
                )
                if(NOT _hex_patch_reset EQUAL 0)
                    message(FATAL_ERROR "Failed to reset src/ggml-hexagon before applying ${BANDMR_HEXAGON_PATCH}: ${_hex_patch_reset_err}")
                endif()
            endif()
            execute_process(
                COMMAND ${GIT_EXECUTABLE} -c safe.directory=* -C "${ggml_SOURCE_DIR}"
                    apply --whitespace=nowarn "${BANDMR_HEXAGON_PATCH}"
                RESULT_VARIABLE _hex_patch_res
                ERROR_VARIABLE _hex_patch_err
            )
            if(NOT _hex_patch_res EQUAL 0)
                message(FATAL_ERROR "Failed to apply ${BANDMR_HEXAGON_PATCH}: ${_hex_patch_err}")
            endif()
            message(STATUS "Applied Band MR Hexagon power-release patch to ${ggml_SOURCE_DIR}")
        endif()
    endif()
endif()

# Backend selection shared by both GGUF engines
add_library(gguf_backend STATIC gguf_backend.cpp)
target_include_directories(gguf_backend
    PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}
    PRIVATE ${Vulkan_INCLUDE_DIR}
)
if(BANDMR_ENABLE_HEXAGON)
    target_compile_definitions(gguf_backend PUBLIC BANDMR_WITH_HEXAGON=1)
endif()
target_link_libraries(gguf_backend PUBLIC ggml PRIVATE log)

# Vendored BSRoformer.cpp core library
add_library(bs_roformer STATIC
    bs_roformer/src/model.cpp
    bs_roformer/src/inference.cpp
)
target_include_directories(bs_roformer
    PUBLIC  ${CMAKE_CURRENT_SOURCE_DIR}/bs_roformer/include
    PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/bs_roformer/src
)
target_link_libraries(bs_roformer PUBLIC ggml gguf_backend)

# Share the ggml backend and Vulkan shaders between the two GGUF engines.
add_library(bsroformer_jni SHARED
    bsroformer_jni.cpp
    htdemucs_jni.cpp
    htdemucs/htdemucs.cpp
)
target_link_libraries(bsroformer_jni PRIVATE
    bs_roformer
    gguf_backend
    ggml
    log
)
if(BANDMR_ENABLE_HEXAGON)
    # Build all Hexagon DSP skeletons (v73..v85) alongside libbsroformer_jni.so and copy them
    # to BANDMR_HTP_SKEL_OUT_DIR when specified by Gradle so they are packaged into APK assets/htp/.
    set(BANDMR_HTP_TARGETS)
    set(BANDMR_HTP_SO_FILES)
    foreach(HTP_ARCH v73 v75 v79 v81 v85)
        if(TARGET htp-${HTP_ARCH})
            list(APPEND BANDMR_HTP_TARGETS htp-${HTP_ARCH})
            list(APPEND BANDMR_HTP_SO_FILES "${BANDMR_GGML_HEXAGON_BIN_DIR}/libggml-htp-${HTP_ARCH}.so")
        else()
            message(FATAL_ERROR "Expected ggml-hexagon target htp-${HTP_ARCH} was not defined")
        endif()
    endforeach()
    if(BANDMR_HTP_SKEL_OUT_DIR)
        add_custom_target(bandmr_copy_htp_skels
            COMMAND ${CMAKE_COMMAND} -E make_directory "${BANDMR_HTP_SKEL_OUT_DIR}"
            COMMAND ${CMAKE_COMMAND} -E copy_if_different
                ${BANDMR_HTP_SO_FILES}
                "${BANDMR_HTP_SKEL_OUT_DIR}/"
            COMMENT "Copying Hexagon HTP skeleton libraries to ${BANDMR_HTP_SKEL_OUT_DIR}"
        )
        add_dependencies(bandmr_copy_htp_skels ${BANDMR_HTP_TARGETS})
        add_dependencies(bsroformer_jni bandmr_copy_htp_skels)
    else()
        add_dependencies(bsroformer_jni ${BANDMR_HTP_TARGETS})
    endif()
endif()
# Route ggml's exit() calls to __wrap_exit in gguf_backend.cpp.
target_link_options(bsroformer_jni PRIVATE -Wl,--wrap=exit)
