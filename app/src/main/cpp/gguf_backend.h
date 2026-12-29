#pragma once

#include <ggml-backend.h>

// Kotlin GgufBackend.nativeId와 같은 값.
enum GgufBackendKind {
    kGgufBackendCpu = 0,
    kGgufBackendVulkan = 1,
    kGgufBackendOpenCl = 2,
    kGgufBackendHexagon = 3,
};

// 지정한 백엔드만 연다. 열 수 없으면 std::runtime_error를 던진다.
// ggml 전역 레지스트리(ggml_backend_init_by_type 등)는 등록된 백엔드를 모두 조회해
// Vulkan만 쓸 때도 OpenCL 드라이버를 건드리므로 쓰지 않는다.
ggml_backend_t OpenGgufBackend(int kind, int threads);

// OpenCL 장치를 조회만 한다(커널은 컴파일하지 않는다). 드라이버가 없거나 ggml이 지원하지 않는 GPU면 false.
bool IsGgufOpenClAvailable();

// Hexagon NPU(HTP) 하드웨어 아키텍처 번호(73~85)를 반환한다.
// SDK 미포함 빌드이거나 FastRPC 드라이버/v73 이상 HTP를 지원하지 않으면 0.
int GetGgufHexagonArch();
