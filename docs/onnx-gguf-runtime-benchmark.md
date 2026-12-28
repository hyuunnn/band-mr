# AI 분리 런타임 실기기 벤치마크 (CPU vs GPU · ONNX vs GGUF)

Band MR의 온디바이스 AI 분리 기능에서 **CPU vs GPU** 전환과 **ONNX vs GGUF** 도입 과정에서 흩어져 있던 기록([이슈 #1](https://github.com/hyuunnn/band-mr/issues/1), [이슈 #18](https://github.com/hyuunnn/band-mr/issues/18), [v0.1.13](https://github.com/hyuunnn/band-mr/releases/tag/v0.1.13), [v0.1.15](https://github.com/hyuunnn/band-mr/releases/tag/v0.1.15), [v0.1.16](https://github.com/hyuunnn/band-mr/releases/tag/v0.1.16), [model-v4](https://github.com/hyuunnn/band-mr/releases/tag/model-v4))을 한데 묶고, **2026-12-12~13 연결된 갤럭시 S25(SM-S931N, Android 17)** 에서 최신 `feat/demucs-gguf`(`979ba72`) Release 빌드로 직접 측정한 속도·CPU·GPU·RAM·출력 파일 비교 결과를 정리한다.

---

## 핵심 요약

1. **CPU → GPU 가속은 모든 ONNX·Demucs GGUF 모델에서 확실히 빠르고 RAM도 크게 줄인다.**
   - 30초 입력 기준: ONNX Demucs **1.82~1.90배**, Demucs GGUF **2.31~2.56배**, SCNet-Roformer ONNX **2.76배** 빨라졌다.
   - 3분 15초 실제 곡(44구간) 지속 실행에서도 ONNX Demucs **1.59~1.74배**(약 3분 → 1분 50~54초), Demucs GGUF **1.97~2.41배**(약 5분 41초~6분 57초 → 2분 53초) 빨라졌다.
   - 피크 RAM(RSS)도 GPU에서 크게 줄어든다(ONNX CPU **3.4~3.5 GiB** → GPU **0.7~1.1 GiB**, GGUF CPU **~700 MiB** → GPU **~460 MiB**).
2. **Demucs만 동일 조건으로 비교하면 속도는 ONNX가 빠르고, 메모리·용량은 GGUF가 압도적으로 유리하다.**
   - 30초 입력: ONNX GPU **14.7~15.0초** vs GGUF GPU **19.6~20.2초**(GGUF가 1.33~1.35배 느림). CPU는 ONNX **27.3~28.0초** vs GGUF **46.7~50.1초**(1.71~1.79배 느림).
   - 3분 15초 실제 곡: ONNX GPU **1분 50~54초** vs GGUF GPU **2분 53초**(1.52~1.57배 느림). CPU는 ONNX **2분 55초~3분 18초** vs GGUF **5분 41초~6분 57초**(1.95~2.11배 느림).
   - 대신 GGUF는 **피크 RAM이 CPU에서 ONNX의 약 20%(700 vs 3,530 MiB), GPU에서 약 40%(460 vs 1,130 MiB)** 이며, 모델 파일도 4스템 `236 → 105 MB`, 6스템 `178 → 74 MB`, 세션 초기화도 `2.4~2.5초 → 0.3~0.4초`로 훨씬 가볍다.
3. **출력 결과물 차이는 CPU/GPU 및 ONNX/GGUF 모두 청감상 구분하기 어려운 수준으로 매우 작다.**
   - **ONNX CPU vs ONNX GPU**: 30초·3분 15초 모두 Demucs 4·6스템(피아노 제외) SNR **68.9~85.6 dB**, 상관계수 **≥ 0.99999994**, 평균 차이 **0.01~0.13 LSB**, 최대 **1~8 LSB**. SCNet-Roformer도 SNR **65.0~80.5 dB**, 상관계수 **≥ 0.99999984**.
   - **ONNX CPU vs GGUF CPU**: FP32 vs FP16 가중치인데도 3분 15초 실제 곡 기준 SNR **64.3~78.9 dB**, 상관계수 **≥ 0.99999982**, RMS 차이 **−93.4 dBFS 이하**, 평균 **0.05~0.30 LSB**.
   - **ONNX GPU vs GGUF GPU / GGUF CPU vs GGUF GPU**: Vulkan FP 연산·누적 차이로 CPU끼리보다는 크지만 3분 15초 실제 곡 기준 SNR **57.1~70.2 dB**, 상관계수 **≥ 0.99999902**, 최악 RMS 차이 **−80.4 dBFS**, 평균 **0.4~2.0 LSB** 수준이다.
4. **BS-Roformer SW 6스템 GGUF는 `ggml-vulkan` 기본 제출 크기(100노드) 조정으로 SM-S931N Vulkan 실행을 복구했다.**
   - 수정 전에는 1구간 첫 추론(`last_total_flops == 0`)에서 100개 연산 묶음(`181 ops, 262.77 GFLOP`)이 단일 Vulkan 커맨드 버퍼로 제출되며 Adreno 830(`0800.64.8`) 워치독(TDR)에 걸려 약 7.3초 시점에 `vk::Queue::submit: ErrorDeviceLost`로 실패해 CPU 폴백(30초 **375.7초**, 구간당 ~36.8초)으로 떨어졌다.
   - [BandMrApp.kt](../app/src/main/java/com/bandmr/app/BandMrApp.kt) `onCreate`에서 `Os.setenv("GGML_VK_MAX_NODES_PER_SUBMIT", "20", false)`로 제출 단위를 제한하자 30초 10구간이 **189.0초(1구간 14.2초, 전체 추론 중앙값 19.4초, GPU 점유 평균 94.0%, CPU 0.13코어, 피크 RSS 714 MiB)** 로 끝까지 통과했다(CPU 폴백 대비 약 **2.0배 빠르고 CPU 시간 61배 절감**). Demucs GGUF GPU 출력은 수정 전후 비트 단위로 완전히 동일했다(`max 0 LSB`).
   - 2026-12-16에 현재 코드(FP16, 독립 실행 파일)로 다시 확인했다. 기본값(100)은 1구간에서 2회 모두 `vk::Queue::submit: ErrorDeviceLost`로 끝났고, 20은 2회 모두 3구간을 12.2~13.2초에 통과했다. 같은 날 앞서 기본값으로 1구간이 통과한 실행도 한 번 있어, 기본값이 매번 실패하는 것은 아니다. ggml은 엔진을 연 뒤 첫 추론에서만 연산량 기준 분할을 하지 않으므로(`last_total_flops == 0`) 분리마다 엔진을 여는 앱에서는 매번 첫 구간이 해당한다. Demucs 6스템 GGUF는 구간당 기본값 2.30~2.48초, 20에서 2.38~2.79초로 차이가 측정 편차 안이고 출력은 같았다.

5. **BS-Roformer SW 6스템은 Adreno에서 `ggml-opencl`이 `ggml-vulkan`보다 구간당 약 6배 빠르다(2026-12-14, [7장](#7-bs-roformer-opencl-백엔드-2026-12-14)).**
   - SM-S931N에서 4초 구간 추론이 Vulkan **13.7~29.1초** → OpenCL 중앙값 **3.42초**, 30초 입력 전체가 **189초 → 34.4초**로 줄었다. 3분 입력(60구간) 지속 실행은 열 쓰로틀링을 포함해 **5분 26초**다.
   - CPU 출력 대비 오차도 OpenCL(SNR **69.2~102.6 dB**)이 Vulkan(**46.6~48.1 dB**)보다 작다.
   - 앱은 설정에서 고른 GPU 방식(Vulkan 기본, OpenCL은 퀄컴 기기에서 선택)으로만 실행하고, 실패하면 다른 방식이나 CPU로 넘기지 않는다. Demucs GGUF는 이후 `ROLL` 연산을 제거해 OpenCL 실행이 가능해졌으나, 실측에서 Vulkan보다 15~22% 느리고 GPU 메모리 잔류·`ggml_cl_pad` 스택 UB 부담이 있어 `openCl = false`를 유지한다([9장](#9-demucs-gguf-opencl-백엔드-실측-2026-12-26)).

### 모델·백엔드 선택 가이드 (기준선 `979ba72`, 후속 최적화는 [`#22`](issue-22-inference-optimization.md)·[`#28`](issue-28-bs-roformer-vulkan-fa.md)·[`#32`](issue-32-hexagon-npu-poc.md) 문서 참고)

| 목적 | 권장 선택 |
|---|---|
| 갤럭시 S25(SM-S931N) 기준 가장 빠른 Demucs 분리 | **Demucs ONNX + GPU(WebGPU)** (3분 15초 곡 약 1분 50~54초) |
| 4스템 최고 품질 + 빠른 속도 + 적당한 메모리 | **SCNet-Roformer ONNX + GPU(WebGPU)** (3분 15초 곡 약 2분 01초, 피크 734 MiB) |
| GPU 미지원/비활성화 기기에서 메모리 부족 방지 | **Demucs GGUF + CPU** (피크 ~700 MiB vs ONNX ~3.5 GiB) |
| 모델 다운로드 용량·저장 공간 절약 | **Demucs GGUF** (4스템 105 MB / 6스템 74 MB) |
| BS-Roformer 6스템 사용 | **GGUF + GPU/NPU(Qualcomm Hexagon v73~v85는 Hexagon NPU 권장([`#32`](issue-32-hexagon-npu-poc.md)), 그 외 Adreno는 OpenCL, 그 밖은 Vulkan)** (SM-S931N 단독 CLI 기준 OpenCL 30초 34.4초·피크 533~562 MiB vs Vulkan 피크 576 MiB; 앱 내 Vulkan은 2장 기준선 30초 189초·피크 714 MiB이며 `v0.1.35`~`v0.1.36` 최적화 후 비쓰로틀 구간 ~11~12초, Hexagon NPU `OPLOWER=0`은 구간 ~2.6초·무쓰로틀) |

---

## 1. 측정 환경과 방법

| 항목 | 값 |
|---|---|
| 기기 | 갤럭시 S25 (`SM-S931N`) |
| OS / 빌드 | Android 17, `CP2A.260605.016.S931NKSSEDZL2` |
| SoC / GPU / 드라이버 | SM8750 (Snapdragon 8 Elite for Galaxy), Adreno 830, `vulkan.adreno.so 0800.64.8` |
| 앱 커밋 / 빌드 | `feat/demucs-gguf` (`979ba72`, 3분 15초 Demucs 8개·30초 3회 반복은 `f7ffab7`), Release APK + `testBuildType="release"`, 네이티브 CMake Release |
| ONNX 런타임 | `onnxruntime-android:1.29.0` (CPU 4스레드 / WebGPU) |
| GGUF 런타임 | 앱 내 `ggml` (`libbsroformer_jni.so`, CPU 4스레드 / Vulkan) |
| 입력 A (단기 비교) | 30.0초, 44.1 kHz 스테레오 PCM16 WAV, `1,323,000`프레임, SHA-256 `6d2d614514011f0cb95485769621a2eb4c0779e17de350416e44a9eddb1ccc24` |
| 입력 B (실제 곡 지속 성능) | 3분 15.2초(195.2초), 44.1 kHz 스테레오 PCM16 WAV, `8,608,256`프레임, SHA-256 `2e5ab8bb5381eca8df2fdd7d0c8a9fd2611afbe5ff7303c4e64a76755adb8c22` |
| 청크 규격 | Demucs·SCNet: 262,144프레임(약 5.94초), 25% 크로스페이드 (30초=7구간, 3분 15초=44구간) / BS-Roformer: 176,400프레임(4.0초), 25% 크로스페이드 (30초=10구간) |

측정은 조합마다 별도 instrumentation 프로세스(`am instrument`)를 띄워 앱과 동일한 `separateStemChunks` 파이프라인으로 수행했다(측정용 임시 하네스는 측정 완료 후 제거함).
- **wall time**: 모델 열기 + 세션/엔진 초기화(`setupSec`) + 추론(`inferTotalSec`) + 오버랩-애드·WAV 기록(`pipelineOtherSec`) 전체. (MixCache 디코딩 제외)
- **CPU**: `/proc/self/stat`의 `utime + stime`(총 CPU 초)과 `평균 CPU 코어 = procCpuSec / wallSec`.
- **RAM(피크 RSS)**: `/proc/self/status`의 `VmRSS` 50ms 폴링 최고값과 `VmHWM` 중 큰 값. (프로세스 기준이며 Vulkan/WebGPU의 dma-buf 커널 할당 일부는 빠질 수 있음)
- **GPU 점유**: `/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage` 50ms 폴링의 시스템 전체 평균 및 활성(5% 이상) 비율.
- **출력 비교**: 두 출력 디렉터리의 스템 WAV 전체 샘플을 스트리밍 비교해 프레임 수 일치, 기준 RMS(dBFS), 차이 RMS(dBFS), SNR(dB), Pearson 상관계수, 평균/최대 절대 차이(LSB)를 산출했다.

---

## 2. 실기기 측정 결과 — 30초 입력 (전 모델 · 최신 `979ba72`)

2026-12-13에 동일 30.0초 입력(`1,323,000`프레임)으로 앱의 **전체 6개 분리 모델 × CPU/GPU**를 `979ba72` Release 빌드에서 직접 측정한 결과다.

| 모델 / 런타임 / 백엔드 | wall (초) | 초기화 (초) | 순수 추론 합계 (초) | 구간 추론 중앙값 (초) | CPU 시간 (초) | 평균 CPU 코어 | 피크 RSS (MiB) | GPU 점유 평균 / 활성 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Demucs 4스템 · ONNX · CPU | 27.27 | 1.79 | 24.78 | 3.42 | 100.55 | 3.69 | 3,532 | 0.1% / 0.2% |
| Demucs 4스템 · ONNX · GPU | 15.02 | 2.52 | 11.67 | 1.46 | 8.30 | 0.55 | 1,113 | 60.7% / 69.0% |
| Demucs 4스템 · GGUF · CPU | 46.69 | 0.09 | 46.27 | 6.48 | 177.09 | 3.79 | 697 | 0.0% / 0.0% |
| Demucs 4스템 · GGUF · GPU | 20.25 | 0.43 | 19.41 | 2.73 | 5.47 | 0.27 | 461 | 68.2% / 73.3% |
| Demucs 6스템 · ONNX · CPU | 27.98 | 1.98 | 25.12 | 3.61 | 101.71 | 3.64 | 3,446 | 0.0% / 0.0% |
| Demucs 6스템 · ONNX · GPU | 14.70 | 2.36 | 11.39 | 1.53 | 7.49 | 0.51 | 1,137 | 62.1% / 73.2% |
| Demucs 6스템 · GGUF · CPU | 50.09 | 0.08 | 49.50 | 6.93 | 185.05 | 3.69 | 698 | 0.0% / 0.0% |
| Demucs 6스템 · GGUF · GPU | 19.56 | 0.29 | 18.79 | 2.61 | 7.03 | 0.36 | 457 | 45.0% / 46.1% |
| SCNet-Roformer · ONNX · CPU | 43.23 | 2.38 | 40.04 | 5.45 | 149.28 | 3.45 | 3,482 | 0.0% / 0.1% |
| SCNet-Roformer · ONNX · GPU | 15.65 | 2.59 | 12.16 | 1.61 | 10.08 | 0.64 | 728 | 36.6% / 41.9% |
| BS-Roformer 6스템 · GGUF · GPU (수정 후, `max_nodes=20`) | 189.04 | 0.27 | 188.14 | 19.40 | 24.00 | 0.13 | 714 | 94.0% / 95.0% |
| BS-Roformer 6스템 · GGUF · GPU (수정 전 기본값 100) | 실패 (7.67초) | — | 7.31 (1구간 중단) | — | 7.66 | 1.00 | 544 | 59.5% / 60.1% |
| BS-Roformer 6스템 · GGUF · CPU (폴백 실측)* | 375.73 | — | — | ~36.8 (구간) | 1,463.66 | 3.90 | 810 | 1.1% / 1.1% |

> *BS-Roformer 참고: 수정 전(`GGML_VK_MAX_NODES_PER_SUBMIT` 기본 100)에는 1구간 262.77 GFLOP 단일 제출이 Adreno 830 워치독에 걸려 `vk::Queue::submit: ErrorDeviceLost`로 중단됐고, `bsroformer-gguf-gpu-s1`에서는 1구간 7.19초에 실패한 뒤 CPU 4스레드 10구간(구간당 36.27~37.70초)으로 자동 폴백 완료했다. [BandMrApp.kt](../app/src/main/java/com/bandmr/app/BandMrApp.kt) `onCreate`에서 `GGML_VK_MAX_NODES_PER_SUBMIT=20`을 설정한 뒤에는 1구간 14.19초, 2~10구간 17.38~20.58초로 10구간 전량 Vulkan에서 완료됐다. 동일 설정으로 `Demucs 4스템 GGUF GPU`도 30초 추론 중앙값 `2.99초`·출력 `max 0 LSB`(비트 동일)로 무회귀를 확인했다.

### 30초 비교 배율 요약

| 비교 항목 | wall 배율 | 구간 추론 중앙값 배율 | 피크 RSS 변화 |
|---|---:|---:|---:|
| **CPU → GPU**: Demucs 4스템 ONNX | 1.82배 빠름 | 2.35배 빠름 | 3,532 → 1,113 MiB (−68.5%) |
| **CPU → GPU**: Demucs 6스템 ONNX | 1.90배 빠름 | 2.36배 빠름 | 3,446 → 1,137 MiB (−67.0%) |
| **CPU → GPU**: Demucs 4스템 GGUF | 2.31배 빠름 | 2.37배 빠름 | 697 → 461 MiB (−33.9%) |
| **CPU → GPU**: Demucs 6스템 GGUF | 2.56배 빠름 | 2.65배 빠름 | 698 → 457 MiB (−34.6%) |
| **CPU → GPU**: SCNet-Roformer ONNX | 2.76배 빠름 | 3.38배 빠름 | 3,482 → 728 MiB (−79.1%) |
| **CPU → GPU**: BS-Roformer 6스템 GGUF (`max_nodes=20`) | 1.99배 빠름 | ~1.90배 빠름 | 810 → 714 MiB (−11.9%) |
| **ONNX → GGUF**: Demucs 4스템 CPU | 1.71배 느림 | 1.89배 느림 | 3,532 → 697 MiB (−80.3%) |
| **ONNX → GGUF**: Demucs 6스템 CPU | 1.79배 느림 | 1.92배 느림 | 3,446 → 698 MiB (−79.7%) |
| **ONNX → GGUF**: Demucs 4스템 GPU | 1.35배 느림 | 1.87배 느림 | 1,113 → 461 MiB (−58.6%) |
| **ONNX → GGUF**: Demucs 6스템 GPU | 1.33배 느림 | 1.71배 느림 | 1,137 → 457 MiB (−59.8%) |

### 30초 3회 연속 반복 시 열 쓰로틀링 편차 (2026-12-12, `f7ffab7`)

동일 30초 입력으로 Demucs 8개 조합을 순서만 바꿔 쉬지 않고 3회 연속 실행(총 24회)했을 때의 wall time 범위는 다음과 같았다.

| 설정 | 1회 (초) | 2회 (초) | 3회 (초) | 중앙값 (초) | 관찰 |
|---|---:|---:|---:|---:|---|
| Demucs 4스템 · ONNX · CPU | 22.99 | 30.78 | 28.99 | 28.99 | 발열 시 30초대 |
| Demucs 4스템 · ONNX · GPU | 14.63 | 14.31 | 14.28 | 14.31 | 1,200 MHz 부근 일정 유지 |
| Demucs 4스템 · GGUF · CPU | 53.14 | 59.66 | 64.05 | 59.66 | 발열 시 64초까지 증가 |
| Demucs 4스템 · GGUF · GPU | 20.83 | 34.51 | 44.51 | 34.51 | 연속 부하 시 GPU 클럭 443~525 MHz 저하 |
| Demucs 6스템 · ONNX · CPU | 26.05 | 29.28 | 30.81 | 29.28 | 4스템과 유사 |
| Demucs 6스템 · ONNX · GPU | 14.40 | 14.10 | 15.37 | 14.40 | 14~15초대 일정 유지 |
| Demucs 6스템 · GGUF · CPU | 51.82 | 46.91 | 57.92 | 51.82 | 4스템보다 소폭 빠름(27M vs 42M) |
| Demucs 6스템 · GGUF · GPU | 20.11 | 32.10 | 28.20 | 28.20 | 연속 부하 시 28~32초대 |

---

## 3. 실기기 측정 결과 — 3분 15초 실제 곡 (44구간 지속 성능)

실제 곡(`input-song.wav`, 195.2초, `8,608,256`프레임, 44구간) 전체를 끝까지 분리했을 때의 지속 성능·발열 반영 결과다.

| 모델 / 런타임 / 백엔드 | wall (초) | 소요 시간 | 초기화 (초) | 구간 추론 중앙값 (초) | CPU 시간 (초) | 평균 CPU 코어 | 피크 RSS (MiB) | GPU 점유 평균 / 활성 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Demucs 4스템 · ONNX · CPU | 197.69 | 3분 18초 | 1.62 | 4.16 | 728.57 | 3.69 | 3,534 | 5.0% / 24.0%* |
| Demucs 4스템 · ONNX · GPU | 113.90 | 1분 54초 | 1.89 | 2.54 | 19.35 | 0.17 | 1,107 | 91.5% / 96.4% |
| Demucs 4스템 · GGUF · CPU | 416.77 | 6분 57초 | 0.15 | 9.71 | 1,586.54 | 3.81 | 700 | 0.1% / 0.7% |
| Demucs 4스템 · GGUF · GPU | 172.65 | 2분 53초 | 0.38 | 4.14 | 33.09 | 0.19 | 468 | 75.7% / 77.4% |
| Demucs 6스템 · ONNX · CPU | 174.89 | 2분 55초 | 1.51 | 4.02 | 673.06 | 3.85 | 3,439 | 0.0% / 0.0% |
| Demucs 6스템 · ONNX · GPU | 109.68 | 1분 50초 | 1.64 | 2.46 | 19.23 | 0.18 | 1,138 | 89.6% / 95.0% |
| Demucs 6스템 · GGUF · CPU | 340.70 | 5분 41초 | 0.12 | 7.64 | 1,264.34 | 3.71 | 707 | 0.0% / 0.0% |
| Demucs 6스템 · GGUF · GPU | 172.70 | 2분 53초 | 0.30 | 3.76 | 40.73 | 0.24 | 474 | 71.6% / 72.6% |
| SCNet-Roformer · ONNX · GPU | 120.57 | 2분 01초 | 1.94 | 2.54 | 32.18 | 0.27 | 734 | 76.3% / 79.2% |

> *시스템 전체 `gpu_busy_percentage` 지표 특성상 CPU 실행 중 화면 컴포지터 등 타 프로세스 활동이 일부 포함될 수 있다.

### 실제 곡(3분 15초)에서 드러난 특징
- **지속 부하에서 ONNX GPU도 구간당 1.5초 → 2.5초로, GGUF GPU도 2.7초 → 3.8~4.1초로 함께 열 쓰로틀링 영향을 받는다.**
- 그럼에도 ONNX GPU는 3분 15초 곡을 **1분 50초~2분 01초**(실시간 대비 1.6~1.8배), GGUF GPU는 **2분 53초**(실시간 대비 1.13배)에 마쳐, 둘 다 CPU 대비 뚜렷하게 빠르다.
- **CPU 사용 시간과 배터리 부담** 차이가 극명하다. 3분 15초 곡 기준 ONNX GPU는 프로세스 CPU 시간을 **19.2~19.4초(0.17~0.18코어)**, GGUF GPU는 **33.1~40.7초(0.19~0.24코어)** 만 쓰지만, CPU 모드는 **673~1,587초(3.7~3.8코어)** 를 소모한다.
- **GGUF에서 6스템이 4스템보다 CPU에서 더 빠른 이유**: `htdemucs_6s`는 27M 파라미터(하부 Transformer 384ch), `htdemucs` 4스템은 42M 파라미터(하부 Transformer 512ch)라 원본 연산량 자체가 4스템 쪽이 크다.
- **GGUF Demucs가 ONNX보다 느린 이유**:
  1. `ggml`은 LLM(행렬곱) 중심 엔진이라 Conv 전용 커널·퓨전이 강한 ONNX Runtime 대비 CNN 비중이 큰 Demucs에 불리하다. [htdemucs.cpp](../app/src/main/cpp/htdemucs/htdemucs.cpp)는 Conv1d를 `im2col + matmul`, ConvTranspose를 행렬곱 + `pad`/`roll`/`add` 수동 overlap-add로 풀고, 중간 `permute`·`cont` 복사가 많으며, 어텐션도 Flash Attention이 아닌 일반 softmax 경로다.
  2. ONNX Demucs는 STFT/iSTFT까지 GPU 그래프에 통합하지만, GGUF Demucs는 매 구간 CPU에서 `double` FFT로 STFT/iSTFT와 정규화를 처리해 GPU와 왕복 전송한다(실제 곡 GPU 평균 점유 ONNX 90~92% vs GGUF 72~76%).
  3. 가중치만 FP16이고 연산 누적은 FP32(`GGML_PREC_F32`)다. GPU에서는 Adreno 830 드라이버가 `VK_KHR_cooperative_matrix`를 노출하지 않아(`matrix cores: none`) FP16 텐서 코어 가속을 받지 못하고, CPU에서는 `arm64-v8a` 호환성을 위해 기본 ISA로 빌드하므로 런타임 SIMD 분기가 강한 ONNX Runtime 대비 FP16 가중치 해제·연산 속도가 크게 떨어진다.
- **BS-Roformer Vulkan의 최적화 한계**: Adreno 830에서 `matrix cores: none` 상태로 GPU 점유율이 이미 평균 94.0%(활성 95.0%)에 포화되어 있고 파이프라인 오버헤드도 0.3%(`0.63초`)뿐이다. 같은 품질·현재 Vulkan 백엔드 안에서는 추가 단축 여지가 크지 않으며(오버랩을 25%→12.5%로 줄여도 ~14% 수준), 큰 폭의 가속은 Q8 양자화(품질 검증 필요)나 NPU(QNN) 등 다른 백엔드 전환이 필요하다. 이후 추가한 `ggml-opencl` 백엔드는 같은 기기에서 구간당 약 6배 빠르다([7장](#7-bs-roformer-opencl-백엔드-2026-12-14)).

> **기준선 시점 참고 (`979ba72` / `f7ffab7`)**: 위 3장 분석은 2장·3장 측정 당시 구현 기준이다. 이후 Demucs의 `ROLL` 제거·`float` 병렬 STFT·`GGML_LLAMAFILE` CPU 가속 및 BS-Roformer Vulkan 무손실 최적화(−22%, FA −9~10%)는 [추론 최적화 기록](issue-22-inference-optimization.md)·[이슈 #28 기록](issue-28-bs-roformer-vulkan-fa.md)에, Q8_0 기각과 Demucs OpenCL 실측 결과는 아래 [8장](#8-bs-roformer-q8_0과-fp16-비교-2026-12-1416)·[9장](#9-demucs-gguf-opencl-백엔드-실측-2026-12-26)에 정리되어 있다.

---

## 4. 분리 결과 파일(WAV) 수치 비교

모든 완료 출력은 입력과 프레임 수가 정확히 일치했고(`1,323,000` 또는 `8,608,256`프레임), NaN/Inf는 발생하지 않았다.
- **SNR (dB)**: `10·log10(기준 신호 에너지 / 차이 에너지)`. 높을수록 일치도가 높다. (60 dB 이상이면 차이 에너지가 원신호의 100만분의 1 수준)
- **RMS 차이 (dBFS)**: 차이 파형의 16비트 풀스케일 대비 레벨.
- **피아노 스템 제외 이유**: 30초 입력(`refRmsDbfs = −82.4 dBFS`)과 3분 15초 입력(`−67.2 dBFS`) 모두 피아노 성분이 사실상 무음에 가까워 상대 SNR만 낮게 왜곡된다. 피아노 스템의 절대 차이 RMS는 30초 `−97.0~−122.1 dBFS`(최대 1~2 LSB), 3분 15초 `−94.3~−119.6 dBFS`(최대 1~6 LSB)로 극히 작다.

### 4-1. 30초 입력 출력 비교 (`979ba72`, `1,323,000`프레임)

| 기준 → 비교 | 범위 | SNR 범위 (dB) | 최소 상관계수 | 최악 RMS 차이 (dBFS) | 평균 절대 차이 (LSB) | 최대 샘플 차이 (LSB) |
|---|---|---:|---:|---:|---:|---:|
| **ONNX CPU → ONNX GPU** (Demucs 4스템) | 전체 | 73.2 ~ 82.9 | 0.99999998 | −103.4 | 0.01 ~ 0.05 | 1 |
| **ONNX CPU → ONNX GPU** (Demucs 6스템) | 피아노 제외 | 68.9 ~ 84.7 | 0.99999994 | −103.2 | 0.01 ~ 0.05 | 3 |
| **ONNX CPU → ONNX GPU** (SCNet-Roformer) | 전체 | 65.0 ~ 80.5 | 0.99999984 | −90.8 | 0.03 ~ 0.32 | 15 |
| **GGUF CPU → GGUF GPU** (Demucs 4스템) | 전체 | 61.8 ~ 70.2 | 0.99999967 | −86.2 | 0.18 ~ 0.85 | 21 |
| **GGUF CPU → GGUF GPU** (Demucs 6스템) | 피아노 제외 | 49.2 ~ 67.8 | 0.99999483 | −89.1 | 0.39 ~ 0.67 | 41 |
| **ONNX CPU → GGUF CPU** (Demucs 4스템) | 전체 | 66.9 ~ 78.9 | 0.99999990 | −100.6 | 0.05 ~ 0.09 | 4 |
| **ONNX CPU → GGUF CPU** (Demucs 6스템) | 피아노 제외 | 61.8 ~ 81.9 | 0.99999971 | −100.6 | 0.03 ~ 0.08 | 9 |
| **ONNX GPU → GGUF GPU** (Demucs 4스템) | 전체 | 61.4 ~ 70.2 | 0.99999964 | −86.2 | 0.19 ~ 0.86 | 21 |
| **ONNX GPU → GGUF GPU** (Demucs 6스템) | 피아노 제외 | 47.4 ~ 67.8 | 0.99999225 | −87.3 | 0.42 ~ 0.68 | 52 |
| **GGUF CPU → GGUF GPU** (BS-Roformer 6스템, `max_nodes=20`) | 활성 스템* | 47.2 ~ 48.5 | 0.99999051 | −71.3 | 3.01 ~ 5.52 | 136 |

> *BS-Roformer 30초 입력에서는 `guitar`(−123.0 dBFS, 최대 1 LSB)·`piano`(무음, 0 LSB)·`vocals`(무음, 0 LSB)가 사실상 무음이라 활성 스템(`bass`, `drums`, `other`) 기준으로 표기했다.

### 4-2. 3분 15초 실제 곡 출력 비교 (`8,608,256`프레임, 44구간)

| 기준 → 비교 | 범위 | SNR 범위 (dB) | 최소 상관계수 | 최악 RMS 차이 (dBFS) | 평균 절대 차이 (LSB) | 최대 샘플 차이 (LSB) |
|---|---|---:|---:|---:|---:|---:|
| **ONNX CPU → ONNX GPU** (Demucs 4스템) | 전체 | 76.1 ~ 85.6 | 0.99999999 | −99.1 | 0.05 ~ 0.13 | 8 |
| **ONNX CPU → ONNX GPU** (Demucs 6스템) | 피아노 제외 | 72.0 ~ 85.2 | 0.99999997 | −101.6 | 0.03 ~ 0.08 | 4 |
| **GGUF CPU → GGUF GPU** (Demucs 4스템) | 전체 | 57.1 ~ 70.2 | 0.99999902 | −80.4 | 0.41 ~ 1.96 | 33 |
| **GGUF CPU → GGUF GPU** (Demucs 6스템) | 피아노 제외 | 58.2 ~ 68.4 | 0.99999924 | −83.8 | 0.65 ~ 1.57 | 51 |
| **ONNX CPU → GGUF CPU** (Demucs 4스템) | 전체 | 74.0 ~ 78.3 | 0.99999998 | −95.3 | 0.13 ~ 0.25 | 17 |
| **ONNX CPU → GGUF CPU** (Demucs 6스템) | 피아노 제외 | 64.3 ~ 78.9 | 0.99999982 | −93.4 | 0.05 ~ 0.30 | 23 |
| **ONNX GPU → GGUF GPU** (Demucs 4스템) | 전체 | 57.1 ~ 69.8 | 0.99999902 | −80.4 | 0.42 ~ 1.97 | 33 |
| **ONNX GPU → GGUF GPU** (Demucs 6스템) | 피아노 제외 | 57.7 ~ 67.8 | 0.99999915 | −83.7 | 0.65 ~ 1.59 | 50 |

#### 결과물 비교 해석
- **ONNX CPU ↔ GGUF CPU**는 FP32 대 FP16 가중치 차이에도 3분 15초 전 구간에서 평균 0.3 LSB 이하(SNR 64~79 dB)로 거의 동일하다.
- **GGUF Vulkan(GPU)** 쪽에서 차이가 상대적으로 커지는 것(`GGUF CPU → GPU`와 `ONNX GPU → GGUF GPU`가 거의 같은 수치)은 Vulkan 셰이더의 부동소수점 연산 순서·정밀도 차이에 기인한다. 그래도 최악 스템(드럼)이 SNR 57.1 dB / RMS −80.4 dBFS / 상관계수 0.99999902라 실제 음악 재생에서 청감 차이를 구분하기 어렵다.
- 단, 이 비교는 두 런타임 간 **수치 일치성** 검증이며, 정답 스템 기준 데이터셋 평가가 아니다. [이슈 #18](https://github.com/hyuunnn/band-mr/issues/18)에서 MUSDB18 발췌 3곡을 쟀을 때 4스템 GGUF는 SI-SDR 중앙값 차이가 최대 0.31 dB였으나 6스템 `other`가 한 곡에서 `−6.30 → −15.13 dB`로 떨어진 기록이 있었으므로, 6스템 GGUF 품질은 더 큰 정답 표본으로 재검증할 여지가 남아 있다.

---

## 5. 흩어져 있던 기존 기록 통합 정리

| 출처 | 시기 / 환경 | 핵심 기록 | 이번 실측과의 관계 |
|---|---|---|---|
| [v0.1.13](https://github.com/hyuunnn/band-mr/releases/tag/v0.1.13) | SM-S931N, Android 16, CPU | SCNet-Roformer(152 MB, SDR 9.72) 추가. 3분 28초 곡 분리 시 SCNet XL 약 16분 → SCNet-Roformer CPU 약 4분, 40초 곡 46초. | 이번 30초 SCNet CPU 43.2초(GPU 15.7초), 3분 15초 GPU 2분 01초로 이어짐. |
| [이슈 #1](https://github.com/hyuunnn/band-mr/issues/1) | SM-S931N, ORT 1.29.0 | SCNet Small·Tran Small(품질 열위), SubRoformer Base(415 MB·연산량 810배), BS PolarFormer ONNX(CPU 6초당 25초+, 2.7~4.0 GB, WebGPU/FP16 강제 종료) 모두 미채택. | 대형 Transformer를 ONNX WebGPU로 돌리기 어려워 ggml Flash Attention(GGUF) 경로를 검토하게 된 직접 배경. |
| [v0.1.15](https://github.com/hyuunnn/band-mr/releases/tag/v0.1.15) | SM-S931N, Android 16, ORT 1.29.0 | WebGPU 가속 도입. 6초 구간(첫 구간 제외) CPU → WebGPU: Demucs 4s `2.37 → 1.43초`(1.66배), Demucs 6s `3.39 → 1.53초`(2.22배), SCNet `3.25 → 1.67초`(1.95배). 추론 후 VmRSS `3.5 GB → 482~667 MB`. CPU/GPU 상관계수 1.000000. | 이번 30초 구간 중앙값(ONNX GPU Demucs 4s 1.46초, 6s 1.53초, SCNet 1.61초)과 정확히 일치. 이번 피크 RSS(728~1,137 MiB)는 실행 중 최고값(`VmHWM`) 기준이라 사후 `VmRSS`보다 높게 찍힘. |
| [v0.1.16](https://github.com/hyuunnn/band-mr/releases/tag/v0.1.16) | SM-S931N, Android 16 | GPU 가속 UX·안정화 검증. Demucs 6스템 GPU 20초 곡 약 15초, SCNet CPU 약 23초. | 단기 입력 실사용 시간과 부합. |
| [이슈 #18](https://github.com/hyuunnn/band-mr/issues/18) | SM-S931N, Android 17 | ① BS-Roformer ggml Vulkan 프로파일(행렬곱 ~36%, Flash Attention ~22%), 실패 경로·NaN 검사 보강(`6988039`). ② 20초 WAV 예비 비교: 앱 ONNX WebGPU(`15.55s/1,075 MiB`, `19.74s/966 MiB`) vs standalone `stems.cpp` GGUF Vulkan(`7.22s/263 MiB`, `7.60s/320 MiB`). ③ SCNet FP16 연산은 WebGPU NaN·CPU GELU 미지원 실패, weight-only FP16은 용량만 26.3% 감소(`151.6 → 111.7 MB`). | ②는 `stems.cpp`와 앱의 청크·오버랩·정규화가 다른 예비 비교였다. 이번 **동일 조건 앱 통합 비교**에서는 Demucs GGUF가 메모리(~460 MiB)는 여전히 크게 앞서지만 속도는 ONNX GPU가 더 빨랐다. |
| [model-v4](https://github.com/hyuunnn/band-mr/releases/tag/model-v4) | SM-S942N (Vulkan) | BS-RoFormer SW 6스템 FP16 GGUF(350 MB, ggml Flash Attention) 4초 청크 중앙값 3.52초. Demucs 4·6스템 FP16 GGUF 배포. | 이번 SM-S931N(Adreno 830, `0800.64.8`)에서는 기본 100노드 제출 시 1구간 ~7.3초에 `ErrorDeviceLost`가 발생했으나, `GGML_VK_MAX_NODES_PER_SUBMIT=20`으로 10구간 전량 Vulkan 완주(1구간 14.2초, 중앙값 19.4초) 확인. |

---

## 6. ONNX가 있는데 GGUF를 추가한 이유와 결론

1. **ONNX의 FP32 한계와 높은 메모리**: Demucs·SCNet ONNX는 FP16 연산·int8 양자화 시 NaN/왜곡/커널 미지원이 발생해 FP32로 유지해야 했고, CPU 실행 시 피크 3.4~3.5 GiB를 점유한다. GGUF FP16은 CPU ~700 MiB, GPU ~460 MiB로 줄여 저메모리·CPU 전용 환경에서 실용성이 높고 다운로드 용량도 절반 이하로 줄인다.
2. **대형 Transformer(BS-Roformer) 온디바이스 실행 통로**: ONNX WebGPU에서는 긴 시간축 어텐션의 중간 텐서 병목과 메모리 한계로 실용화가 어려웠으나, ggml Flash Attention 기반으로 BS-Roformer 6스템을 앱에 통합할 수 있었다.
3. **다만 "Demucs도 GGUF가 더 빠르다"는 가설은 이번 동일 조건 실측으로 기각됐다.** Demucs에서는 ONNX WebGPU가 단기(1.33~1.35배)·장기 실제 곡(1.52~1.57배) 모두 더 빠르고 열 안정성도 우수하다. 따라서 현재 앱에서는 기본값인 **Demucs ONNX + GPU**를 속도 우선 옵션으로 유지하고, **Demucs GGUF**는 저메모리·소용량 옵션으로, **BS-Roformer GGUF**는 고품질 6스템 옵션(Vulkan, 퀄컴 기기는 OpenCL 선택 가능)으로 병행 제공하는 구성이 합리적이다.

---

## 7. BS-Roformer OpenCL 백엔드 (2026-12-14)

같은 FP16 GGUF와 같은 그래프를 `ggml-opencl`(Adreno용 커널)로 실행한 결과다. 앱의 네이티브 타깃(`bs_roformer`, `gguf_backend`, OpenCL 로더, ggml `4b326040`)을 그대로 링크한 독립 실행 파일을 `adb shell`에서 돌려 쟀고, 앱 안에서는 계측 테스트로 같은 경로가 동작하는지 확인했다.

| 항목 (SM-S931N, Adreno 830, 드라이버 `0800.64.8`) | Vulkan | OpenCL |
|---|---|---|
| 4초 구간 추론 | 13.69 / 21.53 / 29.05 / 19.45초 (앞 4구간) | 중앙값 3.42초 (3.37~3.68초, 10구간) |
| 30초 입력 추론 합계 | 188.14초 (2장, 앱 내 순수 추론 합계; wall 189.04초) | 34.42초 |
| 3분 입력(30초 입력 6회 반복, 60구간) | 측정하지 않음 | 326.15초, 구간 중앙값 5.67초 (3.36~8.49초) |
| 엔진 열기 | 0.3~0.8초 | 커널 캐시 없음 25.7~34.9초, 있음 0.9~1.3초 |
| 프로세스 피크 RSS | 576 MiB | 533~562 MiB |
| CPU 출력 대비 SNR (bass·drums·other) | 46.6~48.1 dB | 69.2~102.6 dB |
| CPU 출력 대비 평균 / 최대 차이 | 3.20~5.76 / 68~137 LSB | 0.00~0.16 / 0.8~13.9 LSB |

- 3분 입력은 충전 중에 배터리 38.0°C에서 시작해 42.9°C(시스템 발열 단계 2)까지 올랐고, 5구간(3.42초)과 10구간(5.47초) 사이부터 구간당 5~6초로 느려졌다.
- CPU 기준 출력은 같은 소스를 Mac(arm64)의 ggml CPU 백엔드로 실행한 앞 3구간이다. 입력이 합성음이라 `vocals`·`guitar`·`piano`는 −109 dBFS 이하로 사실상 무음이어서 뺐다. 실제 곡의 스템별 품질 비교는 하지 않았다.
- 앱 안(14초 합성 입력, 5구간): 커널 캐시가 없는 첫 실행은 첫 구간까지 40.0초, 이후 구간당 약 3.5초였고, 캐시가 생긴 두 번째 실행은 첫 구간까지 5.8초였다. 커널 캐시는 `code_cache/opencl-kernels`에 321개 파일 8.3 MB로 남는다.
- Demucs 6스템 GGUF는 OpenCL에서 `Unsupported Demucs backend operator: ROLL`로 그래프 검사에서 걸려 실행되지 않는다. *(이후 `ROLL` 제거 후 OpenCL 실측은 [9장](#9-demucs-gguf-opencl-백엔드-실측-2026-12-26) 참고)*
- `ggml-opencl`은 Adreno와 Intel GPU만 지원한다. 다른 Adreno 세대·드라이버에서는 측정하지 않았다.
- OpenCL은 엔진을 닫아도 GPU 메모리를 돌려주지 않는다(2026-12-16, 독립 실행 파일, `dumpsys gpu --gpumem`). 장치 조회 뒤 16 MB, 엔진을 열면 412 MB, 추론 중 900~1,160 MB, 엔진을 닫은 뒤 436 MB였고 한 프로세스에서 두 번째로 열고 닫아도 같았다. Vulkan은 닫으면 26 MB로 돌아온다. `ggml-opencl`이 컨텍스트·커널·사전 할당 버퍼(약 395 MB)를 프로세스 수명으로 잡고 해제 API를 두지 않기 때문이다. 대신 같은 프로세스의 두 번째 열기는 2.0초다.

---

## 8. BS-Roformer Q8_0과 FP16 비교 (2026-12-14~16)

앱의 BS-Roformer를 FP16(350 MB)에서 Q8_0(188 MB, 행렬 가중치만 Q8_0)으로 바꿀지 검토하며 잰 결과다. **실기기 결과(8.1) 때문에 교체하지 않았고 앱은 FP16을 그대로 쓴다.** [MUSDB18 7초 발췌](https://github.com/sigsep/sigsep-mus-db/releases/download/v0.4.0/MUSDB18-7-STEMS.zip)의 test 앞 20곡을 Mac(arm64)의 ggml CPU 백엔드 8스레드로, 앱과 같은 4초 구간·25% 오버랩으로 분리했다. **2~7장의 BS-Roformer 수치는 모두 FP16으로 잰 것이다.**

| 스템 | FP16 SDR 평균 (dB) | Q8_0 SDR 평균 (dB) | Q8_0 − FP16 평균 (dB) | 곡별 차이 범위 (dB) |
|---|---|---|---|---|
| vocals | 11.84 | 11.84 | −0.004 | −0.029 ~ +0.034 |
| drums | 11.42 | 11.42 | +0.000 | −0.036 ~ +0.109 |
| bass | 7.92 | 7.90 | −0.019 | −0.157 ~ +0.052 |
| other (other + guitar + piano) | 6.77 | 6.76 | −0.008 | −0.123 ~ +0.027 |

- SDR은 발췌 전체에서 `10·log10(‖정답‖² / ‖정답 − 추정‖²)`로 구했다(museval 방식이 아니다). MUSDB18에는 기타·피아노 정답이 없어 두 스템을 `other`에 합쳐 평가했고, 단독 품질은 확인하지 못했다.
- 두 모델의 출력을 직접 비교한 SNR 중앙값은 vocals 39.3, bass 37.0, drums 36.8, guitar 33.2, other 31.2, piano 28.4 dB다(−60 dBFS보다 큰 스템만). 가장 벌어진 곡은 piano 18.6 dB, other 20.1 dB였다. 같은 FP16의 Vulkan·CPU 출력 차이(46.6~48.1 dB)보다 크지만 SDR은 나빠지지 않았다.
- Mac CPU 처리 시간은 20곡 합계 FP16 450.3초, Q8_0 270.0초로 Q8_0이 1.67배 빨랐다. 30초 합성 입력의 구간 추론 중앙값은 FP16 8.37초, Q8_0 5.34초다.

### 8.1 실기기 (SM-S931N, 2026-12-16)

앱의 네이티브 코드를 링크한 독립 벤치로 30초 합성 입력의 앞 1~3구간을 실행했다. 구간 수가 적고 배터리 온도 32~35°C에서 잰 값이다.

| 백엔드 | FP16 구간당 | Q8_0 구간당 | Q8_0 출력 |
|---|---|---|---|
| OpenCL | 3.15~3.36초 | 4.05~4.30초 | 정상 (CPU 대비 SNR 43~49 dB) |
| Vulkan | 13.4초 | 34~41초 | 깨짐 (CPU 대비 상관계수 0 근처, SNR −9~−11 dB) |
| CPU 4스레드 | 23.7초 | 14.6초 | 정상 |

- Q8_0을 Vulkan으로 돌리면 값은 유한하지만 CPU 출력과 무관한 결과가 나온다. 두 번 실행해 같은 값이 나왔고, 같은 세션의 FP16 Vulkan은 정상이었다. NaN/Inf 검사에 걸리지 않아 앱에서는 오류 없이 망가진 스템이 저장된다.
- `GGML_VK_DISABLE_INTEGER_DOT_PRODUCT=1`로 정수 내적 경로를 꺼도 출력이 깨졌다(구간당 15.5초). 원인은 특정하지 못했다.
- OpenCL에서는 Q8_0이 FP16보다 25~30% 느리다. LLM 단일 토큰 생성(`ne11 = 1`)처럼 가중치 읽기 대역폭이 병목인 작업에서는 용량이 절반인 Q8_0이 유리하지만, BS-Roformer는 4초 구간 하나가 345프레임 × 62밴드(약 2.1만 토큰)로 묶이는 대형 배치 행렬곱(GEMM)이라 같은 가중치를 수많은 토큰에 재사용한다. 이때 `ggml-opencl`의 배치 행렬곱 커널(`kernel_mul_mm_f16_f32_l4_lm` vs `kernel_mul_mm_q8_0_f32_l4_lm`)에서는 가중치 전송량 절감보다 Q8_0 블록의 실시간 역양자화 비용이 더 크게 작용한다(게다가 Q8_0은 `ne11 < 32`이거나 비연속 입력이면 `mul_mv`로 떨어진다). Q8_0이 나은 것은 다운로드 크기와 CPU 속도뿐이므로, OpenCL 전용으로도 Q8_0으로 교체하지 않는다.

---

## 9. Demucs GGUF OpenCL 백엔드 실측 (2026-12-26)

[추론 최적화 기록](issue-22-inference-optimization.md)에서 `htdemucs.cpp`의 `ROLL` 연산을 `ggml_pad_ext`로 제거한 뒤, Demucs GGUF(6스템·4스템)도 OpenCL에서 BS-Roformer처럼 빨라지는지 `SM-S931N` 실기기에서 검증했다. 앱과 동일한 NDK Release 플래그·정적 `ggml`(`4b326040`)·`GGML_VK_MAX_NODES_PER_SUBMIT=20`·`segment=262144`·`threads=4`로 독립 실행 파일을 링크해 결정론적 44.1 kHz 스테레오 합성 입력 3구간을 측정했다.

**결론: Demucs GGUF는 OpenCL을 켜지 않는다(`ModelRuntime.GGML_DEMUCS`의 `openCl = false` 유지).** 출력 손상은 없으나 Vulkan보다 오히려 **15~22% 더 느리고**, 종료 후 GPU 메모리 잔류(~436 MB)와 핀 고정 `ggml-opencl`의 `ggml_cl_pad` 스택 UB 부담만 늘어난다.

### 9.1 속도·메모리 비교 (`SM-S931N`)

| 모델 (시작 온도) | 백엔드 | 초기화 | 청크 1 / 2 / 3 (ms) | 평균 (ms) | Vulkan 대비 | 피크 `VmHWM` |
|---|---|---:|---|---:|---:|---:|
| **Demucs 6스템** (29.6℃) | **Vulkan** | 203 ms | 2,343 / 2,162 / 2,183 | **2,229** | 기준 | 323.7 MiB |
| **Demucs 6스템** (27.7℃) | **OpenCL** *(캐시 히트)* | 476 ms *(최초 17.8초)* | 2,669 / 2,653 / 2,670 | **2,664** | **+19.5% 느림** *(정상 구간 +22.5%)* | 335.5 MiB |
| **Demucs 6스템** (29.6℃) | CPU (4T, llamafile) | 62 ms | 2,775 / 2,699 / 2,818 | 2,764 | +24.0% 느림 | 547.6 MiB |
| **Demucs 4스템** (33.2℃) | **Vulkan** | 195 ms | 2,615 / 2,468 / 2,465 | **2,516** | 기준 | 309.5 MiB |
| **Demucs 4스템** (33.2℃) | **OpenCL** *(캐시 히트)* | 569 ms | 2,799 / 2,835 / 3,028 | **2,887** | **+14.8% 느림** | 318.2 MiB |
| **Demucs 4스템** (33.2℃) | CPU (4T, llamafile) | 86 ms | 3,007 / 3,040 / 3,014 | 3,021 | +20.1% 느림 | 556.9 MiB |

- **역순 확인 (6스템, 34.5℃, Vulkan → OpenCL 2구간)**: Vulkan `2,591 / 2,345 ms` (평균 **2,468 ms**) vs OpenCL `2,957 / 3,072 ms` (평균 **3,014 ms**, **+22.2% 느림**). 실행 순서와 무관하게 Vulkan이 일관되게 빠르다.
- Demucs는 `GGML_LLAMAFILE=ON`이 적용된 4스레드 CPU(2.76~3.02초)와 OpenCL(2.66~2.89초)의 격차도 크지 않다.

### 9.2 CPU 출력 대비 정확도·손상 검증 (3구간 전수 비교)

| 모델 · 비교 | 총 샘플 수 | `non_finite` | 전체 SNR | 상관계수 `r` | `max_abs` | PCM16 최대 / 평균 오차 | 스템별 SNR (dB) |
|---|---:|---:|---:|---:|---:|---:|---|
| **6스템 · OpenCL vs CPU** | 9,437,184 | **0** | **67.25 dB** | 0.99999991 | `9.40e-4` | 31 / 0.73 LSB | 64.4 / 69.0 / 65.9 / 43.3 / 45.0 / 46.5 |
| **6스템 · Vulkan vs CPU** | 9,437,184 | **0** | **67.58 dB** | 0.99999991 | `4.14e-4` | 14 / 1.05 LSB | 63.4 / 71.0 / 67.0 / 10.4 / 12.7 / 13.6 |
| **4스템 · OpenCL vs CPU** | 6,291,456 | **0** | **67.04 dB** | 0.99999990 | `1.52e-3` | 50 / 1.11 LSB | 62.1 / 67.5 / 67.8 / 47.9 |
| **4스템 · Vulkan vs CPU** | 6,291,456 | **0** | **63.78 dB** | 0.99999979 | `1.17e-3` | 38 / 1.50 LSB | 53.4 / 74.3 / 64.0 / 40.7 |

*(합성 입력의 6스템 3~5번 스템은 신호 진폭 자체가 ~`1e-4` 수준이라 절대 오차는 OpenCL `≤6.5e-5`, Vulkan `≤1.5e-4`로 청감상 무음이다.)*

- **출력 손상 없음**: 모든 스템에서 `non_finite = 0`이며, CPU 대비 오차는 Vulkan과 동등하거나 소폭 더 작다.
- **`ggml_cl_pad` 스택 UB 확인**: 핀 고정 `ggml-opencl.cpp:22157-22202`는 4바이트 `int` 스트라이드(`s_nb0..3`, `d_nb0..3`)를 `clSetKernelArg(..., sizeof(cl_ulong), ...)`으로 넘겨 스택 4바이트 초과 읽기 UB가 존재한다. 이번 실측에서 출력이 깨지지 않은 이유는 커널(`pad.cl:27-28`)이 인덱스 계산을 32비트 `uint`로 절단해 리틀엔디언 arm64의 상위 32비트 쓰레기 값이 마스킹됐기 때문이며, UB 자체가 해소된 것은 아니다. 향후 `ggml` 업그레이드나 패치로 UB를 고치더라도 Vulkan 대비 속도 열세와 프로세스 수명 GPU 메모리 잔류(~436 MB) 때문에 Demucs OpenCL 개방은 실익이 없다.
