#include "gguf_backend.h"

#include <ggml-cpu.h>
#include <ggml-opencl.h>
#include <ggml-vulkan.h>

#include <stdexcept>
#include <string>

ggml_backend_t OpenGgufBackend(int kind, int threads) {
    switch (kind) {
        case kGgufBackendCpu: {
            ggml_backend_t backend = ggml_backend_cpu_init();
            if (!backend) throw std::runtime_error("Failed to initialize ggml CPU backend");
            if (threads > 0) ggml_backend_cpu_set_n_threads(backend, threads);
            return backend;
        }
        case kGgufBackendVulkan: {
            ggml_backend_t backend = ggml_backend_vk_get_device_count() > 0 ? ggml_backend_vk_init(0) : nullptr;
            if (!backend) throw std::runtime_error("ggml Vulkan backend is unavailable");
            return backend;
        }
        case kGgufBackendOpenCl: {
            ggml_backend_reg_t reg = ggml_backend_opencl_reg();
            ggml_backend_t backend = ggml_backend_reg_dev_count(reg) > 0
                ? ggml_backend_dev_init(ggml_backend_reg_dev_get(reg, 0), nullptr)
                : nullptr;
            if (!backend) throw std::runtime_error("ggml OpenCL backend is unavailable");
            return backend;
        }
        default:
            throw std::runtime_error("Unknown ggml backend kind: " + std::to_string(kind));
    }
}

bool IsGgufOpenClAvailable() {
    try {
        return ggml_backend_reg_dev_count(ggml_backend_opencl_reg()) > 0;
    } catch (...) {
        return false;
    }
}

// ggml-opencl은 커널 빌드 실패 등에서 exit(1)로 프로세스를 끝낸다. 링커 옵션 --wrap=exit로
// 그 호출을 받아 예외로 바꿔, JNI 경계에서 분리 오류로 끝나게 한다.
extern "C" [[noreturn]] void __wrap_exit(int status) {
    throw std::runtime_error("ggml backend aborted with exit(" + std::to_string(status) + ")");
}
