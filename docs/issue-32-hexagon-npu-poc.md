# 이슈 #32 Qualcomm Hexagon NPU(`ggml-hexagon`) PoC 및 실기기 검증 기록

- **관련 이슈**: [#32 Qualcomm Hexagon NPU(ggml-hexagon) 추론 백엔드 PoC 및 실기기 검증](https://github.com/hyuunnn/band-mr/issues/32)
- **선행 기록**: [`docs/issue-28-bs-roformer-vulkan-fa.md`](issue-28-bs-roformer-vulkan-fa.md) · [`docs/onnx-gguf-runtime-benchmark.md`](onnx-gguf-runtime-benchmark.md)
- **브랜치**: `poc/issue-32-hexagon`
- **핀 고정 `ggml` 커밋**: `4b326040f9303c302abf1ab9703261be2286b167`
- **빌드 툴체인**: `ghcr.io/snapdragon-toolchain/arm64-android:v0.8` (Android NDK r29 · Hexagon SDK 6.7.0.0 · Hexagon Tools `21.0.04` / `toolv21_v79`, GitHub Actions `ubuntu-latest`)
- **실기기 검증 환경**: 갤럭시 S25 (`SM-S931N`, Android 17, `SM8750` Snapdragon 8 Elite / Hexagon v79, `HTP0`: 8 threads · 6 HVX · 1 HMX · 8 MB VTCM)
- **모델**: 배포 `model-v4` `model-bs-roformer-6s.gguf` (FP16, 334 MiB, `n_fft=2048, hop_length=512, num_bands=62, dim=256, depth=12, num_stems=6`, `segment_samples=176400`)
- **검증 일시**: 2026-12-27

---

## 1. 최종 판정: **기술적 Go (4단계 정식 배포 전 Decision Gate 0 — Qualcomm SDK EULA 재배포 조건 최종 확인 필요)**

`SM-S931N`(Hexagon v79) 실측 결과, `ggml-hexagon`은 기존 배포 FP16 GGUF 모델 그대로 **100% HTP 오프로드(CPU 폴백 0건)**로 동작하며 OpenCL의 3대 구조적 결함(첫 실행 25~35초 커널 컴파일, 종료 후 ~436 MiB GPU 메모리 영구 잔류, 60구간 후반 발열 쓰로틀링)을 모두 해소하면서 **3분 곡(60구간) 기준 OpenCL 대비 2.39× 빠른 속도**를 기록했다.

| 항목 | 기존 **ggml OpenCL** | **Hexagon v79** (`SPLIT_QKV=1`, `OPLOWER=1`) | **Hexagon v79** (`SPLIT_QKV=1`, `OPLOWER=0`, **권장**) |
|---|---:|---:|---:|
| **HTP 오프로드** | GPU | **6,184 / 6,184 (100.00%)** | **6,184 / 6,184 (100.00%)** |
| **초기화 / 첫 실행 대기** | 첫 실행 **25.7~34.9초** (커널 컴파일) | **0.15초** (컴파일 0) | **0.14초** (컴파일 0) |
| **단기 구간 속도 (Chunk 2)** | ~3.3초 | **2.22초** (1.49×) | **2.58~2.68초** (1.23~1.28×) |
| **3분 곡 (60구간) 총시간** | **326.15초 (5분 26초)** | **136.59초 (2분 16.6초 · 2.39×)** | *(추정 ~155~165초 · ~2×)* |
| **60구간 후반 쓰로틀링** | `3.3초 → 5.7~8.5초` | **`2.20초 → 2.33초` (무쓰로틀)** | — |
| **60구간 배터리 온도** | 고온 발열 | **30.9℃ → 34.6℃ (+3.7℃)** | — |
| **종료 후 메모리 잔류** | **~436 MiB 영구 잔류** | **~16 MiB 고정 잔류** (5회 반복 누수 0) | `VmRSS 77.3 → 21.1 MiB` |
| **합성 입력 SNR (CPU 대비)** | 69~102 dB | 61.05 dB (`mean_lsb=1.17`) | **69.84 dB** (`mean_lsb=0.38`) |
| **실제 곡 2곡 SNR (CPU 대비)** | — | 46.29~47.61 dB (`drums 27.7 dB`) | **52.62~55.16 dB** (**전 스템 46~59 dB**) |
| **앱 `untrusted_app` (`debuggable=false`)** | — | **`filesDir` 로딩·HTP 연산 성공 (67 ms)** | 동일 |

---

## 2. 그래프 호환성 및 A/B 실험 결과

### 2.1 그래프 구성 및 100% HTP 오프로드 확인
- `K`/`V`를 `ggml_cast(ctx, ..., GGML_TYPE_F16)`로 변환(이중 `ggml_cont` 없이 `HTP_COPY_KERNEL_SAMESHAPE_CONVERT` 단일 패스)하자, 62밴드 `BandSplit`, 12층 Time/Freq Transformer(`ROPE`, 4D `FLASH_ATTN_EXT`, `RMS_NORM`, `GELU_ERF`, `SIGMOID`), 372개 `MaskEstimator` MLP(`TANH`, GLU, 균형 `CONCAT`)까지 **전체 6,184 / 6,184 노드(100.00%)가 HTP0에 단일 `ggml_gallocr`로 올라갔다** (`ggml_backend_sched` CPU 폴백 불필요).

### 2.2 그래프 옵션 A/B (`SM-S931N`, 합성 입력 2구간, `OPLOWER=1` 기준)

| 설정 | 노드 수 | `INIT` (ms) | Chunk 1 (ms) | Chunk 2 (ms) | 2구간 평균 (ms) | 비고 |
|---|---:|---:|---:|---:|---:|---|
| `SPLIT_QKV=0` (단일 QKV) | 6,112 | 178.13 | 2,580.50 | 2,328.93 | 2,454.71 | 기준 |
| **`SPLIT_QKV=1` (기존 코드 유지)** | 6,184 | 200.84 | **2,503.32** | **2,223.67** | **2,363.49** | **최고속 (−105 ms/구간)** |
| `SPLIT_QKV=0`, `CONT_Q=1` | 6,136 | 152.95 | 2,641.82 | 2,346.61 | 2,494.21 | +18 ms 느림 (기각) |
| `SPLIT_QKV=0`, `PREPACK_BANDS=0` | 6,110 | 144.18 | 2,602.29 | 2,373.27 | 2,487.78 | +44 ms 느림 (기각) |

- **사전 가설 수정**: `CanSplitQkvWeight`를 끄고 단일 `t_qkv_w`로 합치는 것보다 기존 `SPLIT_QKV=1`을 유지하는 편이 `qk_out`/`v_out` 메모리 스트라이드 축소 이점이 커서 **구간당 ~105 ms 더 빨랐다**.
- **`CONT_Q=0`, `PREPACK_BANDS=1` 유지**: `flash-attn-ops.c`가 `Q`의 permuted 스트라이드를 네이티브로 처리해 `Q` 연속화는 불필요하며, `MaskEstimator` `band_in` 사전 연속화(`prepack_bands=true`)는 유지하는 편이 유리하다.

---

## 3. 정확도 검증 (`GGML_HEXAGON_OPLOWER=1` vs `0`, CPU 4T FP32 기준선 대비)

### 3.1 결정론적 합성 입력 (2구간, 4,233,600 float32 샘플)

| 모드 | Chunk 2 (ms) | 전체 SNR (dB) | `r` | `max_abs` | `max_lsb` / `mean_lsb` | `non_finite` |
|---|---:|---:|---:|---:|---:|---:|
| `OPLOWER=1` (기본) | 2,328.93 | 61.05 | `0.9999997092` | `4.305e-03` | `141 / 1.1696` | `0` |
| **`OPLOWER=0` (`SPLIT_QKV=1`)** | **2,584.65** | **69.84** | **`0.9999999482`** | **`2.279e-03`** | **`75 / 0.3817`** | **`0`** |

### 3.2 실제 곡 2곡 후렴구 (각 2구간 = 8초, `SPLIT_QKV=1`)

| 곡 · 모드 | Chunk 2 (ms) | 전체 SNR | `mean_lsb` | `bass` | `drums` | `other` | `vocals` | `guitar` | `piano` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **밴드곡** · `OPLOWER=1` | 2,304.75 | 47.61 dB | 1.7235 | *(무음 구간)* | *(무음 구간)* | 31.24 dB | 48.39 dB | 44.82 dB | 50.04 dB |
| **밴드곡** · **`OPLOWER=0`** | **2,659.47** | **52.62 dB** | **0.8581** | *(무음 구간)* | *(무음 구간)* | **34.47 dB** | **56.11 dB** | **54.57 dB** | **55.10 dB** |
| **발라드곡** · `OPLOWER=1` | 2,360.39 | 46.29 dB | 3.3626 | 46.63 dB | 27.68 dB | 43.66 dB | 54.09 dB | 41.48 dB | 43.95 dB |
| **발라드곡** · **`OPLOWER=0`** | **2,681.17** | **55.16 dB** | **1.2538** | **56.26 dB** | **46.24 dB** | **52.44 dB** | **58.71 dB** | **51.32 dB** | **53.75 dB** |

*(밴드곡 00:45~00:53 구간의 `bass`/`drums`는 `max_abs=5.9e-7~1.9e-6`, `mean_lsb=0.0000~0.0005`의 무음 구간이다.)*

- **권장 기본값**: **`GGML_HEXAGON_OPLOWER=0`**. `OPLOWER=1`은 실제 곡에서 `drums 27.7 dB` / `mean_lsb 3.36`까지 오차가 커지지만, `OPLOWER=0`은 구간당 +0.35초만 추가하고 전 스템 46~59 dB (`r ≥ 0.99999`, `mean_lsb 0.86~1.25`) 정밀도를 확보한다.

---

## 4. 장기 발열(60구간) 및 세션 메모리 안정성

### 4.1 3분 곡(60구간) 연속 실측 (`SPLIT_QKV=1`, `OPLOWER=1`)
- **총 시간**: **`136.59초` (2분 16.6초)** — OpenCL `326.15초` 대비 **2.39× 단축 (−189.56초)**
- **구간별 추이**: Chunk 1 `2,500.24 ms` → Chunk 2~10 `2,197.9~2,245.7 ms` → Chunk 51~60 `2,254.2~2,359.9 ms` (평균 **`2,276.45 ms`**, `min=2,197.93 ms`, `max=2,500.24 ms`, **`non_finite = 0`**)
- **배터리 온도**: 시작 `30.9℃` → 종료 `34.6℃` (**+3.7℃**), USB 연결 중 배터리 잔량 `35% → 36%`
- **CPU 시간**: 60구간 전체 누적 **`15.49초`** (구간당 0.26초, STFT/iSTFT 처리)
- **메모리**: 피크 `VmHWM = 83.15 MiB`, 종료 후 `VmRSS 82.68 → 26.49 MiB`

### 4.2 엔진 반복 생성/해제 (`--repeat-init 5`)
- 초기 프로세스 `VmRSS = 4.01 MiB`
- 1~5회차 활성 `VmRSS`: `83.66 / 83.89 / 83.71 / 84.07 / 84.12 MiB` (`init`: 1회차 `146.25 ms` → 2~5회차 `90~121 ms`)
- 1~5회차 해제 후 `VmRSS`: `17.78 / 19.71 / 19.53 / 18.95 / 19.94 MiB` (**고정 세션 잔류 ~16 MiB, 반복 누수 0**)

---

## 5. Android 앱 프로세스(`untrusted_app`) SELinux / FastRPC 실증

`com.bandmr.hexsmoke` 초경량 APK(`extractNativeLibs=false`, `<uses-native-library android:name="libcdsprpc.so" android:required="false" />`)로 `SM-S931N` 실기기에서 검증:
- 앱 실행 시 `libggml-htp-v79.so`(1.8 MiB)를 `filesDir/htp/`로 복사하고 `GGML_HEXAGON_LIBHTP_DIR`로 지정해 `ggml_backend_hexagon` 초기화 + 1-op(`ggml_add`) HTP0 연산 실행.
- **`android:debuggable="true"`**: `OK:backend=HTP0 supported=1 alloc=1 status=0 out0=4.000 max_err=0.000000` (82 ms, SELinux `avc: denied` 0건)
- **`android:debuggable="false"` (실제 릴리스 앱 조건)**: `OK:backend=HTP0 supported=1 alloc=1 status=0 out0=4.000 max_err=0.000000` (67 ms, SELinux `avc: denied` 0건)

---

## 6. 4단계(앱 정식 통합) 착수 전 남은 결정 사항

1. **Decision Gate 0 (법적·라이선스 확인)**: `ghcr.io/snapdragon-toolchain/arm64-android`는 PoC 검증용 CI 이미지이며 Qualcomm 공식 EULA 동의를 대체하지 않는다. 정식 배포 전 Qualcomm Software Center에서 **Hexagon SDK 6.7.0.0 Community Edition EULA 원문**을 확인해 컴파일된 오브젝트 코드(`libggml-htp-v*.so`, `htp_iface_stub` 링크 JNI)의 제3자 배포 허용 여부와 필수 고지 문구를 확정해야 한다.
2. **macOS 로컬 개발 빌드 전략**: `src/ggml-hexagon/CMakeLists.txt`는 Linux x86_64/Windows Hexagon SDK를 요구하므로, 정식 통합 시 macOS 로컬 빌드에서는 `GGML_HEXAGON`을 조건부 비활성화(또는 CI 릴리스 APK 전용 빌드)로 설계해 로컬 개발 흐름이 막히지 않도록 해야 한다.
3. **칩별 런타임(`libggml-htp-v{73,75,79,81,85}.so`) 배포 방식**: `filesDir` 동적 로딩이 `untrusted_app` 릴리스 조건에서 동작함을 확인했으므로 GitHub Releases 다운로드+SHA-256 핀 방식이 기술적으로 가능(단, Google Play 배포 계획이 있다면 실행 코드 외부 다운로드 정책을 고려해 패키징 방식 별도 검토 필요).
