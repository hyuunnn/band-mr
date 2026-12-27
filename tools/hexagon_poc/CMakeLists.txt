cmake_minimum_required(VERSION 3.24)
project(bandmr_hexagon_poc LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Static ggml + Hexagon backend linked into a standalone arm64-v8a benchmark binary.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_CUDA OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
set(GGML_OPENCL OFF CACHE BOOL "" FORCE)
set(GGML_HEXAGON ON CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE ON CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)

if(NOT DEFINED GGML_DIR OR NOT EXISTS "${GGML_DIR}/CMakeLists.txt")
    message(FATAL_ERROR "Pass -DGGML_DIR=/path/to/ggml (commit 4b326040)")
endif()

add_subdirectory("${GGML_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/ggml")

set(APP_CPP_DIR "${CMAKE_CURRENT_LIST_DIR}/../../app/src/main/cpp")

add_library(gguf_backend STATIC "${APP_CPP_DIR}/gguf_backend.cpp")
target_include_directories(gguf_backend PUBLIC "${APP_CPP_DIR}")
target_compile_definitions(gguf_backend PRIVATE
    BANDMR_WITH_HEXAGON=1
    BANDMR_DISABLE_VULKAN=1
    BANDMR_DISABLE_OPENCL=1
    BANDMR_HEXAGON_POC_CLI=1
)
target_link_libraries(gguf_backend PUBLIC ggml PRIVATE log)

add_library(bs_roformer STATIC
    "${APP_CPP_DIR}/bs_roformer/src/model.cpp"
    "${APP_CPP_DIR}/bs_roformer/src/inference.cpp"
)
target_include_directories(bs_roformer
    PUBLIC  "${APP_CPP_DIR}/bs_roformer/include"
    PRIVATE "${APP_CPP_DIR}/bs_roformer/src"
)
target_compile_definitions(bs_roformer PRIVATE BANDMR_WITH_HEXAGON=1)
target_link_libraries(bs_roformer PUBLIC ggml gguf_backend)

add_executable(bench_bsr_hexagon bench_bsr_hexagon.cpp)
target_include_directories(bench_bsr_hexagon PRIVATE "${APP_CPP_DIR}")
target_compile_definitions(bench_bsr_hexagon PRIVATE BANDMR_WITH_HEXAGON=1)
target_link_libraries(bench_bsr_hexagon PRIVATE bs_roformer gguf_backend ggml log dl)

add_library(hexsmoke_jni SHARED hexsmoke_jni.cpp)
target_include_directories(hexsmoke_jni PRIVATE "${APP_CPP_DIR}")
target_compile_definitions(hexsmoke_jni PRIVATE BANDMR_WITH_HEXAGON=1)
target_link_libraries(hexsmoke_jni PRIVATE gguf_backend ggml log dl)
