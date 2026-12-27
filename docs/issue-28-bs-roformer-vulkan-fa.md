# 이슈 #28 추론·디코딩 최적화 검증 기록 (BS-Roformer Vulkan FA · AudioDecode LinearResampler)

- **관련 이슈**: [#28 v0.1.35 이후 남은 고효율 최적화 2건 (BS-Roformer Vulkan FA 연속화 · AudioDecode 박싱 제거)](https://github.com/hyuunnn/band-mr/issues/28)
- **선행 기록**: [`docs/issue-22-inference-optimization.md`](issue-22-inference-optimization.md) · [`docs/onnx-gguf-runtime-benchmark.md`](onnx-gguf-runtime-benchmark.md)
- **기준 커밋**: `94bcf5f` (`main`, `v0.1.35` 최적화 반영 상태) · **브랜치**: `perf/issue-28` → PR #29 (`3b9924c`) 반영 완료 (`v0.1.36`)
- **핀 고정 `ggml` 커밋**: `4b326040f9303c302abf1ab9703261be2286b167`
- **실기기 검증 환경**: 갤럭시 S25 (`SM-S931N`, Android 17, `CP2A.260605.016.S931NKSSEDZL2`, `SM8750` Snapdragon 8 Elite / Adreno 830)
- **검증 일시**: 2026-12-26

---

## 1. 전체 현황 요약

| 항목 | 수정 범위 | 출력 일치성 | `SM-S931N` 실기기 전후 실측 요약 | 판정 |
|---|---|---|---|---|
| **① BS-Roformer Vulkan 전용 FA `Q/K/V` 연속화** | `app/src/main/cpp/bs_roformer/src/model.cpp` (`+15 / -3`줄), `AGENTS.md` (`+1`줄) | **3백엔드 전수 0-bit 동일** (`0 byte`, `0 LSB`, `SNR = ∞`) | Vulkan FA 커널 **1.85× 단축**, 비쓰로틀 청크 **−1.19~1.35초 (−8.9~10.6%)** (35.2℃ 고온 −7.0%), `VmHWM` ±1 MiB, 첫 구간 TDR 0건, OpenCL·CPU 무회귀 | **반영 완료 (`v0.1.36`)** |
| **② `AudioDecode` `LinearResampler` 박싱 제거** | `AudioDecode.kt` (`+65 / -30`줄), `AudioDecodeSinkTest.kt` (`+44 / -4`줄) | **전 레이트 0-bit 동일** (2,116만 8,000 short 전수 일치) | 4분 스테레오 ART 실측: **48k→44.1k `988.7 → 285.8 ms` (3.46×)** · 힙 할당 **`1,295.4 → 0.38 MiB` (−99.97%)** · GC `62~66회 → 0~1회`; **44.1k→44.1k `817.5 → 105.9 ms` (7.72×)** · 힙 할당 **`1,276~1,315 → 0.03~0.06 MiB` (−99.99%)** | **반영 완료 (`v0.1.36`)** |

---

## 2. 항목 ① — BS-Roformer Vulkan 전용 FA 입력(`Q/K/V`) 연속화

### 2.1 원인 및 수정

`BSRoformer::BuildTransformersGraph`에서 Time/Freq Attention의 `ggml_flash_attn_ext` 입력인 `Q_rope`, `K_rope`, `V`가 `ggml_permute` / `ggml_view_4d`만 거친 비연속 스트라이드 뷰(`nb[1] = 4096 / 2048`) 상태로 넘어가 Vulkan Adreno 메모리 접근 효율이 크게 떨어지고 있었다.

- `const bool cont_fa_inputs = (backend_kind_ == kGgufBackendVulkan);` 로 **Vulkan 전용 분기**를 추가해 Time/Freq 각 레이어(12층)의 `Q_rope`, `K_rope`, `V`를 `ggml_cont`로 연속화했다(`+72`개 `CONT` 노드: `397 → 469`).
- `CanSplitQkvWeight == false` 폴백 경로는 기존부터 `V = ggml_cont(ctx, V_view)` / `fV = ggml_cont(ctx, fV_view)`를 수행하므로 `if (CanSplitQkvWeight(...))` 내부에서만 `V`/`fV`를 연속화해 이중 `ggml_cont`를 방지했다.
- `OpenCL`과 `CPU` 백엔드는 `cont_fa_inputs == false`로 기존 그래프와 완전히 동일하다.

### 2.2 실기기 검증 방법 (`SM-S931N`)

- **바이너리**: 앱(`com.bandmr.app`)과 동일한 NDK Release 플래그(`-O3 -DNDEBUG -std=gnu++17`, 선택 ARM ISA 플래그 없음) 및 `.cxx/Release/4u5611j6/arm64-v8a` 정적 `ggml` 라이브러리(`libgguf_backend.a`, `libggml*.a`, `libbandmr_opencl.a`, `-Wl,--wrap=exit`, `libc++_shared.so`)로 수정 전(`bench_bsr_before`)·후(`bench_bsr_after`) 독립 `arm64-v8a` 실행 파일을 각각 빌드.
- **모델 및 환경**: 배포 `model-v4` `model-bs-roformer-6s.gguf` (`n_fft=2048, hop_length=512, num_bands=62, dim=256, depth=12, num_stems=6`), `segment_samples = 176400`(4.0초), `threads = 4`, `GGML_VK_MAX_NODES_PER_SUBMIT=20`, OpenCL은 앱의 기존 커널 캐시(`code_cache/opencl-kernels`) 복사 후 캐시 히트 조건으로 실행.
- **입력 오디오**: 결정론적 44.1 kHz 스테레오 복합 신호(킥·베이스·스테레오 코드·보컬 FM 포만트·하이햇).

### 2.3 결과물(출력) 일치성 검증 — **3백엔드 전수 0-bit 동일**

기기 내 `compare_bsr`로 수정 전후 원시 float32 출력 및 PCM16 변환 결과를 6스템(`bass`, `drums`, `other`, `vocals`, `guitar`, `piano`) 전수 비교했다.

| 백엔드 | 비교 분량 (총 float32 샘플) | float32 비트 일치 | `max_abs` | SNR (dB) | 상관계수 `r` | PCM16 `max_lsb` / `mean_lsb` | `non_finite` |
|---|---:|---|---:|---:|---:|---:|---:|
| **Vulkan (`max_nodes=20`)** | 2구간 (4,233,600) | **True (0 byte)** | `0.000e+00` | `∞` | `1.0000000000` | `0 / 0.00000` | `0` |
| **OpenCL (캐시 히트)** | 2구간 (4,233,600) | **True (0 byte)** | `0.000e+00` | `∞` | `1.0000000000` | `0 / 0.00000` | `0` |
| **CPU (4T)** | 1구간 (2,116,800) | **True (0 byte)** | `0.000e+00` | `∞` | `1.0000000000` | `0 / 0.00000` | `0` |

### 2.4 Vulkan ABBA 실측 (`GGML_VK_MAX_NODES_PER_SUBMIT=20`, 2구간)

| 순서 · 변형 | 시작 배터리 온도 | `INIT` (ms) | **Chunk 1** (ms) | **Chunk 2** (ms) | 2구간 합계 (ms) | `cpu_sec` (초) | 피크 `VmHWM` (MiB) | 비고 |
|---|---:|---:|---:|---:|---:|---:|---:|---|
| 1. `before` (dump) | 27.1℃ | 308.59 | **13,549.72** | **12,535.31** | **26,085.03** | 2.274 | 576.85 | 비쓰로틀 정상 클럭 |
| 2. **`after` (dump)** | 29.2℃ | 262.31 | **12,184.57** | **11,202.83** | **23,387.40** | 2.237 | 577.59 | 비쓰로틀 정상 클럭 (**−10.34%**) |
| 3. **`after`** | 30.4℃ | 237.80 | **12,172.79** | 17,133.79 *(쓰로틀)* | 29,306.58 | 2.488 | 577.37 | Chunk 2 발열 쓰로틀링 진입 |
| 4. `before` | 34.3℃ | 278.15 | **13,180.52** | 14,100.78 *(쓰로틀)* | 27,281.30 | 2.663 | 576.41 | Chunk 2 부분 쓰로틀링 |

- **비쓰로틀 Chunk 1 (4회 ABBA 평균)**: `13,365.12 ms → 12,178.68 ms` (**−1,186.44 ms, −8.88%**), TDR 무발생.
- **비쓰로틀 Chunk 2 (Run 1 vs Run 2)**: `12,535.31 ms → 11,202.83 ms` (**−1,332.48 ms, −10.63%**).
- **비쓰로틀 2구간 합계 (Run 1 vs Run 2)**: `26,085.03 ms → 23,387.40 ms` (**−2,697.63 ms, 청크당 −1,348.82 ms, −10.34%**).
- **3분 곡(60구간) 환산**: 비쓰로틀 기준 **약 1분 11초~1분 21초 단축** (35.2℃ 고온 기준 약 56초~1분 단축).
- **피크 RAM (`VmHWM`)**: `576.41~576.85 MiB → 577.37~577.59 MiB` (**+0.7~0.9 MiB**, 변동 없음).

### 2.5 Vulkan 커널별 분해 (`GGML_VK_PERF_LOGGER=1`, 동일 35.2℃, 1구간)

| 지표 | `before` | `after` | 변화 |
|---|---:|---:|---:|
| `CONT` 호출 수 / 누적 시간 | `397회` / `20.65 ms` | `469회 (+72)` / `1,165.60 ms` | `Q/K/V` 6×12층 연속화 비용 |
| **`FLASH_ATTN_EXT` Time** (`q(64,345,8,62)`, 12회) | `2,943.13 ms` (`61.62 GFLOPS/s`) | **`1,635.96 ms` (`110.86 GFLOPS/s`)** | **1.80× 단축 (−1,307.17 ms)** |
| **`FLASH_ATTN_EXT` Freq** (`q(64,62,8,345)`, 12회) | `904.57 ms` (`36.03 GFLOPS/s`) | **`448.43 ms` (`72.68 GFLOPS/s`)** | **2.02× 단축 (−456.14 ms)** |
| **`FLASH_ATTN_EXT` 합계 (24회)** | `3,847.70 ms` | **`2,084.39 ms`** | **1.85× 단축 (−1,763.31 ms)** |
| **GPU `Total time` (`CONT` 포함)** | `12,931.50 ms` | **`11,944.10 ms`** | **−987.40 ms (−7.64%)** |
| **Chunk 1 실제 벽시계** | `13,437.82 ms` | **`12,498.92 ms`** | **−938.90 ms (−6.99%)** |
| 피크 `VmHWM` | `569.82 MiB` | `568.57 MiB` | −1.25 MiB |

### 2.6 OpenCL · CPU 무회귀 검증

| 백엔드 | 변형 (시작 온도) | Chunk 1 (ms) | Chunk 2 (ms) | 합계 (ms) | 피크 `VmHWM` (MiB) | 출력 비교 |
|---|---|---:|---:|---:|---:|---|
| **OpenCL** | `before` (34.6℃) | 3,454.68 | 3,173.12 | 6,627.80 | 535.05 | 기준 |
| **OpenCL** | `after` (34.6℃) | 3,447.07 | 3,218.81 | 6,665.88 | 535.01 | **0 byte / 0 LSB** |
| **CPU (4T)** | `before` (34.5℃) | 14,491.97 | — | 14,491.97 | 627.26 | 기준 |
| **CPU (4T)** | `after` (34.5℃) | 16,966.73 *(연속 고온 클럭 저하)* | — | 16,966.73 | 627.85 | **0 byte / 0 LSB** |

*(OpenCL과 CPU는 `cont_fa_inputs == false`로 컴파일·런타임 그래프가 수정 전과 완전히 동일하다. CPU 2회차 시간 증가는 연속 부하 직후의 고온 클럭 변동이며 그래프·메모리·출력 변화는 0이다.)*

### 2.7 추가 분리 검증 — Time vs Freq · Q vs K/V 부분 연속화 (실측 기각)

2.5절에서 추가 `CONT` 72회 비용(`+1,145 ms`) 대비 Freq FA 단축폭(`−456 ms`)이 작아 보인 점을 확인하기 위해, 동일 `SM-S931N` 환경(`GGML_VK_MAX_NODES_PER_SUBMIT=20`, 1구간, 전 조합 출력 `diff_bytes = 0` · `non_finite = 0`)에서 Time/Freq 및 `Q`/`K`/`V` 부분 연속화 조합을 분리 측정했다.

#### A. 커널별 분해 (`GGML_VK_PERF_LOGGER=1`, 27.6~28.8℃)

| 조합 | 추가 `CONT` | `CONT` 누적 (ms) | `FA Time` (ms) | `FA Freq` (ms) | `CONT + FA` (ms) | GPU `Total` (ms) | 벽시계 (ms) |
|---|---:|---:|---:|---:|---:|---:|---:|
| `none` (연속화 없음) | `0` | `20.75` | `3,191.58` | `1,040.44` | `4,252.77` | `13,063.2` | `13,596.42` |
| **`all` (현재 코드: Time+Freq Q/K/V)** | `+72` | `1,108.91` (`+1,088.16`) | **`1,469.48`** (`−1,722.10`) | **`427.80`** (`−612.64`) | **`3,006.19`** (`−1,246.58`) | **`11,628.0`** | **`12,120.48`** |
| `time_qkv` (Time Q/K/V만) | `+36` | `663.41` (`+642.66`) | `1,588.93` | `988.46` | `3,240.80` (`−1,011.97`) | `11,706.0` | `12,173.02` |
| `freq_qkv` (Freq Q/K/V만) | `+36` | `531.92` (`+511.17`) | `2,959.83` | `454.91` (`−585.53`) | `3,946.66` (`−306.11`) | `13,340.1` *(승온)* | `13,812.52` *(승온)* |

#### B. 비프로파일링 비쓰로틀 벽시계 비교 (`PERF_LOGGER` 끔, 냉각 후 1회차)

| 조합 | 추가 `CONT` | 1구간 벽시계 (ms) | 시작 온도 | `all` 대비 | 출력 비교 |
|---|---:|---:|---:|---:|---|
| **`all` (현재 코드: Time+Freq Q/K/V)** | `+72` | **11,971.59** | 30.3℃ | 기준 | `0 byte` |
| `both_kv` (Time+Freq K/V만, Q 제외) | `+48` | **11,959.74** *(연속 2회차 `12,023.17`)* | 32.7℃ *(30.3℃)* | `−11.85 ~ +51.58 ms` (동률) | `0 byte` |
| `time_qkv` (Time Q/K/V만, Freq 제외) | `+36` | **12,030.96** | 32.9℃ | `+59.37 ms` (소폭 느림) | `0 byte` |

- **Freq 제외(`time_qkv`) 기각**: Freq `CONT` 비용(`+511.17 ms`)보다 Freq FA 단축폭(`−585.53 ~ −612.64 ms`)이 더 커서 Freq 쪽도 순이득이며, 제외 시 벽시계가 **+52.5 ~ +59.4 ms 느려진다**.
- **`Q` 제외(`both_kv`) 기각**: `CONT` 24회 절감에도 벽시계가 `all`과 오차 범위 내 동률(`−11.85 ~ +51.58 ms`)이므로 현재 전량 연속화(`all`)를 그대로 유지한다.

---

## 3. 항목 ② — `AudioDecode.kt` `LinearResampler` 박싱 제거

### 3.1 원인 및 수정

기존 `LinearResampler`는 출력 1프레임마다 `sampleAt()`의 `Pair<Float, Float>` 2개(내부 박싱 `Float` 4개) + non-inline `sink: (Float, Float) -> Unit` 호출의 박싱 `Float` 2개 = **출력 프레임당 힙 객체 8개**(4분 곡 1,058만 출력 프레임 기준 **약 8,470만 개, ~1.3 GiB**)를 할당하고 있었다.

- `sampleAt(): Pair<Float, Float>`를 원시 `Float` 반환 헬퍼(`sampleL`, `sampleR`)로 분리했다.
- `private inline fun processLoop` / `flushLoop`로 공통 보간 루프를 묶고, 프로덕션 경로(`decodeTo44kStereo`, `emitStereo44k`)가 `ShortSink` 직결 메서드(`processTo`, `flushTo`)를 호출하도록 변경했다.
- 기존 공개 API(`process(..., sink)`, `flush(sink)`) 시그니처는 그대로 유지했다(공개 API도 `Pair` 2개 + 박싱 `Float` 4개 제거).
- `javap -c -p AudioDecode$LinearResampler.class` 확인 결과 `processTo`·`flushTo`의 출력 프레임당 `Pair`·`Float.valueOf`·`Function2.invoke`·`new` 할당이 **8개 → 0개**로 완전히 제거됐다.

### 3.2 `SM-S931N` ART 실기기 전후 실측 (4분 스테레오, ABBA-AB)

`main`(`94bcf5f`)의 기존 `LinearResampler`와 `perf/issue-28`의 실제 컴파일된 `AudioDecode.LinearResampler`(`processTo`/`flushTo` + `ShortSink`)를 `d8`로 DEX 패키징해 `SM-S931N` ART(`app_process64`)에서 직접 비교했다(블록 크기 `2,048`프레임, 10초 JIT 워밍업 후 4분 곡 ABBA-AB 각 3회, `android.os.Debug.getRuntimeStat` 계측).

#### A. 48 kHz → 44.1 kHz (4분, 11,520,000 입력 → 10,584,000 출력 프레임 · 유튜브 Opus 경로)

| 변형 | 3회 개별 시간 (ms) | **평균 시간 (ms)** | **힙 할당량 (MiB)** | **GC 횟수 / GC 시간** | 출력 2,116만 8,000 short 일치 |
|---|---|---:|---:|---:|---|
| **`before` (`main`)** | 1,013.51 / 977.46 / 975.22 | **988.73** | **1,295.38 ~ 1,295.50** | **62~66회 / 566~577 ms** | 기준 |
| **`after` (`perf/issue-28`)** | 285.32 / 283.03 / 289.00 | **285.78** | **0.38** *(−99.97%)* | **0~1회 / 0~6 ms** | **100% 0-bit 동일** |
| **개선 폭** | — | **3.46× 단축 (−702.94 ms, −71.1%)** | **−1,295.1 MiB (3,400×↓)** | **GC 사실상 0** | 무손실 |

*(다운샘플링 잔여 `0.38 MiB`는 프레임당 할당이 아니라 기존 `aaL.forEach`/`aaR.forEach`가 5,625개 블록마다 생성하는 `ArrayList$Itr` 소형 이터레이터 비용이다.)*

#### B. 44.1 kHz → 44.1 kHz (4분, 10,584,000 입력 → 10,584,000 출력 프레임 · 로컬 음원 경로)

| 변형 | 3회 개별 시간 (ms) | **평균 시간 (ms)** | **힙 할당량 (MiB)** | **GC 횟수 / GC 시간** | 출력 2,116만 8,000 short 일치 |
|---|---|---:|---:|---:|---|
| **`before` (`main`)** | 808.11 / 821.81 / 822.66 | **817.53** | **1,276.06 ~ 1,315.00** | **70~72회 / 562~598 ms** | 기준 |
| **`after` (`perf/issue-28`)** | 104.58 / 105.19 / 107.85 | **105.87** | **0.03 ~ 0.06** *(첫 런 JIT 18.84 제외, −99.99%)* | **0~1회 / 0~8 ms** | **100% 0-bit 동일** |
| **개선 폭** | — | **7.72× 단축 (−711.66 ms, −87.0%)** | **−1,290 MiB+** | **GC 사실상 0** | 무손실 |

---

## 4. 독립 서브에이전트 교차 검증 결과

1. **항목 ① 개별 검증 (`model.cpp` · `ggml 4b326040` 소스 대조) — PASS**:
   - `ggml_cont` → Vulkan `pipeline_cpy_32` 무손실 32비트 복사, `DIM_HEAD = 64` 16바이트 정렬·`fa_aligned`·타일링·누적 순서 유지, `GGML_OP_CONT` 비-인플레이스 + `ggml_gallocr` 수명·`overlaps_unsynced` 배리어 안전, `CanSplitQkvWeight == false` 이중 `cont` 없음, `OpenCL`/`CPU` 0노드 변경 확인.
2. **항목 ② 개별 검증 (`AudioDecode.kt` · `AudioDecodeSinkTest.kt` · `javap` 바이트코드) — PASS**:
   - FP64/FP32 연산 순서·경계 조건(`n=0/1/≥2`, `hist1`/`hist2`, `flush` 꼬리, `reset()`) 완전 동치, 공개 API 호환, `processTo`/`flushTo` 프레임당 힙 할당 0건 확인.
3. **전체 브랜치(`main..perf/issue-28`) 최종 감사 — 프로덕션 코드·`AGENTS.md` PASS**:
   - 불필요한 수정·오버엔지니어링 없음 확인.
   - 문서 보완 지적(항목 ② 전후 실측 누락, 요약·판정 범위 정합성, 2.5절 반올림 표기, `model.cpp` 주석 기호 정리) 전량 반영 완료.

---

## 5. 빌드·테스트 및 실기기 앱 기동 검증

- `./gradlew :app:testDebugUnitTest :app:assembleDebug` 통과 (`buildCMakeRelease[arm64-v8a]`, `testDemucsStftNative`, `AudioDecodeSinkTest`, `LinearResamplerTest` 포함).
- `perf/issue-28` 빌드 `app-debug.apk`를 `SM-S931N`에 업데이트 설치(`adb install -r`) 후 콜드 스타트(`am start -W`, `TotalTime: 459 ms`) 및 `logcat` 확인 — 크래시·예외·오류 0건.
- 기기 임시 측정 디렉터리(`/data/local/tmp/bench_issue28`, `/data/local/tmp/bench_resampler`) 정리 완료.

---

## 6. 최종 판정

**2건 모두 채택 확정 · `v0.1.36` (PR #29) 반영 완료.**

- **① BS-Roformer Vulkan FA `Q/K/V` 연속화**: 1개 파일 `+15/-3`줄로 3백엔드 출력 **0-bit 동일**, 피크 RAM 변화 없음, 첫 구간 TDR 0건을 유지하면서 Vulkan FA 커널 **1.85×**, 전체 비쓰로틀 청크 **−8.9~10.6%** 단축.
- **② `AudioDecode` `LinearResampler` 박싱 제거**: 출력 프레임당 힙 객체 8개 → 0개로 줄여 `SM-S931N` ART 4분 곡 기준 **3.46×(48k→44.1k) ~ 7.72×(44.1k→44.1k)** 단축, 힙 할당 **~1.3 GiB → <0.4 MiB(−99.97% 이상)** 감소, 출력 **0-bit 동일**.
- 두 항목 모두 오버엔지니어링 없이 실기기 전후 수치와 교차 검증으로 명확히 입증됐다.
