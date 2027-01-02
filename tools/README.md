# 분리 모델 ONNX 변환

## 실행

```bash
python3 -m venv /tmp/bandmr-model-venv
source /tmp/bandmr-model-venv/bin/activate
python -m pip install torch torchaudio demucs onnx onnxruntime onnxscript pyyaml librosa scipy numpy

cd tools
python export_demucs_onnx.py ./exported htdemucs
python export_demucs_onnx.py ./exported htdemucs_6s
python export_scnet_roformer_onnx.py ./exported
```

## 변환 규칙

- fp32·opset 18·고정 shape·`do_constant_folding=False`를 사용한다. int8/fp16 변환은 사용하지 않는다.
- Demucs 4·6스템과 SCNet-Roformer는 온디바이스 메모리에 맞춰 262144 샘플을 쓴다.
- 복소 STFT/FFT는 실수 연산으로 변환한다. Demucs는 `.models[0]`·`use_train_segment=False`·수동 attention을 쓴다.
- SCNet-Roformer는 Hann(N+1) 창·`center=False`·나이퀴스트 제외 STFT를 conv1d DFT로, 복소 마스크·irfft·fold를 실수 곱·DFT 행렬곱·블록 중첩합으로 바꾼다. 출력 순서(vocals, bass, drums, other)는 그래프 끝에서 drums, bass, other, vocals로 바꾼다.
- 수치 비교는 무음 패딩을 제외한 활성 구간으로 한다.

## 게시

1. 스크립트가 `ALL_OK`로 끝나는지 확인한다. 자동 검증은 패치 전후 PyTorch 오차·고정 입출력 shape·NaN/Inf 및 활성 구간 `corr > 0.99`·`relRMS < 0.1`을 검사한다. `corr=1.0000`은 배포 전 확인할 기대값이다.
2. 생성한 파일을 GitHub Releases `model-v4`에 올린다. 파일명·스템 순서는 스크립트와 ModelCatalog/Tier를 따른다.
3. [ModelCatalog.kt](../app/src/main/java/com/bandmr/app/separation/ModelCatalog.kt)의 SHA-256 핀을 갱신한다.

세부 변환 코드는 [Demucs](export_demucs_onnx.py) · [SCNet-Roformer](export_scnet_roformer_onnx.py)를 참고한다.

# Demucs 4·6스템 FP16 GGUF

[model-v4](https://github.com/hyuunnn/band-mr/releases/tag/model-v4)에서 `htdemucs-42M-v1.0-F16.gguf`와 `htdemucs_6s-27M-v1.0-F16.gguf`를 내려받는다. 두 파일의 출처는 [thepatch/htdemucs-GGUF](https://huggingface.co/thepatch/htdemucs-GGUF/tree/2108da44a1102a16b96046977fd4c079435a072c)이며, [ModelCatalog.kt](../app/src/main/java/com/bandmr/app/separation/ModelCatalog.kt)에 배포본 SHA-256을 핀한다. GGUF와 ONNX는 별도 ID로 등록하며, 같은 262,144프레임 청크·25% 오버랩·끝 0 패딩·스템 순서로 처리한다. 하드웨어 가속을 켜면 설정의 Vulkan 방식으로 실행하며(OpenCL·Hexagon NPU는 미지원), 초기화·추론에 실패하면 CPU로 넘기지 않고 오류로 끝낸다. 하드웨어 가속을 끄면 CPU로 실행한다.

# BS-Roformer SW 6스템 GGUF

[model-v4](https://github.com/hyuunnn/band-mr/releases/tag/model-v4)의 `BS-RoFormer-SW-6stem-fp16.gguf`는 studio409의 FP16 변환본과 동일하다. 출처와 가중치 라이선스 표기는 [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md), SHA-256 핀은 [ModelCatalog.kt](../app/src/main/java/com/bandmr/app/separation/ModelCatalog.kt)를 참고한다.

앱은 176,400프레임(4초) 청크를 사용하고 시간축과 주파수축 어텐션에 ggml Flash Attention을 적용한다. 하드웨어 가속을 켜면 설정의 가속 방식(Vulkan, OpenCL 또는 Hexagon NPU)으로 실행한다. 그래프 버퍼 할당 후 지원하지 않는 연산이 있거나 초기화·추론에 실패하면 다른 방식이나 CPU로 넘기지 않고 오류로 끝낸다(배포 6스템 모델은 Hexagon NPU에서 100% HTP 오프로드 확인). 하드웨어 가속을 끄면 CPU로 실행한다.

# ChordMini BTC 코드 분석 모델 ONNX 변환

[export_btc_onnx.py](export_btc_onnx.py)는 [ptnghia-j/ChordMini](https://github.com/ptnghia-j/ChordMini)의 2026년 170종 BTC 연속학습 가중치(`checkpoints/btc_model_best.pth`, 아키텍처 원본 [jayg996/BTC-ISMIR19](https://github.com/jayg996/BTC-ISMIR19))를 단일 ONNX 파일(`chordmini_btc_170.onnx`, 약 12.1 MB)로 변환하고 수치 동등성을 검증한다.

```bash
python export_btc_onnx.py ./exported \
  --ckpt /path/to/ChordMini/checkpoints/btc_model_best.pth \
  --btc-dir /path/to/BTC-ISMIR19 \
  --out-name chordmini_btc_170.onnx
```

- 로컬에 ChordMini 저장소(`checkpoints/btc_model_best.pth`)와 BTC-ISMIR19 저장소(`btc_model.py`, `utils/hparams.py`, `run_config.yaml`, `test/example.mp3`)가 있어야 하며 두 경로는 인자로 지정한다.
- 입력 `[1, 220500]`(22.05 kHz 모노 10초 청크) → 내장 실수 다중 옥타브 CQT(144빈, `hop=2048`)·정규화 → BTC 8층 양방향 트랜스포머 → 출력 `[1, 108, 170]` 원시 로짓(fp32, opset 18, `do_constant_folding=False`).
- 추론에 쓰지 않는 `output_layer.lstm` 및 체크포인트의 옵티마이저 상태는 제외한다.
- `example.mp3` 60초 검증 기준 PyTorch+librosa 대비 `logits corr = 0.999949`, `relRMS = 0.008832`, 170종 argmax 일치율 `99.07%`(Maj/min `99.23%`).
- 생성한 `chordmini_btc_170.onnx`는 GitHub Releases `model-v4`에 올리고 [ChordModels.kt](../app/src/main/java/com/bandmr/app/chords/ChordModels.kt)의 SHA-256 핀과 [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md)를 맞춘다.

# Chord-CNN-LSTM 5-Fold 앙상블 보조 모델 ONNX 변환

[export_cnn_lstm_onnx.py](export_cnn_lstm_onnx.py)는 [music-x-lab/ISMIR2019-Large-Vocabulary-Chord-Recognition](https://github.com/music-x-lab/ISMIR2019-Large-Vocabulary-Chord-Recognition)의 5-Fold 사전 학습 가중치(`joint_chord_net_ismir_naive_v1.0_reweight(0.0,10.0)_s0..s4.best.sdict`)와 252빈 다중 옥타브 CQT 전처리를 단일 ONNX 파일(`chord_cnn_lstm.onnx`, 약 9.4 MB)로 변환하고 수치 동등성을 검증한다.

```bash
python export_cnn_lstm_onnx.py ./exported \
  --repo-dir /path/to/ISMIR2019-Large-Vocabulary-Chord-Recognition \
  --test-audio /path/to/example.mp3 \
  --out-name chord_cnn_lstm.onnx
```

- 입력 `[1, 220500]`(BTC와 동일한 22.05 kHz 모노 10초 청크) → 내장 실수 다중 옥타브 CQT(252빈, 36빈/옥타브, `hop=512`, `fmin=C1`) → 5개 폴드 `ChordNet`(CNN + BiLSTM + FC) 확률 평균 → BTC 프레임 중심(`hop=2048`) 정렬 평균 풀링 → 출력 `[1, 108, 93]` (`triad[73]`, `bass[13]`, `seventh[4]`, `thirteenth[3]`).
- 추론에 쓰지 않는 `condition_linear`, 9th/11th 헤드 및 옵티마이저 상태는 제외한다.
- `example.mp3` 60초 검증 기준 PyTorch 5-Fold + `librosa.core.hybrid_cqt(tuning=0.0)` 대비 `triad corr = 0.9983`, `bass corr = 0.9987 (argmax 97.84%)`, `7th corr = 0.9973`, `13th corr = 0.9998 (100%)`.
- 생성한 `chord_cnn_lstm.onnx`는 GitHub Releases `model-v4`에 올리고 [ChordModels.kt](../app/src/main/java/com/bandmr/app/chords/ChordModels.kt)의 SHA-256 핀과 [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md)를 맞춘다.

# AI OFF 제거 DSP 기준 구현

[ai_off_dsp_reference.py](ai_off_dsp_reference.py)는 앱의 `SpectralStage`·`DspChain`과 같은 계산을 numpy로 옮긴 것이다. 같은 입력에서 앱 출력과 PCM16 ±1 LSB 안으로 맞는다.
실험 과정과 채택 근거는 [AI OFF 제거 개선 기록](../docs/ai-off-removal-study.md)에 있다.

```bash
python3 -m pip install numpy scipy
python3 tools/ai_off_dsp_reference.py fingerprint
python3 tools/ai_off_dsp_reference.py eval ~/MUSDB18-7      # ffmpeg 필요
```

- `eval`은 [MUSDB18 7초 발췌](https://github.com/sigsep/sigsep-mus-db/releases/download/v0.4.0/MUSDB18-7-STEMS.zip)(train 94곡·test 50곡)를 푼 폴더를 받는다. 마스크를 믹스에서 구한 뒤 스템마다 따로 적용해, 지운 스템의 잔류량과 나머지 반주의 보존 SDR을 나눠 잰다.
- 대역별 창·세기는 train에서 정했다. 반주 SDR 이득이 최고점에서 0.5dB 안쪽인 설정 가운데 잔류량이 가장 작은 쪽을 골랐고, test는 확인에만 썼다.
- 값을 바꾸면 이 파일과 `SpectralStage`의 상수를 함께 고치고, `fingerprint` 출력으로 `DspChainReferenceTest`의 기준값을 갱신한다.
- MUSDB18은 평가·조정에만 쓴다. 데이터로 학습한 가중치나 조회표는 AI OFF 경로에 넣지 않는다.

test 50곡의 K-가중 중앙값이다. 이득은 아무것도 지우지 않았을 때보다 좋아진 반주 SDR이다.

| 지우는 스템 | 이전 구현 (이득 / 잔류 / 보존) | 현재 (이득 / 잔류 / 보존) |
|---|---|---|
| 보컬 (강도 100%) | +1.87 / -6.20 / 8.27 dB | +2.60 / -7.97 / 8.02 dB |
| 드럼 | +0.99 / -2.62 / 12.20 dB | +3.29 / -6.82 / 11.41 dB |
| 베이스 | -5.99 / -8.45 / 2.92 dB | +2.22 / -9.59 / 11.60 dB |
| 기타 (MUSDB18의 other로 대신 잼) | -0.50 / -2.98 / 6.69 dB | +0.59 / -4.94 / 7.61 dB |

이전 구현은 블록 1024·홉 512에 과거 프레임만 보는 중간값, 빈 단위 순간 유사도, 베이스용 100Hz 고역통과와 f0 노칭, 기타용 중역 EQ 딥을 썼다(`LegacyDspReference.kt`에 테스트 비교용으로 남아 있다).
