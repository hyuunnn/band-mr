# 이슈 #28 BS-Roformer Vulkan Flash Attention 입력 연속화 검증 기록

- **관련 이슈**: [#28 v0.1.35 이후 남은 고효율 최적화 2건 — ① BS-Roformer Vulkan 전용 FA 입력(`Q/K/V`) 연속화](https://github.com/hyuunnn/band-mr/issues/28)
- **선행 기록**: [`docs/issue-22-inference-optimization.md`](issue-22-inference-optimization.md) · [`docs/onnx-gguf-runtime-benchmark.md`](onnx-gguf-runtime-benchmark.md)
- **기준 커밋**: `94bcf5f` (`main`, `v0.1.35` 최적화 반영 상태)
- **핀 고정 `ggml` 커밋**: `4b326040f9303c302abf1ab9703261be2286b167`
- **실기기 검증 환경**: 갤럭시 S25 (`SM-S931N`, Android 17, `CP2A.260605.016.S931NKSSEDZL2`, `SM8750` Snapdragon 8 Elite / Adreno 830)
- **검증 일시**: 2026-12-26

---

## 1. 핵심 요약

| 항목 | 결과 |
|---|---|
| **수정 범위** | `app/src/main/cpp/bs_roformer/src/model.cpp` 1개 파일 (`+15 / -3`줄, `BuildTransformersGraph`) |
| **출력 일치성 (3백엔드 전수)** | **Vulkan · OpenCL · CPU 4T 모두 100% 비트 동일 (`0 byte`, `0 LSB`, `SNR = ∞`, `non_finite = 0`)** |
| **Vulkan `FLASH_ATTN_EXT` 커널 (`PERF_LOGGER`, 35.2℃)** | Time **1.80×** (`2,943.1 → 1,636.0 ms`), Freq **2.02×** (`904.6 → 448.4 ms`), 합계 **1.85×** (`3,847.7 → 2,084.4 ms`) |
| **Vulkan 실제 벽시계 단축 (`max_nodes=20`)** | 비쓰로틀 첫 구간 평균 **−1,186 ms (−8.9%)**, 워밍업 후 2구간 **−1,332 ms (−10.6%)** (2구간 합 **−10.3%**, 35.2℃ 고온 1구간 **−939 ms / −7.0%**) |
| **피크 메모리 (`VmHWM`) & TDR** | Vulkan `576.4~576.9 → 577.4~577.6 MiB` (사실상 동등, `±1 MiB`), 첫 구간 `GGML_VK_MAX_NODES_PER_SUBMIT=20` TDR **0건** |
| **OpenCL · CPU 영향** | 분기(`backend_kind_ == kGgufBackendVulkan`)로 그래프 0노드 변경, 출력 0-bit 동일, 무회귀 |
| **최종 판정** | **채택 확정** (무손실, 메모리·TDR 무부담, Vulkan BS-Roformer 3분 60구간 기준 약 1분~1분 20초 단축) |

---

## 2. 변경 내용 및 독립 서브에이전트 교차 검증

### 2.1 원인 및 수정

`BSRoformer::BuildTransformersGraph`에서 Time/Freq Attention의 `ggml_flash_attn_ext` 입력인 `Q_rope`, `K_rope`, `V`가 `ggml_permute` / `ggml_view_4d`만 거친 비연속 스트라이드 뷰(`nb[1] = 4096 / 2048`) 상태로 넘어가 Vulkan Adreno 메모리 접근 효율이 크게 떨어지고 있었다.

- `const bool cont_fa_inputs = (backend_kind_ == kGgufBackendVulkan);` 로 **Vulkan 전용 분기**를 추가해 Time/Freq 각 레이어(12층)의 `Q_rope`, `K_rope`, `V`를 `ggml_cont`로 연속화했다(`+72`개 `CONT` 노드: `397 → 469`).
- `CanSplitQkvWeight == false` 폴백 경로는 기존부터 `V = ggml_cont(ctx, V_view)` / `fV = ggml_cont(ctx, fV_view)`를 수행하므로 `if (CanSplitQkvWeight(...))` 내부에서만 `V`/`fV`를 연속화해 이중 `ggml_cont`를 방지했다.
- `OpenCL`과 `CPU` 백엔드는 `cont_fa_inputs == false`로 기존 그래프와 완전히 동일하다.

### 2.2 독립 서브에이전트 교차 검증 결과 (**PASS**)

핀 고정 `ggml` (`4b326040`)의 `ggml.c`, `ggml-alloc.c`, `ggml-vulkan.cpp`, `copy.comp` 및 `AGENTS.md` 기준으로 독립 교차 검증을 수행했다.

1. **수치 동치성 및 FA 정렬 제약**: `ggml_cont`는 Vulkan `pipeline_cpy_32`로 무손실 32비트 복사를 수행하며, `DIM_HEAD = 64`·`view_offs = 0`으로 `ggml_flash_attn_ext`의 `nb[1..3] % 16 == 0` 및 `fa_aligned`·타일링·누적 순서가 완전히 유지됨.
2. **Inplace RoPE·메모리 할당·동기화 안전성**: `GGML_OP_CONT`는 `ggml_op_can_inplace == false`라 항상 독립 버퍼를 할당하고, `ggml_gallocr`가 `n_views`/`n_children`으로 `qk_out` 수명을 `K_cont`까지 보장함. Vulkan `overlaps_unsynced`가 `ROPE → CONT → FLASH_ATTN_EXT` 전 구간 배리어를 정상 삽입하며 피크 동시 활성 메모리 증가 없음.
3. **폴백·그래프 용량·TDR 안전성**: `CanSplitQkvWeight == false` 이중 `cont` 없음, `OpenCL`/`CPU` 0노드 변경, `kGraphCapacity = 65536` 대비 여유 충분, `GGML_VK_MAX_NODES_PER_SUBMIT=20` 하에서 경량 `CONT` 추가는 제출당 연산 밀도를 낮춰 TDR 위험 감소.
4. **주석 정합성(경미 권고 반영)**: 코드 주석의 단축률 표기를 실제 `SM-S931N` 실측치(`~-9~10.6% unthrottled chunk time, 0-bit identical`)에 맞게 반영.

---

## 3. 실기기 검증 방법 (`SM-S931N`)

- **바이너리**: 앱(`com.bandmr.app`)과 동일한 NDK Release 플래그(`-O3 -DNDEBUG -std=gnu++17`, 선택 ARM ISA 플래그 없음) 및 `.cxx/Release/4u5611j6/arm64-v8a` 정적 `ggml` 라이브러리(`libgguf_backend.a`, `libggml*.a`, `libbandmr_opencl.a`, `-Wl,--wrap=exit`, `libc++_shared.so`)로 수정 전(`bench_bsr_before`)·후(`bench_bsr_after`) 독립 `arm64-v8a` 실행 파일을 각각 빌드.
- **모델 및 환경**: 배포 `model-v4` `model-bs-roformer-6s.gguf` (`n_fft=2048, hop_length=512, num_bands=62, dim=256, depth=12, num_stems=6`), `segment_samples = 176400`(4.0초), `threads = 4`, `GGML_VK_MAX_NODES_PER_SUBMIT=20`, OpenCL은 앱의 기존 커널 캐시(`code_cache/opencl-kernels`) 복사 후 캐시 히트 조건으로 실행.
- **입력 오디오**: 결정론적 44.1 kHz 스테레오 복합 신호(킥·베이스·스테레오 코드·보컬 FM 포만트·하이햇).
- **측정 구성**:
  1. **Vulkan ABBA (수정 전 → 후 → 후 → 전)**: 각 2구간, 실행 간 15초 휴식. Run 1·2 출력을 덤프해 6스템 전수 4,233,600 float32 샘플 비교.
  2. **OpenCL (수정 전 vs 후)**: 각 2구간 + 출력 덤프 4,233,600샘플 전수 비교.
  3. **CPU 4스레드 (수정 전 vs 후)**: 각 1구간 + 출력 덤프 2,116,800샘플 전수 비교.
  4. **Vulkan `GGML_VK_PERF_LOGGER=1` (수정 전 vs 후)**: 동일 35.2℃ 조건 1구간 커널별 시간 및 GFLOPS/s 분해 계측.

---

## 4. 결과물(출력) 일치성 검증 — **3백엔드 전수 0-bit 동일**

기기 내 `compare_bsr`로 수정 전후 원시 float32 출력 및 PCM16 변환 결과를 6스템(`bass`, `drums`, `other`, `vocals`, `guitar`, `piano`) 전수 비교했다.

| 백엔드 | 비교 분량 (총 float32 샘플) | float32 비트 일치 | `max_abs` | SNR (dB) | 상관계수 `r` | PCM16 `max_lsb` / `mean_lsb` | `non_finite` |
|---|---:|---|---:|---:|---:|---:|---:|
| **Vulkan (`max_nodes=20`)** | 2구간 (4,233,600) | **True (0 byte)** | `0.000e+00` | `∞` | `1.0000000000` | `0 / 0.00000` | `0` |
| **OpenCL (캐시 히트)** | 2구간 (4,233,600) | **True (0 byte)** | `0.000e+00` | `∞` | `1.0000000000` | `0 / 0.00000` | `0` |
| **CPU (4T)** | 1구간 (2,116,800) | **True (0 byte)** | `0.000e+00` | `∞` | `1.0000000000` | `0 / 0.00000` | `0` |

---

## 5. 성능 실측 결과 (`SM-S931N`)

### 5.1 Vulkan ABBA 실측 (`GGML_VK_MAX_NODES_PER_SUBMIT=20`, 2구간)

| 순서 · 변형 | 시작 배터리 온도 | `INIT` (ms) | **Chunk 1** (ms) | **Chunk 2** (ms) | 2구간 합계 (ms) | `cpu_sec` (초) | 피크 `VmHWM` (MiB) | 비고 |
|---|---:|---:|---:|---:|---:|---:|---:|---|
| 1. `before` (dump) | 27.1℃ | 308.59 | **13,549.72** | **12,535.31** | **26,085.03** | 2.274 | 576.85 | 비쓰로틀 정상 클럭 |
| 2. **`after` (dump)** | 29.2℃ | 262.31 | **12,184.57** | **11,202.83** | **23,387.40** | 2.237 | 577.59 | 비쓰로틀 정상 클럭 (**−10.34%**) |
| 3. **`after`** | 30.4℃ | 237.80 | **12,172.79** | 17,133.79 *(쓰로틀)* | 29,306.58 | 2.488 | 577.37 | Chunk 2 발열 쓰로틀링 진입 |
| 4. `before` | 34.3℃ | 278.15 | **13,180.52** | 14,100.78 *(쓰로틀)* | 27,281.30 | 2.663 | 576.41 | Chunk 2 부분 쓰로틀링 |

- **비쓰로틀 Chunk 1 (4회 ABBA 평균)**: `13,365.12 ms → 12,178.68 ms` (**−1,186.44 ms, −8.88%**), TDR 무발생.
- **비쓰로틀 Chunk 2 (Run 1 vs Run 2)**: `12,535.31 ms → 11,202.83 ms` (**−1,332.48 ms, −10.63%**).
- **비쓰로틀 2구간 합계 (Run 1 vs Run 2)**: `26,085.03 ms → 23,387.40 ms` (**−2,697.63 ms, 청크당 −1,348.8 ms, −10.34%**).
- **3분 곡(60구간) 환산**: 비쓰로틀 기준 **약 1분 11초~1분 21초 단축** (35.2℃ 고온 기준 약 56초~1분 단축).
- **피크 RAM (`VmHWM`)**: `576.41~576.85 MiB → 577.37~577.59 MiB` (**+0.7~0.9 MiB**, 변동 없음).

### 5.2 Vulkan 커널별 분해 (`GGML_VK_PERF_LOGGER=1`, 동일 35.2℃, 1구간)

| 지표 | `before` | `after` | 변화 |
|---|---:|---:|---:|
| `CONT` 호출 수 / 누적 시간 | `397회` / `20.7 ms` | `469회 (+72)` / `1,165.6 ms` | `Q/K/V` 6×12층 연속화 비용 |
| **`FLASH_ATTN_EXT` Time** (`q(64,345,8,62)`, 12회) | `2,943.1 ms` (`61.6 GFLOPS/s`) | **`1,636.0 ms` (`110.9 GFLOPS/s`)** | **1.80× 단축 (−1,307.2 ms)** |
| **`FLASH_ATTN_EXT` Freq** (`q(64,62,8,345)`, 12회) | `904.6 ms` (`36.0 GFLOPS/s`) | **`448.4 ms` (`72.7 GFLOPS/s`)** | **2.02× 단축 (−456.1 ms)** |
| **`FLASH_ATTN_EXT` 합계 (24회)** | `3,847.7 ms` | **`2,084.4 ms`** | **1.85× 단축 (−1,763.3 ms)** |
| **GPU `Total time` (`CONT` 포함)** | `12,931.5 ms` | **`11,944.1 ms`** | **−987.4 ms (−7.64%)** |
| **Chunk 1 실제 벽시계** | `13,437.82 ms` | **`12,498.92 ms`** | **−938.90 ms (−6.99%)** |
| 피크 `VmHWM` | `569.82 MiB` | `568.57 MiB` | −1.25 MiB |

### 5.3 OpenCL · CPU 무회귀 검증

| 백엔드 | 변형 (시작 온도) | Chunk 1 (ms) | Chunk 2 (ms) | 합계 (ms) | 피크 `VmHWM` (MiB) | 출력 비교 |
|---|---|---:|---:|---:|---:|---|
| **OpenCL** | `before` (34.6℃) | 3,454.68 | 3,173.12 | 6,627.80 | 535.05 | 기준 |
| **OpenCL** | `after` (34.6℃) | 3,447.07 | 3,218.81 | 6,665.88 | 535.01 | **0 byte / 0 LSB** |
| **CPU (4T)** | `before` (34.5℃) | 14,491.97 | — | 14,491.97 | 627.26 | 기준 |
| **CPU (4T)** | `after` (34.5℃) | 16,966.73 *(연속 고온 클럭 저하)* | — | 16,966.73 | 627.85 | **0 byte / 0 LSB** |

*(OpenCL과 CPU는 `cont_fa_inputs == false`로 컴파일·런타임 그래프가 수정 전과 완전히 동일하다. CPU 2회차 시간 증가는 연속 부하 직후의 고온 클럭 변동이며 그래프·메모리·출력 변화는 0이다.)*

---

## 6. 빌드·테스트 검증

- `./gradlew :app:testDebugUnitTest :app:assembleDebug` 통과 (`buildCMakeRelease[arm64-v8a]` 포함).
- 기기 임시 디렉터리(`/data/local/tmp/bench_issue28`) 정리 완료.

---

## 7. 최종 판정

**채택 확정.**

- 1개 파일 12줄 순증의 단순한 변경으로 **Vulkan BS-Roformer 출력 0-bit 완전 동일**, **피크 RAM 변화 없음**, **첫 구간 TDR 무발생**을 유지하면서 **비쓰로틀 청크당 −1.19~1.35초 (−8.9~10.6%)**, **FA 커널 1.85× 단축**을 실기기에서 재현·확인했다.
- OpenCL·CPU 경로는 그래프 변경 없이 0-bit 무회귀가 확인됐다.

---

## 8. 함께 반영한 이슈 #28 ② — `AudioDecode.kt` `LinearResampler` 박싱 제거

- **대상**: `app/src/main/java/com/bandmr/app/separation/AudioDecode.kt`, `app/src/test/java/com/bandmr/app/separation/AudioDecodeSinkTest.kt`
- **변경**: `sampleAt(): Pair<Float, Float>`를 원시 `Float` 반환 헬퍼(`sampleL`/`sampleR`)로 분리하고, `private inline fun processLoop` / `flushLoop`로 공통 루프를 묶어 프로덕션 경로(`decodeTo44kStereo`, `emitStereo44k`)가 `ShortSink` 직결 메서드(`processTo`, `flushTo`)를 호출하도록 변경. 기존 공개 API(`process`, `flush`) 시그니처 유지.
- **검증**:
  - `javap -c -p AudioDecode$LinearResampler.class` 확인: `processTo`·`flushTo` 내 `Pair`·`Float.valueOf`·`Function2.invoke`·`new` 할당 **0건** (기존 출력 프레임당 힙 객체 8개 → 0개).
  - 독립 서브에이전트 교차 검증 **PASS** (FP64/FP32 연산 순서·경계 조건 `n=0/1/≥2`·`flush` 꼬리·공개 API 호환성 확인).
  - `AudioDecodeSinkTest`에 `processTo`/`flushTo` vs `process`/`flush` 3개 샘플레이트(44.1k/48k/22.05k) 0-bit 동일성 테스트 추가, `./gradlew :app:testDebugUnitTest :app:assembleDebug` 통과.
