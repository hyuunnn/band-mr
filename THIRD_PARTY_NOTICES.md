# Third-Party Notices

이 프로젝트에 포함되거나 사용된 서드파티 저작물과 라이선스입니다.

## Demucs 모델 가중치 (ONNX 변환 포함)

`htdemucs`(4스템)·`htdemucs_6s`(6스템) 사전학습 가중치를 ONNX로 변환한 모델 파일
(이 저장소 GitHub Releases의 `*.onnx`)은 Meta Platforms가 MIT 라이선스로
배포하는 [facebookresearch/demucs](https://github.com/facebookresearch/demucs)의
가중치에서 파생되었습니다.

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

## SCNet XL / XL IHF 모델 가중치 (ONNX 변환 포함)

`scnet-xl`·`scnet-xl-ihf` ONNX(`releases/tag/model-v3`의 `scnetxl-fp32.onnx`·`scnetxl-ihf-fp32.onnx`)는
[starrytong/SCNet](https://github.com/starrytong/SCNet) 아키텍처(MIT)를
[ZFTurbo/Music-Source-Separation-Training](https://github.com/ZFTurbo/Music-Source-Separation-Training)
이 MUSDB18HQ로 학습한 XL(`model_scnet_ep_54_sdr_9.8051.ckpt`)·XL IHF(`model_scnet_ep_36_sdr_10.0891.ckpt`) 가중치에서 파생했습니다.
아키텍처·학습 코드 모두 MIT. 학습 데이터 MUSDB18HQ는 연구용 라이선스입니다.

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

## SCNet-Roformer 모델 가중치 (ONNX 변환 포함)

`scnet-roformer` ONNX(`releases/tag/model-v3`의 `scnet-roformer-fp32.onnx`)는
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

## ONNX Runtime

앱 내 추론에 [onnxruntime-android](https://github.com/microsoft/onnxruntime) 사용.
MIT License — Copyright (c) Microsoft Corporation.

## Android Jetpack (Compose, Room, DataStore 등)

Apache License 2.0 — Copyright The Android Open Source Project.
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
