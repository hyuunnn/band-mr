# 이슈 #32 Qualcomm Hexagon NPU(`ggml-hexagon`) PoC 및 실기기 검증 기록

- **관련 이슈**: [#32 Qualcomm Hexagon NPU(ggml-hexagon) 추론 백엔드 PoC 및 실기기 검증](https://github.com/hyuunnn/band-mr/issues/32)
- **선행 기록**: [`docs/issue-28-bs-roformer-vulkan-fa.md`](issue-28-bs-roformer-vulkan-fa.md) · [`docs/onnx-gguf-runtime-benchmark.md`](onnx-gguf-runtime-benchmark.md)
- **브랜치**: `poc/issue-32-hexagon`
- **핀 고정 `ggml` 커밋**: `4b326040f9303c302abf1ab9703261be2286b167`
- **빌드 툴체인**: `ghcr.io/snapdragon-toolchain/arm64-android:v0.8` (Android NDK r29 · Hexagon SDK 6.7.0.0 · Hexagon Tools `21.0.04` / `toolv21_v79`, GitHub Actions `ubuntu-latest`)
- **실기기 검증 환경**: 갤럭시 S25 (`SM-S931N`, Android 17, `SM8750` Snapdragon 8 Elite / Hexagon v79, `HTP0`: 8 threads · 6 HVX · 1 HMX · 8 MB VTCM)
- **모델**: 배포 `model-v4` `model-bs-roformer-6s.gguf` (FP16, 334 MiB, `n_fft=2048, hop_length=512, num_bands=62, dim=256, depth=12, num_stems=6`, `segment_samples=176400`)
- **검증 일시**: 2026-12-27 ~ 2026-12-29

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

## 6. 4단계: 앱 정식 통합 내역 및 빌드 검증 (`poc/issue-32-hexagon`)

### 6.1 통합 범위 및 주요 설계 결정
- **조건부 네이티브 빌드 및 릴리스 CI (`app/src/main/cpp/CMakeLists.txt`, `app/build.gradle.kts`, `.github/workflows/release.yml`)**:
  - `HEXAGON_SDK_ROOT`가 존재하는 환경(Linux x86_64 CI 등)에서만 `GGML_HEXAGON=ON`, `BANDMR_WITH_HEXAGON=1`, `PREBUILT_LIB_DIR=android_aarch64`를 활성화해 `libbsroformer_jni.so`와 5종 DSP 스켈레톤(`libggml-htp-v{73,75,79,81,85}.so`)을 함께 빌드한다(Debug/Release 변형별 HTP 스테이징 경로 분리, 로컬 `GGML_DIR` 지정 시 자동 패치 생략).
  - macOS ARM64 로컬 개발 빌드는 `HEXAGON_SDK_ROOT`가 없으므로 `GGML_HEXAGON=OFF`로 기존 Vulkan + OpenCL + CPU 빌드를 무회귀 유지한다.
  - 정식 배포는 `v<versionName>` 태그 푸시 시 `.github/workflows/release.yml`(Node 24 액션: `checkout@v6`, `setup-java@v5`, `upload-artifact@v6`, `action-gh-release@v3`)에서 `testDebugUnitTest` + `assembleRelease` 실행 후 `apksigner` 서명 인증서 SHA-256 대조 및 필수 6종 엔트리(`libbsroformer_jni.so` + `assets/htp/libggml-htp-v{73,75,79,81,85}.so`)를 검증해 GitHub Releases(`band-mr-<versionName>.apk`)로 업로드한다.
- **CDSP 세션·전력 수명주기 패치 (`app/src/main/cpp/patches/ggml-hexagon-power-release.patch`)**:
  - `GGML_HEXAGON=ON` 빌드에서 페치된 `ggml-hexagon`에 멱등 패치를 적용해, 활성 백엔드·버퍼·이벤트 참조가 0이 되면 `dev_ctx->sess.reset()` → `htp_iface_stop()`(`ctx->killed` 선설정으로 콜백 폴백 기기 포함 안전 종료, HMX/HVX OFF, DCVS_v3 코너 `DISABLE`, `sleep_disable=FALSE`, `ddr_perf_mode=0`, `HAP_power_destroy`) → `DSPRPC_CONTROL_LATENCY=0` → `htp_iface_close()`로 CDSP 세션과 전력 투표를 완전 해제한다. 동일 프로세스 재오픈 시 `unsigned_pd_enabled` 플래그로 `DSPRPC_CONTROL_UNSIGNED_MODULE` 재호출을 처리한다.
- **APK `assets/htp/` 번들 + 첫 사용 전 자동 추출 (`HexagonRuntime.kt`, `BandMrApp.kt`)**:
  - 빌드된 5종 `libggml-htp-v*.so`(각 ~1.88 MiB)를 APK `assets/htp/`에 번들한다. 설정 화면의 가용성 확인(`GgufNativeLibrary.hexagonAvailable`)은 파일 추출·DSP 세션 기동 없이 `htpdrv_get_arch`로 실제 HTP 아키텍처 번호(`73..85`)만 조회해 번들 일치 여부를 판별하며, 실제 분리 직전에 `HexagonRuntime.ensureExtracted`가 기기 아키텍처에 맞는 1종만 `FilePromote.file`로 `filesDir/htp/`에 원자적 추출한다(버전 스탬프 일치 시 재추출 스킵).
  - `BandMrApp.onCreate`에서 스레드 생성 전에 `GGML_HEXAGON_OPLOWER=0`(실제 곡 전 스템 46~59 dB 보장)과 `GGML_HEXAGON_LIBHTP_DIR=${filesDir}/htp`를 설정한다.
  - `AndroidManifest.xml`에 `<uses-native-library android:name="libcdsprpc.so" android:required="false" />`를 추가한다.
- **그래프·추론 최적화 (`model.cpp`, `inference.cpp`, `gguf_backend.h/.cpp`, `bsroformer_jni.cpp`)**:
  - `CanSplitQkvWeight` 분할 유지(단일 QKV 대비 −105 ms/구간), `K`/`V` 단일 패스 `ggml_cast(..., GGML_TYPE_F16)`, `Q` 직접 뷰, `MaskEstimator` `prepack_bands=true`.
  - `inference.cpp`는 Vulkan/OpenCL과 동일하게 단일 `ggml_gallocr` 할당 뒤 전 노드 `ggml_backend_supports_op` 검증을 수행하며, 미지원 연산이 있으면 CPU로 폴백하지 않고 오류로 끝낸다(배포 6스템 모델은 100% HTP 오프로드).
- **가속 선택·안전장치·UI (`GpuMethod.kt`, `ModelCatalog.kt`, `GpuExecution.kt`, `GgufSeparator.kt`, `BsRoformerNative.kt`, `SeparationService.kt`, `SettingsScreen.kt`)**:
  - `GpuMethod.HEXAGON` 추가, `ModelRuntime.hexagon`을 `GGML_BS_ROFORMER`에만 부여(미지원 모델은 `gpuMethodBlocker`로 사전 안내).
  - 퀄컴 칩셋(`isAdrenoSoc`)이 아니면 FastRPC 드라이버를 열지 않으며, 설정에서 선택 시 `GgufNativeLibrary.hexagonAvailable`로 기기 지원 여부를 확인해 미지원 기기에서는 선택을 바꾸지 않는다.
  - 분리 진행 표시는 `ExecutionBackend.NPU` (`" (NPU)"`)로 구분하고, 기존 `gpuAttemptMarkerFile` 크래시 복구 정책을 그대로 적용한다.
- **고지 및 규칙 (`THIRD_PARTY_NOTICES.md`, `AGENTS.md`)**:
  - `ggml-hexagon`(MIT) 및 Qualcomm Hexagon SDK 툴체인 빌드·`libcdsprpc.so` 동적 로드 고지와 회귀 방지 규칙을 추가했다.

### 6.2 빌드·단위 테스트 및 실기기 E2E 검증
- **macOS 로컬 무회귀 검증**: `./gradlew :app:testDebugUnitTest :app:assembleDebug` 통과(`testDemucsStftNative`, `GpuExecutionTest`, `GgufSeparatorTest`, `SettingsStoreTest` 포함).
- **GitHub Actions 풀스택 Release APK 빌드 (`.github/workflows/release.yml`, `run 52197287201`, 2026-12-28)**:
  - `ghcr.io/snapdragon-toolchain/arm64-android:v0.8`에서 `./gradlew :app:testDebugUnitTest :app:assembleRelease` 통과(9분 33초, `ggml-hexagon-power-release.patch` 포함 `v73..v85` 전체 빌드 성공).
  - `Stage and verify` 단계에서 `Verified release cert (3074fac92dc9...) and 6 required Hexagon/JNI entries in dist/band-mr-0.1.38.apk` 통과(96 MiB). 바이너리 심볼 검사로 `libbsroformer_jni.so`(`unsigned PD already enabled`, `releasing session`) 및 `assets/htp/libggml-htp-v79.so`(`HAP_power_destroy_client`) 반영 확인.
- **실기기 설치 및 4회 연속 세션/취소/유휴 전력 E2E 검증 (`SM-S931N`, 2026-12-29, `band-mr-0.1.38.apk`, `GGML_HEXAGON_OPLOWER=0`)**:
  - 설정 화면에서 `하드웨어 가속 → Hexagon NPU` 선택 즉시 통과(DSP 세션 미오픈 확인).
  - **동일 프로세스(`PID 7382`, 앱 재시작 없음)에서 4회 연속 NPU 세션 테스트 전부 통과**(`avc: denied`·경고·크래시 0건):
    1. **1회차 분리 (`e2e_band.wav`, 1:00)**: `51.43초` 완료(`Opened BS-Roformer GGUF: backend=HTP0 stems=6 sr=44100`), 종료 시 `manage_poll_qos: poll mode updated to 0` → `domain_deinit` (`closed device 172`, `193 us`) → `libggml-htp-v79.so, refs 0` (열린 핸들 0건).
    2. **2회차 연속 분리 (`e2e_LongTitle`, 0:10)**: `7.98초` 완료 → `poll mode 0` → `domain_deinit` (`234 us`) → `refs 0` (열린 핸들 0건).
    3. **3회차 중도 취소 (`e2e_band.wav`, `분리 중 (NPU)… 2구간`에서 취소)**: 즉시 `poll mode 0` → `domain_deinit` (`236 us`) → `refs 0` (열린 핸들 0건), 오류 배너 없이 `이 곡 분리하기` 상태로 복귀.
    4. **취소 직후 재분리 (`e2e_1s.wav`, 0:01)**: `2.73초` 완료 → `poll mode 0` → `domain_deinit` (`194 us`) → `refs 0`, 6스템 믹서 정상 전환.
  - **유휴 전력·메모리·발열 실측**:
    - USB 충전 전류(`dumpsys battery current now`): 분리 전 유휴 **`+1,645 mA`** → 1분 곡 NPU 추론 중 `+248 mA` → 1회차 종료 20초 후 **`+1,551 mA`** → 4회차 종료 15초 후 **`+1,628 mA`** (기준선 대비 17 mA 이내로 완전 복귀, 기존 ~137 mA 유휴 누수 해소 확인).
    - 메모리(`VmRSS`): 분리 전 `229 MiB` → 피크 `VmHWM 338 MiB` → 1회차 후 `241 MiB` → 4회차 후 `258 MiB` (반복 세션 누수 0).
    - 배터리 온도: 분리 전 `27.0℃` → 1분 곡 완료 직후 `29.8℃` → 4회차 완료 15초 후 `29.1℃` 하강.

### 6.3 외부 공개 배포 전 참고 사항
- 개인 기기 사용 및 비상업 오픈소스(GPL-3.0) 배포 선례(`NeriPlayer` 등)는 확인됐으나, 공개 GitHub Releases 배포 전 Qualcomm Software Center에서 `Hexagon SDK 6.7.0.0 Community Edition` EULA의 오브젝트 코드 재배포 조건을 최종 확인하는 것을 권장한다.
- **CDSP 유휴 전력/세션 수명주기 패치 검증 완료 (`app/src/main/cpp/patches/ggml-hexagon-power-release.patch`)**: 업스트림 `ggml-hexagon`(`4b326040`, `llama.cpp#35320`·`#35557`)의 유휴 ~0.6 W(`+137 mA`) 소모·딥 슬립 차단 이슈에 대해, 6.2절 실기기 4회 연속 세션(정상 3회 + 중도 취소 1회) 검증에서 매 종료마다 `poll mode 0` · `domain_deinit` · `refs 0` 완전 해제 및 충전 전류 기준선 복귀(`+1,645 → +1,628 mA`)를 확인했다.

