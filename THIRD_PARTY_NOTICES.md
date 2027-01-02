# Third-Party Notices

이 프로젝트에 포함되거나 사용된 서드파티 저작물과 라이선스입니다.

## 배포 방식과 이용 조건

밴드 MR은 GPL-3.0 오픈소스로 공개하며 비상업적으로 배포합니다. 앱 판매·광고·유료 기능이 없습니다.

앱이 내려받는 분리 모델 가중치는 아래 항목별 조건을 따릅니다. 코드 라이선스(MIT)와 별개로
Demucs 가중치는 연구 목적으로만 제공되고, 학습 데이터 MUSDB18HQ는 연구용, MoisesDB는
비상업 연구용(CC BY-NC-SA 4.0)이며, BS-Roformer SW 원본 가중치의 이용·재배포 조건은
확인되지 않았습니다. 따라서 이 앱이 내려받는 모델과 분리 결과를 상업적으로 이용하거나
재배포하지 마세요.

## Demucs 모델 가중치 (GGUF 및 ONNX 변환 포함)

`htdemucs`(4스템)·`htdemucs_6s`(6스템) 사전학습 가중치를 ONNX로 변환한 모델 파일
(이 저장소 GitHub Releases `model-v4`의 `htdemucs4s-fp32.onnx`·`htdemucs6s-fp32.onnx`)은
[facebookresearch/demucs](https://github.com/facebookresearch/demucs)의 사전학습 가중치에서
파생되었습니다. 아래 MIT 라이선스는 Demucs 코드에 적용됩니다. 가중치는 MIT 대상이 아니며
연구 목적으로만 제공된다고 저자가 밝혔습니다([facebookresearch/demucs#327](https://github.com/facebookresearch/demucs/issues/327)).
학습 데이터는 MUSDB18HQ(연구용 라이선스)와 Meta 내부 추가 곡입니다.

GGUF 버전은 [Band MR `model-v4`](https://github.com/hyuunnn/band-mr/releases/tag/model-v4)의
`htdemucs-42M-v1.0-F16.gguf`(SHA-256 `0531c009533f69d292f71263815d447ce23224062fbf6335db19d3577efb87c7`)와
`htdemucs_6s-27M-v1.0-F16.gguf`(SHA-256 `37f766646feb272ab022d83f054f0d395f7326915b3edd72535adb7c432aba13`)를
내려받습니다. 두 파일은
[thepatch/htdemucs-GGUF](https://huggingface.co/thepatch/htdemucs-GGUF/tree/2108da44a1102a16b96046977fd4c079435a072c)의 변환본과 바이트 단위로 같습니다.
원본 체크포인트는 `955717e8-8726e21a.th`와 `5c90dfd2-34c22ccb.th`입니다. 가중치에는 위 원저자 고지와 학습 데이터 조건을 적용합니다.

```
MIT License

Copyright (c) Meta Platforms, Inc. and affiliates.

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## SCNet-Roformer 모델 가중치 (ONNX 변환 포함)

`scnet-roformer` ONNX(`releases/tag/model-v4`의 `scnet-roformer-fp32.onnx`)는
[ZFTurbo/Music-Source-Separation-Training](https://github.com/ZFTurbo/Music-Source-Separation-Training)
v1.0.24에서 MIT 라이선스로 공개한 SCNet-Roformer 가중치(`scnet_roformer_fp16_musdb_moises_sdr_9.3759.ckpt`)에서 파생했습니다.
학습 데이터는 MUSDB18HQ(연구용 라이선스)와 [MoisesDB](https://github.com/moises-ai/moises-db)(CC BY-NC-SA 4.0, 비상업 연구용)입니다.

```
MIT License

Copyright (c) 2024 starrytong
Copyright (c) 2024 Roman Solovyev (ZFTurbo)

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## BS-Roformer SW 6스템 가중치 (GGUF 변환 포함)

`bs-roformer-6s` 모델은 [Band MR `model-v4`](https://github.com/hyuunnn/band-mr/releases/tag/model-v4)의
`BS-RoFormer-SW-6stem-fp16.gguf`를 내려받아 사용합니다. 이 파일은
[studio409/BSRoformer-SW-6Stem-GGUF](https://huggingface.co/studio409/BSRoformer-SW-6Stem-GGUF/blob/e34d663/bs_roformer_sw_6stem-F16.gguf)의
`bs_roformer_sw_6stem-F16.gguf`와 내용이 같습니다.
SHA-256은 `f4bb0d024db4cbb1d38c043652f7277d830e25babafcf013403ee7344641a82a`입니다.

studio409는 [elicwhite의 ONNX 변환본](https://huggingface.co/elicwhite/bs-roformer-sw-6stem-onnx)을
관련 배포본으로 소개합니다. ONNX 모델 카드는 `jarredou`가 재게시한 `BS-ROFO-SW-Fixed` 가중치를 사용했다고 밝힙니다.
현재 [체크포인트 미러](https://huggingface.co/enerjazzer/BS-ROFO-SW-Fixed)의 라이선스 표기는 `unknown`입니다.
학습 주체, 학습 데이터 및 원본 가중치의 이용·재배포 조건은 확인되지 않았습니다.
studio409 모델 카드의 MIT 표기와 별개로, ONNX 모델 카드는 MIT가 적용되는 구현·추론·변환 코드와
라이선스가 명시되지 않은 사전학습 가중치를 구분합니다.
모델 아키텍처 구현은 [lucidrains/BS-RoFormer](https://github.com/lucidrains/BS-RoFormer)의 MIT 코드를 기반으로 합니다.

## BSRoformer.cpp / stems.cpp / ggml

BS-Roformer 6스템의 온디바이스 Hexagon NPU/OpenCL/Vulkan/CPU 추론에
[chenmozhijin/BSRoformer.cpp](https://github.com/chenmozhijin/BSRoformer.cpp)와
[ggml-org/ggml](https://github.com/ggml-org/ggml)(`ggml-hexagon` 포함)을 사용합니다. Demucs 4·6스템 GGUF의 그래프, STFT와 가중치 로더는
[stems.cpp `ea608c2`](https://github.com/betweentwomidnights/stems.cpp/tree/ea608c2a1f2db45a6aac5d4c23bf9446ff9a1548)에서 가져와
262,144프레임 입력으로 실행하도록 수정했습니다.

```
MIT License

Copyright (c) 2026 沉默の金 <cmzj@cmzj.org>
Copyright (c) 2023-2026 The ggml authors
Copyright (c) 2024 Mozilla Foundation (ggml-cpu/llamafile)
Copyright (c) 2026 ath (tinycrops)
Portions (src/gguf_model.h, src/wav.h, src/serve/http.h, CMakeLists.txt, build.sh, build.cmd)
Copyright (c) 2026 betweentwomidnights

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## Vulkan-Headers / SPIRV-Headers / OpenCL-Headers / Qualcomm Hexagon SDK

ggml Vulkan 백엔드 빌드 시 [KhronosGroup/Vulkan-Headers](https://github.com/KhronosGroup/Vulkan-Headers)(Apache License 2.0)와
[KhronosGroup/SPIRV-Headers](https://github.com/KhronosGroup/SPIRV-Headers)(MIT License) 헤더를,
ggml OpenCL 백엔드 빌드 시 [KhronosGroup/OpenCL-Headers](https://github.com/KhronosGroup/OpenCL-Headers)(Apache License 2.0) 헤더를 사용합니다.
Copyright The Khronos Group Inc.

ggml Hexagon NPU 백엔드(`libggml-htp-v{73,75,79,81,85}.so` 및 FastRPC 스텁)는
MIT 라이선스 소스인 `ggml-hexagon`을 Qualcomm Hexagon SDK 툴체인(`hexagon-clang` · `qaic` · SDK 헤더)으로
빌드한 산출물입니다. 기기의 `libcdsprpc.so` 드라이버는 런타임에 동적 로드하며 앱에 번들하지 않습니다.
Qualcomm Hexagon SDK — Copyright © Qualcomm Technologies, Inc. and/or its subsidiaries.

## ONNX Runtime

앱 내 추론에 [onnxruntime-android](https://github.com/microsoft/onnxruntime) 사용.
MIT License — Copyright (c) Microsoft Corporation.
WebGPU 실행에 쓰는 Dawn(BSD-3-Clause) 등 ONNX Runtime에 포함된 서드파티 구성 요소는
[ONNX Runtime ThirdPartyNotices](https://github.com/microsoft/onnxruntime/blob/main/ThirdPartyNotices.txt)를 따릅니다.

## Beat This!

BPM·박자 측정 모델(`releases/tag/model-v4`의 `beat_this_small0.onnx`·`beat_this_final0.onnx`·`logmel.onnx`)은
[CPJKU Beat This!](https://github.com/CPJKU/beat_this)의 `small0`·`final0` 가중치와 로그 멜 전처리를
[ONNX로 변환한 배포본](https://huggingface.co/nilsbc/beat-this-onnx/tree/0d66b58ee1b3b42ec5e82334949626295f3ed82b)에서 가져왔습니다.
원본 코드와 공개 가중치에는 MIT 라이선스가 적용됩니다. 원저자는 일부 학습 음원이 저작권이 있거나
제한된 Creative Commons 조건이라고 고지합니다. 앱에는 해당 학습 음원을 포함하지 않습니다.

```text
MIT License

Copyright (c) 2024 Institute of Computational Perception, JKU Linz, Austria

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## ChordMini / BTC-ISMIR19 (코드 분석 모델)

코드 분석 모델(`releases/tag/model-v4`의 `chordmini_btc_170.onnx`, SHA-256 `a52b533301b5b8532e9528b88f463e3fa742b4b238e394195f55bf3a3f4b1f69`)은
[ptnghia-j/ChordMini](https://github.com/ptnghia-j/ChordMini)(Enhancing Automatic Chord Recognition via Pseudo-Labeling and Knowledge Distillation, arXiv:2602.19778)의
170종 BTC 연속학습 가중치(`checkpoints/btc_model_best.pth`, 아키텍처·교사 모델 기반:
[jayg996/BTC-ISMIR19](https://github.com/jayg996/BTC-ISMIR19), ISMIR 2019)와 다중 옥타브 CQT 전처리를
`tools/export_btc_onnx.py`로 ONNX 변환한 파일입니다.
두 저장소의 소스 코드는 모두 MIT 라이선스입니다. 학습에는 공개 음원 데이터셋(FMA, DALI, MAESTRO)과
학술 코드 어노테이션(Isophonics, Robbie Williams, UsPop2002 및 연구용 라벨)이 사용되었으며,
앱에는 학습 음원을 포함하지 않습니다. 가중치와 분석 결과는 비상업적 용도로만 사용하세요.

```text
MIT License

Copyright (c) 2026 ChordMini contributors
Copyright (c) 2019 Jonggwon Park

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## Chord-CNN-LSTM / ISMIR 2019 (코드 앙상블 보조 모델)

코드 앙상블 보조 모델(`releases/tag/model-v4`의 `chord_cnn_lstm.onnx`, SHA-256 `d01a626d6ed28f651e08bbc1b31a2eca18040ef2b8bf27d02e59351ceb00b66f`)은
[music-x-lab/ISMIR2019-Large-Vocabulary-Chord-Recognition](https://github.com/music-x-lab/ISMIR2019-Large-Vocabulary-Chord-Recognition)
(Junyan Jiang, Ke Chen, Wei Li, Gus Xia, Large-Vocabulary Chord Transcription via Chord Structure Decomposition, ISMIR 2019)의
5-Fold 사전 학습 가중치(`joint_chord_net_ismir_naive_v1.0_reweight(0.0,10.0)_s0..s4.best.sdict`)와
252빈 다중 옥타브 CQT 전처리를 `tools/export_cnn_lstm_onnx.py`로 단일 ONNX 변환한 파일입니다.
저장소 코드는 MIT 라이선스이며, 학습에는 학술 코드 어노테이션 데이터셋(McGill Billboard, Isophonics, RWC, USPop 등)이 사용되었고
앱에는 학습 음원을 포함하지 않습니다. 가중치와 분석 결과는 비상업적 용도로만 사용하세요.

```text
MIT License

Copyright (c) 2023 Music X Lab

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## Android Jetpack (Compose, Room, DataStore 등)

Apache License 2.0 — Copyright The Android Open Source Project.
Jetpack이 함께 포함하는 Guava `listenablefuture`, JSpecify, Okio도 Apache License 2.0입니다.
[https://www.apache.org/licenses/LICENSE-2.0](https://www.apache.org/licenses/LICENSE-2.0)

## Kotlin / Kotlin Coroutines

Apache License 2.0 — Copyright JetBrains s.r.o. 및 기여자들.

## Material Design Icons / Material Symbols

다음 벡터 드로어블은 [google/material-design-icons](https://github.com/google/material-design-icons)의
경로 데이터를 Android 벡터 드로어블로 변환한 것입니다.
Apache License 2.0 — Copyright Google LLC.

- 알림·플레이어 컨트롤: `ic_replay_5` · `ic_replay_10` · `ic_forward_5` · `ic_forward_10` · `ic_play` · `ic_pause`
- 그 외 UI: `ic_music_note`(라이브러리 목록·알림 상태 아이콘) · `ic_link`(유튜브 링크로 곡 추가)

`ic_launcher_*`(어답티브 런처 아이콘)는 이 프로젝트에서 직접 제작한 것으로 위 고지 대상이 아닙니다.

## NewPipeExtractor (유튜브 링크 가져오기)

앱의 `youtube/` 패키지는 [TeamNewPipe/NewPipeExtractor](https://github.com/TeamNewPipe/NewPipeExtractor)
(JitPack `com.github.TeamNewPipe:NewPipeExtractor`)를 사용해 유튜브 영상 정보와
오디오 스트림 URL을 추출합니다. **GNU General Public License v3.0 이후(GPL-3.0+)**,
Copyright © Team NewPipe — https://www.gnu.org/licenses/gpl-3.0.txt

이 라이브러리를 링크하므로 배포되는 APK 전체는 GPL-3.0 호환 조건이 적용됩니다.
전이 의존성: jsoup(MIT), rhino/rhino-engine(MPL-2.0), protobuf-javalite(BSD-3-Clause),
nanojson(Apache-2.0), jsr305(Apache-2.0).

## JUnit

단위 테스트에만 사용. Eclipse Public License 1.0.
