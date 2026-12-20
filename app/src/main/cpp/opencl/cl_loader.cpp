// libOpenCL.so는 공개 NDK 라이브러리가 아니라 기기에 없을 수 있다. 링크 의존성으로 두면 그런 기기에서
// JNI 라이브러리 전체가 로드되지 않으므로, ggml-opencl이 처음 부르는 clGetPlatformIDs에서 dlopen한다.
// 라이브러리나 필수 함수가 하나라도 없으면 오류를 돌려줘 ggml이 OpenCL 장치를 0개로 보게 한다.
#include <CL/cl.h>
#include <android/log.h>
#include <dlfcn.h>

#include <array>
#include <cstddef>
#include <iterator>

extern "C" {

// 로드 전이거나 드라이버에 없는 함수는 여기로 온다. 반환값은 음수 오류 코드로 읽힌다.
long bandmr_cl_unavailable() { return -1; }

#define CL_FN(name) void* bandmr_cl_ptr_##name = reinterpret_cast<void*>(&bandmr_cl_unavailable);
#define CL_FN_OPTIONAL(name) CL_FN(name)
#include "cl_functions.def"
#undef CL_FN
#undef CL_FN_OPTIONAL

}

namespace {

constexpr const char* kTag = "BandMrOpenCl";

using GetPlatformIds = cl_int (*)(cl_uint, cl_platform_id*, cl_uint*);
using CreateBufferWithProperties = cl_mem (*)(
    cl_context, const cl_mem_properties*, cl_mem_flags, size_t, void*, cl_int*
);

CreateBufferWithProperties realCreateBufferWithProperties = nullptr;

// CL_FN_OPTIONAL은 OpenCL 2.1 이상에 추가된 cl_int 반환 함수다. ggml은 이를 지원하는 드라이버에서만
// 부르거나 오류 반환을 처리하므로, 구형 드라이버에 없어도 나머지로 실행할 수 있다.
struct Slot {
    const char* name;
    void** pointer;
    bool required;
};

const Slot kSlots[] = {
#define CL_FN(name) {#name, &bandmr_cl_ptr_##name, true},
#define CL_FN_OPTIONAL(name) {#name, &bandmr_cl_ptr_##name, false},
#include "cl_functions.def"
#undef CL_FN
#undef CL_FN_OPTIONAL
};

GetPlatformIds LoadOpenCl() {
    void* library = dlopen("libOpenCL.so", RTLD_NOW | RTLD_LOCAL);
    if (!library) {
        const char* err = dlerror();
        __android_log_print(
            ANDROID_LOG_WARN, kTag,
            "Failed to dlopen libOpenCL.so: %s", err ? err : "unknown"
        );
        return nullptr;
    }
    void* getPlatformIds = dlsym(library, "clGetPlatformIDs");
    bool complete = getPlatformIds != nullptr;
    if (!getPlatformIds) {
        __android_log_print(ANDROID_LOG_WARN, kTag, "Missing required OpenCL symbol: clGetPlatformIDs");
    }
    std::array<void*, std::size(kSlots)> resolved{};
    for (std::size_t i = 0; i < std::size(kSlots); ++i) {
        resolved[i] = dlsym(library, kSlots[i].name);
        if (kSlots[i].required && !resolved[i]) {
            __android_log_print(ANDROID_LOG_WARN, kTag, "Missing required OpenCL symbol: %s", kSlots[i].name);
            complete = false;
        }
    }
    if (!complete) {
        dlclose(library);
        return nullptr;
    }
    realCreateBufferWithProperties = reinterpret_cast<CreateBufferWithProperties>(
        dlsym(library, "clCreateBufferWithProperties")
    );
    for (std::size_t i = 0; i < std::size(kSlots); ++i) {
        if (resolved[i]) *kSlots[i].pointer = resolved[i];
    }
    return reinterpret_cast<GetPlatformIds>(getPlatformIds);
}

} // namespace

extern "C" cl_int clGetPlatformIDs(cl_uint num_entries, cl_platform_id* platforms, cl_uint* num_platforms) {
    static const GetPlatformIds real = LoadOpenCl();
    return real ? real(num_entries, platforms, num_platforms) : CL_DEVICE_NOT_FOUND;
}

// clCreateBufferWithProperties는 포인터(cl_mem)를 반환하고 오류를 errcode_ret로 알리므로
// 음수 오류 코드를 반환하는 공통 폴백(bandmr_cl_unavailable) 대신 직접 처리한다.
extern "C" cl_mem clCreateBufferWithProperties(
    cl_context context,
    const cl_mem_properties* properties,
    cl_mem_flags flags,
    size_t size,
    void* host_ptr,
    cl_int* errcode_ret
) {
    if (realCreateBufferWithProperties) {
        return realCreateBufferWithProperties(context, properties, flags, size, host_ptr, errcode_ret);
    }
    if (errcode_ret) *errcode_ret = CL_INVALID_OPERATION;
    return nullptr;
}
