# 이슈 #22 추론 최적화 추적 및 전후 검증 기록

관련 이슈: #22 (`AI 모델 CPU/GPU 추론 최적화 검토`)  
기준 벤치마크 문서: [`docs/onnx-gguf-runtime-benchmark.md`](onnx-gguf-runtime-benchmark.md)

이 문서는 이슈 #22 해결을 위한 작업 진행 상황, 검증 상태, 그리고 실기기(`SM-S931N`, Android 17 · Adreno 830) 연결 후 채워 넣을 전후 실측 결과를 모아 둔다.

---

## 1. 작업 현황 체크리스트

### 1.1 구현 완료 (실기기 실측 대기)

- [x] **BS-Roformer MaskEstimator 연속 입력 + CPU 후처리·iSTFT·JNI 버퍼 재사용** (`perf/bs-roformer-mask-cpu`, 커밋 `717bb04`)
  - `app/src/main/cpp/bs_roformer/src/model.cpp`: `BuildMaskEstimatorGraph` 루프 전 `[D, T, F, B]` 1회 `permute+cont` + 연속 `band_in` 뷰(372회 비연속 `src1` 숨은 복사 제거)
  - `app/src/main/cpp/bs_roformer/src/stft.h`: `compute_istft`의 `frames_time_domain` 제거(IFFT 직후 직접 overlap-add) + `compute_istft_window_sum` 분리 + `expected_len <= 0` 방어
  - `app/src/main/cpp/bs_roformer/src/inference.cpp` · `inference.h`: `PostProcessAndISTFT` 1패스 채널별 사전 필터링 + `t`-외부/`f`-내부 순회, `CpuScratch` `window_sum` 캐시(`n_frames/n_fft/hop/win_length` 키), `stft_outputs`/`model_input`/`mask` 재사용, `ProcessChunkInto` 추가 및 모델 메타데이터 경계 검사 보강
  - `app/src/main/cpp/bsroformer_jni.cpp`: `Session` 단위 `input`/`output` 버퍼 재사용
  - 호스트·빌드 검증 완료:
    - 호스트 C++ 비트 일치 검증(원본 `compute_istft` / Pass-1 scatter 대비 6개 설정 + `expected_len <= 0` 가드): **0 byte 차이 통과**
    - 독립 교차 검증(C++/DSP/ggml 정합성 · JNI/Kotlin 계약 및 메모리 수명): **PASS**
    - `./gradlew :app:testDebugUnitTest --rerun-tasks`, `./gradlew :app:assembleDebug`, `./gradlew :app:assembleRelease` (`arm64-v8a` 네이티브 Release + `lintVitalRelease`): **통과**

### 1.2 미착수 TODO

- [ ] **Demucs GGUF CPU STFT/iSTFT 최적화** (`htdemucs/stft.h`, `htdemucs/htdemucs.cpp`)
  - 기존 `double` 구현 대비 호스트 수치 회귀 테스트 선행 추가
  - Hann 창·`inv_env` 사전 계산 + 스크래치 버퍼 재사용
  - `float` packed Real-FFT/IRFFT 전환 + `(stem, ch)` iSTFT 병렬화
- [ ] **`ggml-cpu` 빌드 설정 (`GGML_LLAMAFILE=ON`)** (`app/src/main/cpp/CMakeLists.txt`)
  - `arm64-v8a` 베이스라인 NDK 컴파일 통과 확인(전역 선택 ARM ISA 플래그 금지)
  - Demucs GGUF CPU 및 BS-Roformer CPU 전후 실측
- [ ] **`BeatAnalyzer` 경량화** (`app/src/main/java/com/bandmr/app/rhythm/BeatAnalyzer.kt`)
  - intra-op 4스레드 실측 + 하프밴드 FIR 홀수 탭 순회 + 기존 출력 수치 비교 테스트
- [ ] **BS-Roformer 그래프 추가 최적화** (`bs_roformer/src/model.cpp`)
  - [ ] `glu_b = ggml_cont(ctx, glu_b)` 372회 제거 (OpenCL 좁은 밴드 속도 A/B 실측 필수)
  - [ ] Transformer 선형 투영 3D → 2D 평탄화 (`reshape_2d`, RoPE/Attention 뷰 축 재유도 및 출력 검증)
  - [ ] *(선택)* MaskEstimator 372개 미니 MLP 런타임 가중치 병합 실측
- [ ] **Demucs GGUF 그래프 최적화 및 OpenCL 해금 평가** (`htdemucs/htdemucs.cpp`)
  - [ ] `ggml_roll(ggml_pad(...))` → `ggml_pad_ext` 1회 대체
  - [ ] `im2col + mul_mat` → `ggml_conv_2d_direct` 일괄 전환(1×1 24곳 포함) 및 `conv_tr` `wmm × xp` 실측
  - [ ] `dconv` `group_norm_rows` 중복 전치 복사 축소(8회 → 2회)
  - [ ] `attention()`의 `v` 이중 `cont(permute)` → `permute(..., 1, 2, 0, 3)` 1회 축소 (OpenCL 6스템 `hd=48`·CPU용)
  - [ ] Vulkan 전용 `ggml_flash_attn_ext` 적용 (6스템 OpenCL은 기존 경로 유지; `decoder` 끝 `ggml_cont(z)` 유지 필수)
  - [ ] OpenCL 속도 이득 vs 종료 후 GPU 메모리 잔류(~436 MB) 비교 후 활성화 여부 결정

### 1.3 제외 / 금지 항목 (재검토 방지)

- BS-Roformer `Q8_0` 교체 금지 (Vulkan 출력 깨짐, OpenCL FP16 대비 25~30% 저하)
- 전역 선택적 ARM ISA 컴파일 플래그 강제 금지 (`AGENTS.md` 규칙)
- `GGML_VK_MAX_NODES_PER_SUBMIT=20` 무분별 상향 금지 (Adreno 830 TDR `ErrorDeviceLost`)
- ONNX 세션 캐시 금지 (ORT 아레나 수 GB 미반환)
- 교차 검증 제외: BS-Roformer `skip_connection_` 누적합(배포 모델 `false`), GGUF 로딩 `O(N²)` / 상수 `pos` 재업로드(미미), Demucs `wav` 3-pass 정규화(미미), `BeatAnalyzer` 마지막 청크 멜 재사용(외부 `logmel.onnx` receptive field 미보장)

---

## 2. 실기기 전후 실측 결과 TODO (SM-S931N)

> **현재 상태: TODO (SM-S931N 미연결로 미측정)**  
> 기기 연결 후 `main`(수정 전)과 작업 브랜치(수정 후)를 같은 온도·캐시 조건에서 측정해 아래 표를 채우고, 최종 확정 수치는 `docs/onnx-gguf-runtime-benchmark.md`에도 반영한다.

### 2.1 BS-Roformer 6스템 — `perf/bs-roformer-mask-cpu` (`717bb04`) 전후 비교

- [ ] **OpenCL (캐시 히트)** 30초(10구간) · 3분+ 실제 곡 측정
- [ ] **Vulkan** 30초 측정 및 Adreno 830 TDR 재발 여부 확인
- [ ] **CPU (4스레드)** 30초 측정
- [ ] **출력 일치성** OpenCL · Vulkan · CPU 각 전후 스템 WAV 비교

| 백엔드 | 입력 | 수정 전 (`main`) 시간 | 수정 후 시간 | 변화율 | 수정 전 피크 RSS | 수정 후 피크 RSS | 출력 일치 (바이트 / SNR · 최대 오차 · 상관계수) |
|---|---|---:|---:|---:|---:|---:|---|
| OpenCL (캐시) | 30초 (10구간) | TODO (기존 34.42초 / 구간 3.42초) | TODO | TODO | TODO (기존 533~562 MiB) | TODO | TODO |
| OpenCL (캐시) | 3분+ 실제 곡 | TODO | TODO | TODO | TODO | TODO | TODO |
| Vulkan | 30초 (10구간) | TODO | TODO | TODO | TODO | TODO | TODO |
| CPU (4스레드) | 30초 (10구간) | TODO | TODO | TODO | TODO | TODO | TODO |

### 2.2 단계별 타이밍 계측 TODO (BS-Roformer · Demucs GGUF 공통)

- [ ] `STFT / tensor_set / graph_compute / tensor_get / PostProcess+iSTFT` 구간별 ms 계측 추가 후 기록

| 모델 / 백엔드 | STFT (ms) | tensor_set (ms) | graph_compute (ms) | tensor_get (ms) | PostProcess+iSTFT (ms) | 합계 (ms/구간) |
|---|---:|---:|---:|---:|---:|---:|
| BS-Roformer OpenCL (전) | TODO | TODO | TODO | TODO | TODO | TODO |
| BS-Roformer OpenCL (후) | TODO | TODO | TODO | TODO | TODO | TODO |
| Demucs GGUF 4스템 Vulkan (전) | TODO | TODO | TODO | TODO | TODO | TODO |
| Demucs GGUF 4스템 Vulkan (후) | TODO | TODO | TODO | TODO | TODO | TODO |
| Demucs GGUF 6스템 Vulkan (전) | TODO | TODO | TODO | TODO | TODO | TODO |
| Demucs GGUF 6스템 Vulkan (후) | TODO | TODO | TODO | TODO | TODO | TODO |

### 2.3 후속 최적화 전후 비교 TODO (Demucs STFT/iSTFT · `GGML_LLAMAFILE` · 그래프 변경)

- [ ] Demucs GGUF STFT/iSTFT 전후 (30초 + 3분+ 실제 곡, 4·6스템 Vulkan/CPU, `double` 기준 대비 SNR/LSB)
- [ ] `GGML_LLAMAFILE=ON` 전후 (Demucs CPU · BS-Roformer CPU)
- [ ] `BeatAnalyzer` 4스레드 + 홀수 탭 FIR 전후
- [ ] Demucs GGUF 그래프 변경 (`ggml_pad_ext`, `ggml_conv_2d_direct`, `dconv`, `attention`, Vulkan FA, OpenCL) 전후
- [ ] BS-Roformer `glu_b = ggml_cont` 제거 및 Transformer 2D 평탄화 A/B 실측
