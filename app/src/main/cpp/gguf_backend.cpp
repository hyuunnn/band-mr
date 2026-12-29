#include "gguf_backend.h"

#include <android/log.h>
#include <ggml.h>
#include <ggml-cpu.h>
#include <ggml-opencl.h>
#include <ggml-vulkan.h>
#include <vulkan/vulkan.h>
#ifdef BANDMR_WITH_HEXAGON
#include <ggml-hexagon.h>

extern "C" {
int htpdrv_init(void);
int htpdrv_get_arch(int domain, int* arch);
}
#endif

#include <cstdint>
#include <mutex>
#include <stdexcept>
#include <string>
#include <vector>

namespace {

constexpr const char* kTag = "BandMrGgml";

void LogGgml(ggml_log_level level, const char* text, void*) {
    thread_local ggml_log_level lastLevel = GGML_LOG_LEVEL_NONE;
    if (level != GGML_LOG_LEVEL_CONT) {
        lastLevel = level;
    }
    if (!text || !*text) return;
    const ggml_log_level effective = level == GGML_LOG_LEVEL_CONT ? lastLevel : level;
    if (effective == GGML_LOG_LEVEL_ERROR) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "%s", text);
    } else if (effective == GGML_LOG_LEVEL_WARN) {
        __android_log_print(ANDROID_LOG_WARN, kTag, "%s", text);
    }
}

void LogGgmlAbort(const char* message) {
    __android_log_print(ANDROID_LOG_FATAL, kTag, "%s", message ? message : "ggml_abort");
}

// Android에서는 stderr가 버려지므로 ggml의 WARN/ERROR와 abort 원인을 logcat에 남긴다.
// abort 콜백을 등록하면 기본 ggml_print_backtrace()의 멀티스레드 fork()도 건너뛴다.
void EnsureGgmlLogging() {
    static std::once_flag once;
    std::call_once(once, [] {
        ggml_log_set(LogGgml, nullptr);
        ggml_set_abort_callback(LogGgmlAbort);
    });
}

// ggml-vulkan(4b326040)은 로더 버전만 보고 물리 디바이스의 apiVersion을 보지 않아,
// 로더는 1.3이지만 디바이스 드라이버가 1.1인 기기(예: Adreno 650)에서
// ggml_backend_vk_init(0)가 null vkGetBufferDeviceAddress 호출로 즉사한다.
// ggml을 열기 전에 0번 대상 GPU의 Vulkan 1.2와 timeline semaphore 지원을 먼저 확인한다.
bool ProbeVulkan12Device() {
    auto enumerateVersion = reinterpret_cast<PFN_vkEnumerateInstanceVersion>(
        vkGetInstanceProcAddr(nullptr, "vkEnumerateInstanceVersion"));
    if (!enumerateVersion) return false;

    uint32_t loaderVersion = 0;
    if (enumerateVersion(&loaderVersion) != VK_SUCCESS || loaderVersion < VK_API_VERSION_1_2) {
        return false;
    }

    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "bandmr-vk-probe";
    appInfo.applicationVersion = 1;
    appInfo.apiVersion = VK_API_VERSION_1_2;

    VkInstanceCreateInfo createInfo{};
    createInfo.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    createInfo.pApplicationInfo = &appInfo;

    VkInstance instance = VK_NULL_HANDLE;
    if (vkCreateInstance(&createInfo, nullptr, &instance) != VK_SUCCESS || instance == VK_NULL_HANDLE) {
        return false;
    }
    struct InstanceGuard {
        VkInstance instance;
        ~InstanceGuard() { vkDestroyInstance(instance, nullptr); }
    } guard{instance};

    uint32_t deviceCount = 0;
    if (vkEnumeratePhysicalDevices(instance, &deviceCount, nullptr) != VK_SUCCESS || deviceCount == 0) {
        return false;
    }
    std::vector<VkPhysicalDevice> devices(deviceCount);
    if (vkEnumeratePhysicalDevices(instance, &deviceCount, devices.data()) != VK_SUCCESS || deviceCount == 0) {
        return false;
    }
    devices.resize(deviceCount);

    VkPhysicalDevice selected = VK_NULL_HANDLE;
    VkPhysicalDeviceProperties selectedProps{};
    for (VkPhysicalDevice dev : devices) {
        VkPhysicalDeviceProperties props{};
        vkGetPhysicalDeviceProperties(dev, &props);
        if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU ||
            props.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU) {
            selected = dev;
            selectedProps = props;
            break;
        }
        if (selected == VK_NULL_HANDLE && props.deviceType != VK_PHYSICAL_DEVICE_TYPE_CPU) {
            selected = dev;
            selectedProps = props;
        }
    }
    if (selected == VK_NULL_HANDLE || selectedProps.apiVersion < VK_API_VERSION_1_2) {
        return false;
    }

    VkPhysicalDeviceVulkan12Features vk12Features{};
    vk12Features.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES;
    VkPhysicalDeviceFeatures2 features2{};
    features2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
    features2.pNext = &vk12Features;
    vkGetPhysicalDeviceFeatures2(selected, &features2);
    return vk12Features.timelineSemaphore == VK_TRUE;
}

// ggml_backend_opencl_reg()는 장치 프로브 전에 내부 initialized 플래그를 먼저 세운다.
// 프로브 중 __wrap_exit가 예외를 던지면 내부 reg.iface가 null로 남아 재호출 시 SIGSEGV가 나므로,
// 첫 호출이 예외로 끝났다면 이후 호출은 nullptr을 돌려줘 재진입을 막는다.
ggml_backend_reg_t OpenClRegistry() {
    static std::mutex mutex;
    static ggml_backend_reg_t cached = nullptr;
    static bool probed = false;
    std::lock_guard<std::mutex> lock(mutex);
    if (!probed) {
        probed = true;
        cached = ggml_backend_opencl_reg();
    }
    return cached;
}

#ifdef BANDMR_WITH_HEXAGON
constexpr int kCdspDomainId = 3;
constexpr int kMinHexagonArch = 73;
constexpr int kMaxHexagonArch = 85;

std::mutex& HexagonMutex() {
    static std::mutex mutex;
    return mutex;
}

int ProbeHexagonArchLocked() {
    static int cached = 0;
    static bool probed = false;
    if (!probed) {
        probed = true;
        if (htpdrv_init() == 0) {
            int hwArch = 0;
            if (htpdrv_get_arch(kCdspDomainId, &hwArch) == 0 && hwArch >= kMinHexagonArch) {
                cached = hwArch > kMaxHexagonArch ? kMaxHexagonArch : hwArch;
            }
        }
    }
    return cached;
}

ggml_backend_reg_t HexagonRegistry() {
    static ggml_backend_reg_t cached = nullptr;
    static bool probed = false;
    std::lock_guard<std::mutex> lock(HexagonMutex());
    if (!probed) {
        probed = true;
        cached = ggml_backend_hexagon_reg();
    }
    return cached;
}
#endif

} // namespace

ggml_backend_t OpenGgufBackend(int kind, int threads) {
    EnsureGgmlLogging();
    switch (kind) {
        case kGgufBackendCpu: {
            ggml_backend_t backend = ggml_backend_cpu_init();
            if (!backend) throw std::runtime_error("Failed to initialize ggml CPU backend");
            if (threads > 0) ggml_backend_cpu_set_n_threads(backend, threads);
            return backend;
        }
        case kGgufBackendVulkan: {
            static const bool supported = ProbeVulkan12Device();
            if (!supported) {
                throw std::runtime_error("ggml Vulkan backend requires a Vulkan 1.2+ device");
            }
            ggml_backend_t backend = ggml_backend_vk_get_device_count() > 0 ? ggml_backend_vk_init(0) : nullptr;
            if (!backend) throw std::runtime_error("ggml Vulkan backend is unavailable");
            return backend;
        }
        case kGgufBackendOpenCl: {
            ggml_backend_reg_t reg = OpenClRegistry();
            ggml_backend_t backend = reg && ggml_backend_reg_dev_count(reg) > 0
                ? ggml_backend_dev_init(ggml_backend_reg_dev_get(reg, 0), nullptr)
                : nullptr;
            if (!backend) throw std::runtime_error("ggml OpenCL backend is unavailable");
            return backend;
        }
#ifdef BANDMR_WITH_HEXAGON
        case kGgufBackendHexagon: {
            if (GetGgufHexagonArch() <= 0) {
                throw std::runtime_error("ggml Hexagon backend requires Hexagon v73+ hardware");
            }
            ggml_backend_reg_t reg = HexagonRegistry();
            ggml_backend_t backend = reg && ggml_backend_reg_dev_count(reg) > 0
                ? ggml_backend_dev_init(ggml_backend_reg_dev_get(reg, 0), nullptr)
                : nullptr;
            if (!backend) throw std::runtime_error("ggml Hexagon backend is unavailable");
            return backend;
        }
#endif
        default:
            throw std::runtime_error("Unknown ggml backend kind: " + std::to_string(kind));
    }
}

bool IsGgufOpenClAvailable() {
    EnsureGgmlLogging();
    try {
        ggml_backend_reg_t reg = OpenClRegistry();
        return reg && ggml_backend_reg_dev_count(reg) > 0;
    } catch (...) {
        return false;
    }
}

int GetGgufHexagonArch() {
#ifdef BANDMR_WITH_HEXAGON
    EnsureGgmlLogging();
    try {
        std::lock_guard<std::mutex> lock(HexagonMutex());
        return ProbeHexagonArchLocked();
    } catch (...) {
        return 0;
    }
#else
    return 0;
#endif
}

// ggml-opencl은 커널 빌드 실패 등에서 exit(1)로 프로세스를 끝낸다. 링커 옵션 --wrap=exit로
// 그 호출을 받아 예외로 바꿔, JNI 경계에서 분리 오류로 끝나게 한다.
extern "C" [[noreturn]] void __wrap_exit(int status) {
    throw std::runtime_error("ggml backend aborted with exit(" + std::to_string(status) + ")");
}
