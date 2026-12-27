# GGUF Vulkan 분리 크래시 분석 — Vulkan 1.1 기기 (SM-N986N)

> 관찰·분석 기준: 앱 0.1.30 (versionCode 32), 2026-12-16. 아래 본문과 코드 위치는 그 시점의 크래시 분석 기록이다.
>
> **후속 해결 (`b419a56`, 2026-12-20)**: `OpenGgufBackend(kGgufBackendVulkan)`이 `ggml_backend_vk_init` 호출 전에 `ProbeVulkan12Device()`로 물리 GPU의 Vulkan 1.2 및 `timelineSemaphore` 지원을 확인하도록 수정해 SIGSEGV를 사전 차단했다(미지원 기기는 프로세스 종료 없이 `GpuSeparationException`으로 안내). GPU 크래시 마커도 `GpuExecution.kt`(`GPU_ATTEMPT_MARKER_NAME`)로 옮겨 앱 시작 정리(`BandMrApp.cleanUpStaleFiles`)에서 소비한다.

## 요약

**SM-N986N(갤럭시 노트20 울트라, SD865+/Adreno 650, Android 13)에서 GPU 가속 + Vulkan으로 GGUF 분리를 시작하면 `nativeOpen` 안에서 결정적으로 SIGSEGV(fault addr 0x0)로 프로세스가 죽는다.** 재현 2/2.

원인은 이 기기의 GPU 드라이버가 **Vulkan 1.1**인데 ggml이 Vulkan 1.2 코어 함수 `vkGetBufferDeviceAddress`를 무조건 호출하기 때문이다. Android 로더는 1.3을 보고하지만 ggml은 로더 버전만 확인하고 디바이스의 `apiVersion`은 보지 않는다. 이 드라이버에서 `vkGetBufferDeviceAddress`는 디스패치 테이블이 null인 트램폴린으로 연결되어 첫 호출에 즉사한다.

결론: **이 기기에서는 Vulkan GGUF 분리가 구조적으로 불가능**하다(아래 "왜 고쳐도 안 되는지" 참고). CPU 분리·ONNX 경로·나머지 전 기능은 정상이며, 앱의 자동 복구(크래시 마커 → GPU 자동 비활성화 → CPU 폴백)는 설계대로 동작함을 실기기로 검증했다.

업스트림에 동일 이슈가 이미 보고·수정 진행 중이다: [llama.cpp PR #34420](https://github.com/ggml-org/llama.cpp/pull/34420) (2026-12-11, Adreno 650에서 재현된 정확히 같은 크래시).

## 환경

| 항목 | 값 |
|---|---|
| 기기 | SM-N986N (갤럭시 노트20 울트라), Android 13 / SDK 33 |
| GPU / 드라이버 | Adreno 650 (SD865+), Qualcomm 사유 드라이버 `db7e7066a2` (빌드 05/11/25), 디바이스 Vulkan **1.1** |
| 앱 | com.bandmr.app 0.1.30 (versionCode 32) |
| ggml | FetchContent 핀 `4b326040f9303c302abf1ab9703261be2286b167` ([CMakeLists.txt](../app/src/main/cpp/CMakeLists.txt)), `libbsroformer_jni.so`에 정적 링크 |
| 비교 대상 | SM-S931N (Android 17, Vulkan 1.3급 최신 드라이버) — 동일 앱·동일 경로 **전부 통과** |

## 크래시 스택

```
SIGSEGV (fault addr 0x0), tid DefaultDispatcher, libbsroformer_jni.so
vk::Device::getBufferAddress            ← vkGetBufferDeviceAddress null 디스패치에서 사망
  ← ggml_vk_create_buffer (BDA 경로)     ggml-vulkan-buffers.cpp:202
  ← ggml_vk_init_iq_grids                ggml-vulkan.cpp:602 → :5898
  ← ggml_vk_init ← ggml_backend_vk_init ← OpenGgufBackend ← nativeOpen
```

AdrenoVK 드라이버 초기화 로그 직후 **약 8ms**에 사망. 엔진을 여는 즉시이며 추론 단계까지 가지도 못한다.

## 근본 원인

1. `ggml_backend_vk_init` → `ggml_vk_init`에서 `vk::enumerateInstanceVersion()`(**로더** 버전)가 ≥1.2인지만 확인하고 디바이스의 `apiVersion`은 보지 않는다 — `ggml-vulkan.cpp:6225-6230`. 이 기기 로더는 1.3을 보고하므로 통과.
2. `vk12_features.bufferDeviceAddress`를 읽어 `device->buffer_device_address`를 세운다 — `ggml-vulkan.cpp:5206-5209`(0 초기화 없이 선언), `:5451`.
3. 이후 첫 버퍼 생성에서 `vk::Device::getBufferAddress` → `vkGetBufferDeviceAddress` 호출 — `ggml-vulkan-buffers.cpp:202`. Vulkan 1.1 디바이스에서 이 심볼은 디스패치 엔트리가 null이라 `addr 0x0`에서 사망.

업스트림 분석(PR #34420)에 따르면 같은 로더에서 `vkGetBufferDeviceAddressKHR`는 실제로 존재하고 동작하지만, ggml이 디바이스 생성 때 `VK_KHR_buffer_device_address` 확장을 켜지 않아 코어 심볼만 부른다. 또한 Vulkan 1.2 미만 디바이스는 timeline semaphore도 없을 수 있는데 ggml은 이를 무조건 생성한다 — 그래서 PR은 BDA 우회와 함께 **timeline semaphore 미지원 디바이스를 지원 대상에서 거부해 CPU로 폴백**시키는 방향이다.

### 왜 고쳐도 안 되는지

PR #34420 작성자가 확인한 바로, BDA만 KHR 경로로 우회해 고쳐도 이 드라이버는 다음 단계인 `vkCreateComputePipeline`(q4_k 등 컴퓨트 셰이더)에서 `VK_ERROR_UNKNOWN`으로 실패한다. 즉 **크래시 지점을 넘겨도 Vulkan 분리 자체가 이 드라이버에서 동작하지 않는다** — 올바른 결과는 "디바이스 거부 → CPU 폴백"이며 그것이 PR의 실제 구현이다.

## 재현 타임라인 (2026-12-16 세션)

| 시각 | 사건 |
|---|---|
| ~00:00:42 | 첫 분리 실행 — 진행 텍스트가 `분리 중… N구간`(`(GPU)` 접미사 없음, `ExecutionBackend.GPU.stageSuffix` 미적용) → **CPU로 성공** |
| 00:01:19.7xx | 두 번째 분리 시작 → 프로세스 최초의 `OpenGgufBackend(VULKAN)` → AdrenoVK 초기화 ~8ms 후 SIGSEGV. 분리 WakeLock 획득 434ms 후 사망 |
| 이후 | `gpu_separation_in_progress` 마커가 남아 `gpuCrashedLastTime`이 GPU 가속을 자동 OFF → SCNet ONNX 분리가 CPU로 성공. 설정 UI에서 GPU 토글 OFF 확인 |
| 00:42:15 | GPU 가속 재활성 후 Demucs GGUF 재분리로 재현 → 동일 스택·동일 fault addr로 사망 |

- 원본·재현 모두 톰스톤에서 동일 backtrace. 세션 전체 FATAL/ANR 0건, 이 SIGSEGV만 2건.
- 같은 시각에 다른 앱(Google 앱)이 Vulkan을 정상 사용 — **Vulkan 자체는 멀쩡하고, 깨지는 것은 ggml의 1.2 전용 BDA 경로뿐**이다.

## 영향 범위 판단

| 구분 | 판정 |
|---|---|
| Vulkan **1.1** 디바이스 (SD865/865+/870·Adreno 650, 구형 Exynos/Mali 보급기) | 크래시. 로더가 1.3을 보고하는 Android 기기에서 발생 |
| Vulkan **1.2+** 디바이스 | 정상 예상 — SM-S931N(최신 Adreno)에서 동일 빌드 전 경로 통과로 실증 |
| OpenCL 분리 | 이 기기에서는 미검증(모델 미다운로드 상태로 폰 연결 끊김). 퀄컴 권장 경로이며 ggml-vulkan과 다른 코드 경로 |
| CPU·ONNX 분리 | 정상 — 이 기기에서 실증 |
| 사용자 경험 | GPU를 켠 상태로 GGUF 분리 시 앱이 **1회 종료** → 마커가 GPU를 자동 비활성화 → 이후 CPU로 분리. 설정에서 GPU를 다시 켜면 재발 |

기준선은 폰의 연식이 아니라 **디바이스 Vulkan `apiVersion` ≥ 1.2**다. 대략 SD 8 Gen 1(Adreno 730, 2021 말~) 이후 플래그십이 1.3 드라이버를 싣는다. 단 Adreno 최신 드라이버에도 별개의 셰이더 컴파일 이슈가 보고되어 있어(llama.cpp #28635, #19746) "1.3이면 무조건 안전"은 아니다.

## 현재 앱의 처리

분리를 시작할 때 `GPU_ATTEMPT_MARKER`를 남기고 정상 종료 시 지운다. 프로세스가 죽어 마커가 남아 있으면 다음 분리에서 `gpuCrashedLastTime`이 GPU 가속을 자동으로 끄고 CPU로 진행한다 — 이 기기에서 실제로 발동해 이후 분리가 CPU로 완료됨을 확인했다. 따라서 사용자는 최초 1회의 종료 이후 추가 조치 없이 CPU 분리로 이어진다.

## 관련 코드

| 위치 | 내용 |
|---|---|
| `GpuExecution.kt:66` | `gpuMethodBlocker` — 모델+방식 조합의 분리 불가 사유를 반환 |
| `GpuExecution.kt:77` | `isAdrenoSoc` — `Build.SOC_MANUFACTURER`로 퀄컴 판별 |
| `GpuExecution.kt:85` | `gpuCrashedLastTime` — 마커 잔존 시 GPU 자동 비활성화 |
| `SeparationService.kt:302` | `GPU_ATTEMPT_MARKER` (`gpu_separation_in_progress`) |
| `GgufSeparator.kt` | `GgufBackend` CPU=0 / VULKAN=1 / OPENCL=2 |
| `CMakeLists.txt:132` | ggml 핀 `4b326040` |
| FetchContent `ggml-vulkan.cpp:6225` | 로더 버전만 확인(디바이스 apiVersion 미확인) |
| FetchContent `ggml-vulkan-buffers.cpp:202` | 크래시 지점 `getBufferAddress` |

## 참고 링크

- [llama.cpp PR #34420 — fix segfault on Vulkan 1.1 Android devices (Adreno 650)](https://github.com/ggml-org/llama.cpp/pull/34420)
- [llamadart #782 — null vkGetBufferDeviceAddress on Mali-G68 / Galaxy A53](https://github.com/leehack/llamadart/issues/782) (동일 패턴, Vulkan 1.1.177)
- [llama.cpp #28635](https://github.com/ggml-org/llama.cpp/issues/28635), [#19746](https://github.com/ggml-org/llama.cpp/issues/19746) — 최신 Adreno의 별개 Vulkan 이슈들
- E2E 리포트: `1216-e2e.html` (19/21 통과, 이 크래시가 유일 실패 항목)
