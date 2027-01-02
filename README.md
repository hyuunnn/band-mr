# 밴드 MR (Band MR)

곡을 악기별로 나눠 원하는 파트를 줄이거나 빼고, 키·배속·구간 반복·메트로놈·튜너로 합주를 연습하는 Android 앱입니다.

[APK 다운로드](https://github.com/hyuunnn/band-mr/releases/latest) · [라이선스 고지](THIRD_PARTY_NOTICES.md)

GPL-3.0 오픈소스로, 비상업적으로 배포합니다. Demucs 가중치는 연구용이며, BS-Roformer SW 원본 가중치의 재배포 조건은 확인되지 않았습니다.

![라이브러리 · 플레이어 · 설정 구성 예시](images/ui-mockup.svg)

## 사용법

1. 음악 파일이나 유튜브 링크로 곡을 추가합니다. 유튜브 앱에서 공유해도 됩니다.
2. 모델 없이 바로 쓰는 빠른 제거로 연습하거나, 플레이어에서 AI 악기 분리를 켜고 분리를 실행합니다. 모델은 처음 한 번 내려받습니다.
3. 악기별 볼륨, 키, 배속, 반복 구간을 조절합니다.
4. 필요하면 전체 믹스나 악기별 트랙(스템)을 WAV로 저장합니다.

## 주요 기능

| 기능 | 내용 |
|---|---|
| 악기 조절 | 빠른 제거: 보컬·드럼·베이스·기타를 골라 줄이고 보컬 제거 강도 조절. AI 분리: 피아노·그 외까지 악기별 볼륨 0~100%와 원터치 Mute·복수 Solo |
| 키·배속 | ±12반음, 0.25~2배속(일부 기기는 낮은 배속 미지원). 곡마다 저장 |
| 재생 | 파형을 눌러 이동, ±5·±10초 건너뛰기, A-B 구간 반복 |
| 박자 연습 | 메트로놈(8분·셋잇단·16분 분할), 카운트인, AI 박자·마디 분석, 시각화 6종 |
| 코드 악보 | AI 170종 코드·원곡 키 1회 사전 분석 및 저장(BTC 단독 또는 BTC + CNN-LSTM 앙상블로 슬래시 코드 지원), 박자 동기화 마디 코드 그리드(탭 시크), 가로 6현 기타 지판 운지표(슬래시 운지·카포 클램프·대체 보이싱 전환·카포 자동 추천), 미니 컨트롤 |
| 튜너 | 크로매틱·악기 프리셋(기타 6/7현·베이스 4/5현·우쿨렐레)·커스텀 변칙 튜닝 저장, A4 기준 주파수(430~450Hz), ♯/♭ 표기, 기준음 재생, 정음 완료 알림 |
| 백그라운드 | 알림·잠금화면·블루투스로 조작. 전화가 오거나 이어폰을 빼면 일시정지 |
| 저장 | 믹스·스템 WAV. 믹스에는 볼륨과 키만 반영(배속·구간 반복 제외) |
| 관리 | 곡 이름 변경, 목록 정렬, 테마 10종, 캐시 정리 |

## AI 모델

모델은 설정에서 고르고 내려받으며, 분리는 서버 없이 폰에서 처리합니다. 한 번 분리한 결과는 저장해 두고 다시 씁니다. 모델이 없는 빠른 제거는 다른 악기 소리까지 줄일 수 있어, 악기를 깔끔하게 나누려면 AI 분리가 낫습니다.

| 모델 | 분리하는 악기 / 특징 | 용량 |
|---|---|---|
| Demucs htdemucs | 보컬·드럼·베이스·그 외 | GGUF 105 MB / ONNX 236 MB |
| Demucs htdemucs_6s (기본) | 위 4종 + 기타·피아노 | GGUF 74 MB / ONNX 178 MB |
| SCNet-Roformer | 4종. Demucs보다 품질이 높지만 느림(메모리 4GB 이상 권장) | 152 MB |
| BS-Roformer SW | 6종. CPU로는 매우 느려 GPU·NPU 권장 | GGUF 350 MB |
| Beat This! small0 / final0 | BPM·박자 분석(빠름 / 정밀) | 15 MB / 88 MB |
| ChordMini BTC 170종 (단독) | 170종 코드 진행·원곡 키 분석 | 12 MB |
| BTC + CNN-LSTM 앙상블 | 170종 코드 + 슬래시 코드(`G/B`, `D/F♯` 등, 참고용 추정) 앙상블 분석 | 22 MB (BTC 포함) |

- **하드웨어 가속**(기본 켜짐): 켜면 선택한 GPU 또는 NPU로만, 끄면 CPU로만 분리합니다. 가속으로 분리하지 못하면 CPU로 넘어가지 않고 멈춘 뒤 안내합니다.
- **가속 방식**: 기본값인 Vulkan은 모든 모델을 지원합니다. OpenCL은 퀄컴(Adreno) 기기에서 BS-Roformer SW만 지원하며(갤럭시 S25 기준 Vulkan보다 약 3.5~5배 빠름), **Hexagon NPU**는 Hexagon v73~v85를 지원하는 퀄컴 스냅드래곤 기기에서 BS-Roformer SW를 첫 실행 컴파일 대기·후반 발열 쓰로틀링 없이 가장 빠르게 분리합니다(3분 곡 기준 OpenCL 5분 26초 → 2~3분대).
- 모델은 [model-v4](https://github.com/hyuunnn/band-mr/releases/tag/model-v4)에서 받으며 SHA-256으로 검증합니다. 처리 속도는 [실기기 벤치마크](docs/onnx-gguf-runtime-benchmark.md), [추론 최적화 기록](docs/issue-22-inference-optimization.md), [이슈 #28 기록](docs/issue-28-bs-roformer-vulkan-fa.md), [이슈 #32 Hexagon NPU 기록](docs/issue-32-hexagon-npu-poc.md)을 참고하세요.

## 참고

- 곡 추가, 모델 다운로드, WAV 저장은 앱을 나가거나 화면을 꺼도 계속됩니다.
- 같은 영상을 다시 추가하면 키·배속을 따로 설정할 수 있는 별도 곡으로 등록됩니다.
- 홈으로 나가도 재생은 계속됩니다. 알림을 지우거나 최근 앱 목록에서 앱을 닫으면 재생이 끝납니다. 일시정지 후 10분 동안은 미디어 카드나 이어폰 버튼으로 다시 재생할 수 있습니다.

## 개발

JDK 17, Android SDK 37, Python 3, 호스트 C++ 컴파일러(`c++`)가 필요합니다. NDK·CMake 버전은 [build.gradle.kts](app/build.gradle.kts)에 지정되어 있습니다. 앱은 Android 13 이상을 지원합니다.

```bash
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleRelease   # app/build/outputs/apk/release/app-release.apk
```

릴리즈 서명은 `keystore.properties`로 설정하며 이 파일은 커밋하지 않습니다. Hexagon NPU(`v73..v85`)가 포함된 정식 릴리즈 APK는 `v<versionName>` 태그 푸시 시 [release.yml](.github/workflows/release.yml)에서 자동 빌드·서명해 GitHub Releases(`band-mr-<versionName>.apk`)로 배포합니다(macOS 로컬 빌드에서는 `GGML_HEXAGON=OFF`로 빌드됩니다).

[개발 규칙·코드 지도](AGENTS.md) · [모델 변환 절차](tools/README.md)
