# AGENTS.md — 개발 규칙

Android · Kotlin · Compose 앱. 설정값은 소스, 구현 배경은 KDoc을 참고한다.
이 문서에는 검증 방법과 회귀 방지 규칙만 둔다.

## 빌드·검증

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 17)
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools

./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease
```

- 배포는 release APK. 정식 배포는 macOS 로컬(`GGML_HEXAGON=OFF`)에서 빌드해 수동 업로드하지 않고, `app/build.gradle.kts` 버전 갱신 후 `v<versionName>` 태그를 푸시해 `.github/workflows/release.yml`에서 Hexagon NPU(`v73..v85`) 포함·서명(GitHub Secrets)·GitHub Releases(`band-mr-<versionName>.apk`) 업로드를 수행한다. 릴리즈 노트는 미리 같은 태그(`v<versionName>`)로 Draft(또는 공개) 릴리즈를 만들어 두면 CI가 본문을 덮어쓰지 않고 APK만 첨부한 뒤 자동 공개한다(`generate_release_notes`를 켜지 않는다). `local.properties`·서명 키·`keystore.properties`는 커밋하지 않는다. adb/sdkmanager는 `/opt/homebrew/bin`.
- AGP 내장 Kotlin을 사용한다. `kotlin.android`를 추가하거나 KSP를 Kotlin과 같은 버전으로 맞추지 않는다.
- 로직 수정 후 `testDebugUnitTest` 필수. DSP 수정은 기존 구현과 수치·바이트 비교 테스트를 추가한다(`LegacyDspReference.kt`는 비교용이라 지우지 않는다).
- 연결된 SM-S931N(Android 17)에서 실기기 검증 가능. 미연결 시 빌드·JVM 테스트로 검증한다.
- 네이티브 빌드는 ggml OpenCL 커널을 소스에 넣는 데 호스트의 `python3`를 쓰고, `testDebugUnitTest`의 호스트 C++ 회귀 테스트(`testDemucsStftNative`)는 호스트 `c++` 컴파일러를 쓴다.

## 코드 지도

`app/src/main/java/com/bandmr/app/` 기준.

| 경로 | 담당 |
|---|---|
| `audio/` | AudioTrackEngine, SourceWavPlayer, StemMixPlayer, PlayerController, MixCache, DSP·WAV·파형, BeatGrid·QueuedBeatClock |
| `io/` | FilePromote, CacheStorage, SourceFiles |
| `separation/` | 모델 관리(`ModelManager`, `ModelDownload`), MixCache 입력 분리, Hexagon 런타임 추출(`HexagonRuntime`), StemFiles, SeparationCommit, SepBus |
| `rhythm/` | Beat This! 모델 관리(`BeatModelManager`), 박자 분석(`BeatAnalyzer`, `RhythmAnalysis`) |
| `chords/` | BTC 170종 코드 모델 관리(`ChordModelManager`), 코드 분석(`ChordAnalyzer`, `ChordAnalysis`), 코드 이론·키 추정·카포 추천(`ChordTheory`, `KeyEstimator`), 6현 기타 운지표(`GuitarVoicings`), 마디 정렬(`ChordAlignment`) |
| `tuner/` | FFT 가속 MPM 피치 검출(`PitchDetector`), 음정·프리셋·커스텀 직렬화(`TunerTheory`), 스무딩·정음 홀드(`TunerSmoother`), 기준음 재생(`ReferenceTonePlayer`), `TunerEngine` |
| `playback/` | PlaybackService, MediaSession·알림, SkipButton 공통 정의 |
| `export/` | 믹스·스템 WAV 저장, writeMixWav |
| `transfer/` | BackgroundTransfers(앱 밖 지속 작업 수), TransferService(작업 FGS·알림) |
| `youtube/` | NewPipeExtractor → 원본 파일 → Song → MixCache |
| `data/`, `ui/` | Room·DataStore, 라이브러리·플레이어·튜너·설정 |

모델 변환과 AI OFF 제거 평가는 [tools/README.md](tools/README.md), 라이선스는 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

## 패키징·화면

- ABI는 `arm64-v8a`만. `material-icons-extended`는 추가하지 않고 필요한 아이콘은 벡터 리소스로 둔다.
- Android 네이티브 빌드는 `arm64-v8a` 기본 명령어 집합을 사용한다. 선택적 ARM 명령어를 전역 컴파일 옵션으로 강제하면 지원 기기에서도 분리 중 앱이 종료될 수 있다.
- R8을 켜면 NewPipeExtractor/rhino keep 규칙이 필요하다.
- 첫 프레임 전에 테마는 `startupDesign()`, 곡 목록은 `librarySongs()`, 목록 정렬은 `librarySortState`로 읽는다.
- 라이브러리 정렬은 `sortedSongs`가 화면에서 한다. DAO는 최근 추가순으로 주고, 이름이 같은 곡은 그 순서를 유지한다. 곡을 추가하면 `newestId`의 곡이 목록에 나타난 뒤 그 자리로 스크롤한다(최신순이 아니면 맨 위가 아니다). 이름을 바꾼 곡도 새 이름이 목록에 반영된 뒤 자리가 바뀌었으면 따라간다. 판정은 `revealIndex`가 하며, 검색·필터에 가려진 곡은 따라가지 않는다.
- `MainActivity`는 `singleTask`다. 공유(`ACTION_SEND`)는 `savedInstanceState == null`인 `onCreate`와 `onNewIntent`에서만 받고 `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY`는 버린다. 되살아난 액티비티가 받으면 같은 영상을 다시 추가한다.
- 공유받은 글은 `YouTubeUrl.linkInSharedText`로 주소 꼴의 링크만 고른 뒤 `YouTubeImport.start`에 넘긴다. 추가는 화면이 앞에 있을 때 시작한다(FGS 시작 조건).
- 라이브러리 목록은 `librarySongState`를 구독한다. Room 관찰은 `appScope`에서 계속해 화면 밖의 추가·삭제·분리 상태 변경도 반영한다.
- 시작 화면은 `setSplashScreenTheme(Theme.BandMR.*)`로 설정한다. 기존 스타일 이름을 유지하고 배경색은 `Theme.kt`와 맞춘다. 아이콘은 따로 지정하지 않는다.
- 시스템 바 아이콘은 `SideEffect`에서 앱 테마로 재설정한다. 구성 변경 시에도 적용해야 한다.
- 설정의 라이선스 화면은 빌드가 assets로 복사한 루트 `THIRD_PARTY_NOTICES.md`·`LICENSE`를 읽는다. 고지는 루트 문서만 고치고 앱 안에 사본을 두지 않는다.

## 재생

- AI OFF는 MixCache WAV만 재생한다. 압축 원본의 직접 스트리밍은 금지한다.
- 종료는 `PlayerController.release()`로 모은다. 싱글턴 코루틴 스코프는 취소하지 않는다. 홈 이동은 종료가 아니다.
- 해제 시 `releaseEpoch`를 올려 열린 화면의 엔진 재준비를 알린다.
- 알림·잠금화면·블루투스 명령은 `setPlaying(Boolean)`. 토글은 화면의 `playPause()`만 사용한다.
- 재생 FGS는 `setPlaying`의 재생 의도 시점에 시작한다. `isPlaying` 관찰로 기동하지 않는다.
- 일시정지해도 FGS를 바로 내리지 않는다(바로 내리면 1분 뒤 시스템이 서비스를 정리해 카드·이어폰 재개가 끊긴다). 일시정지이고 `pendingPlayback`도 없는 상태가 10분 이어지면 알림과 서비스만 끝내고 플레이어는 해제하지 않는다. 알림·미디어 카드의 재개는 FGS 승격 뒤에 포커스를 요청한다.
- One UI는 일시정지 1분 뒤 알림창의 미디어 카드를 스스로 숨기고 빠른 설정창에는 남긴다. 앱 결함으로 보고 고치지 않는다.
- `startForegroundService`로 온 기동(action 없음)은 제목이 비어 곧 종료할 때도 먼저 `startForeground`를 호출한다.
- 자연 종료는 큐에 쓴 PCM을 재생한 뒤 알린다. 곡끝 콜백은 실행 시점에 `released`와 재시작 여부를 확인한다. `released`는 `release()`에서만 세운다.
- 알림 종료는 제목·재생 상태 양쪽 변경에서 판정하고, 서비스 종료 요청 전에 `PlaybackService.stopping`을 세워 재등록을 막는다.
- `StemMixPlayer.renderChunk`는 양수를 반환한다. 입력이 없으면 무음, 닫힌 리더 예외는 스템별로 처리한다.
- 엔진은 `renderChunk`의 0을 곡 끝으로 보고 랩·종료하고, 음수는 읽기 실패로 보고 랩 없이 종료한다. A-B 시작점에서 0이 나와도 종료한다(같은 지점으로 되돌아가 무한 반복하지 않게 한다).
- `ensureLoaded`는 `separatedTier`·`stemsDir` 변경 시 믹서를 다시 연다. 게인·키·배속은 setter로 적용한다.
- 플레이어의 위치·길이는 `loadedSongId == songId`일 때만 컨트롤러에서 읽고, `ensureLoaded`·캐시 준비 완료의 `loadEpoch`로 재동기화한다(같은 제목 곡 전환 시 알림 세션도 함께 갱신한다).
- 화면 편집값은 곡을 처음 열 때 저장값으로 초기화한다. 같은 곡의 엔진 재준비는 현재 편집값을 유지한다.
- 플레이어의 곡 로딩과 실제 곡 부재를 구분한다. 곡 부재는 안내와 라이브러리 이동을 제공하고, 처음 읽은 목록 캐시를 편집값 초기화에 재사용하지 않는다.
- A-B 반복은 오디오 스레드에서 처리한다. B까지 큐에 쓴 샘플을 보존하고 다음 청크를 A부터 이어 쓴다. 곡 전환은 `setLoop(..., apply=false)` 후 새 엔진에 적용한다.
- write 후 트랙 재시작은 `stateLock` 안에서 `isPlaying`을 확인해 pause와 직렬화한다.
- pause·시크·`stopEngine`은 `discardQueuedOutput`으로 큐를 버리고 `outputEpoch`를 올린다. 락 밖에서 렌더한 청크는 에포크가 바뀌었으면 쓰지 않는다. pause의 flush만 따로 제거하지 않는다. 현재 최대 버퍼만큼의 위치 스킵은 허용된 동작이다.
- 배속은 `AudioTrack.setPlaybackParams(speed, pitch=1)`로만 적용하고 시크·재개 때 다시 건다.

## DSP

- 시크는 `processorsDirty`만 세운다. 오디오 스레드가 `framePos`·곡끝 판정·렌더 전에 제자리 리셋한다. UI 스레드에서 DSP를 리셋하지 않는다.
- 체인 객체 교체는 muteMask 변경 시에만 한다. `chain`은 `@Volatile`을 유지한다.
- `SpectralStage.reset()`은 크기·스펙트럼·통계 링과 OLA까지 비운다. 리셋 출력은 새 체인 출력과 같아야 한다.
- 스펙트럼 단계의 지연은 리셋 직후 `DspChain.latencyFrames` 길이의 고정 무음으로 둔다. 청크 끝을 무음으로 채우지 않으며, 전체 출력은 청크 크기와 무관해야 한다.
- AI OFF 재생은 `latencyFrames`만큼 앞서 읽어 출력을 재생 위치에 맞춘다. 시크·마스크 변경 뒤에는 `prerollFrames` 앞의 홉 격자에서 다시 채운다. 같은 위치의 출력은 시크 경로와 무관하게 같아야 한다.
- 원본 믹스 내보내기는 지연 무음을 버리고 `drain`으로 꼬리를 받아 원본과 길이·위치를 맞춘다. 재생 출력과 바이트가 같아야 하므로, 곡 끝 뒤에는 피치 시프터를 거치지 않은 무음을 체인에 넣는다.
- AI OFF 제거는 빈마다 실수 게인 하나를 좌우에 똑같이 건다. 대역별 창·세기를 바꾸면 [기준 구현](tools/ai_off_dsp_reference.py)과 `DspChainReferenceTest` 기준값을 함께 고치고, MUSDB18 발췌 평가에서 나빠지지 않았는지 확인한다.
- AI OFF 경로에는 데이터로 학습한 가중치·조회표를 싣지 않는다. MUSDB18은 평가·조정에만 쓴다(트랙 대부분이 비상업 조건).
- 0반음 피치는 패스스루. 기본 형식은 interleaved stereo PCM16이며 모노는 `chCount=1`을 처리한다.
- WAV·FOURCC는 little-endian. 파이프라인과 ms↔프레임 수학은 `PIPELINE_SAMPLE_RATE`(44.1kHz) 고정이며 불일치 스템은 제외한다.

## 메트로놈·BPM

- 클릭은 `renderChunk` 뒤 출력 PCM에 섞는다. 결과는 청크 경계와 무관해야 하며, 내보내기에는 넣지 않는다.
- 서브비트 분할(`1` 정박·`2` 8분·`3` 셋잇단·`4` 16분)은 본곡 클릭에만 적용하고 카운트인과 시각화는 정박을 유지한다. AI 분석 박은 인접 박 구간을 선형 등분하되 대표 간격 1.45배 초과(브레이크·무음)나 클릭 겹침 미만 구간은 등분을 생략한다.
- 키가 0반음이 아니면 소리가 `PitchShifter.latencyFrames`만큼 늦게 나온다. 클릭·카운트인·`QueuedBeatClock`에 넘기는 위치를 같은 만큼 늦춰 들리는 박에 맞춘다. `framePos`와 카운트인 길이는 바꾸지 않는다.
- 카운트인이 켜져 있으면 정지·일시정지 상태에서 재생을 시작할 때마다 카운트인을 한다(일반 일시정지→재개 포함). 재생 중 시크, A-B 반복 전환, 재생 중 엔진 교체(`play(withCountIn = false)`)에는 하지 않는다.
- 박 바로 뒤(`countInSnapFrames` 안)에서 시작하는 카운트인은 그 박을 곡이 들어오는 박으로 보고 한 박 앞에서 센다. 그 박까지 세면 마지막 클릭이 곡 시작에 걸려 잘리거나 빠진다. 이 여유는 피치 지연과 클릭 길이를 합친 값보다 작게 줄이지 않는다.
- 카운트인 동안 `framePos`는 목표 위치에 머문다. 카운트인이 들리는 중의 일시정지는 목표 위치로 되돌린다.
- 화면 표시와 들리는 위치(`audibleFrame`)는 `QueuedBeatClock`이 `playbackHead`를 곡 프레임으로 되돌려 구한다. 큐를 버리거나 트랙을 멈추는 곳에서 함께 비운다. `framePos`는 큐에 쓴 위치라 재생 중에는 그만큼 앞서므로, 귀로 맞춘 기준 박은 `audibleFrame`으로 기록한다.
- `playbackHead`는 믹서 주기·타임스트레처(Sonic) 버스트마다 오르는 불규칙한 계단식 값이라 화면용 위치(시각화·카운트인 숫자·`audibleFrame`)는 `QueuedBeatClock.displayAt`으로 경과 시간 × 샘플레이트 × 배속만큼 연속 전진하면서 실제 헤드와의 차이를 속도 변화 제한(1차 보정)으로 완만하게 수렴한다(외삽 중에는 뒤로 가지 않고, 정체 상한과 큐에 쓴 구간 끝까지만; 실제 헤드가 먼저 경계를 넘어도 표시 시계가 지날 때까지 이전 스팬을 유지한다). 출력 속도가 없으면 외삽하지 않은 실제 헤드 위치를 쓰며, 일시정지의 카운트인 판정처럼 정확한 프레임 경계가 필요한 곳은 외삽하지 않은 `at`을 쓴다.
- 분석된 박 바깥의 위상과 카운트인은 같은 분석 박에서 같은 간격으로 이어 센다. 첫 박 앞은 첫 박 주변의 정상 간격 평균(`leadInPeriod`), 마지막 박 뒤는 대표 BPM 간격이다. 둘이 다른 간격을 쓰면 긴 인트로에서 카운트인이 끝나는 순간 시각화가 튄다.
- 마디 첫 박은 모델의 `downbeat_logits`로 정한다. 다운비트는 가장 가까운 박으로 옮겨 저장하고, 마디 길이는 가장 흔한 다운비트 간격으로 두며, 다운비트마다 마디 위치를 다시 맞춘다. 다운비트가 없는 분석(v6 이전 저장분)과 수동 BPM은 첫 박부터 4박씩 센다.
- 자동 분석의 대표 BPM은 구간 길이 가중 중앙값으로 구하고, 30초 청크 2배속 옥타브 플립·중복 피크(대표 간격의 0.65배 미만)는 `BeatAnalyzer`와 `BeatGrid.fromPositions`에서 위상·다운비트 기반 DP로 정리한다. 정리 대상은 이웃 간격과 합쳐 한 박(±15%)이 되거나, 홀로 떨어졌거나, 한 마디(대표 간격 4박, `FAST_RUN_MIN_BEATS`)보다 짧게 끝나는 묶음에 든 짧은 간격이다. 셋잇단·실제로 빨라진 구간처럼 짧은 간격이 한 마디 넘게 이어지는 곳은 솎지 않는다. 묶음 길이 조건을 빼면 한 박 안에 여러 번 잡힌 피크가 그대로 남는다. 카운트인 간격은 주변 정상 간격 평균을 쓰며 2배속·누락 간격은 제외한다.
- 0.1.24·0.1.25에서 측정한 저장분에는 한 박 안에 여러 번 잡힌 피크나 2배속 구간 안의 중복 피크가 남아 있을 수 있다. `fromPositions`의 재정리가 이를 걸러 내므로 저장분이 이미 정리됐다는 이유로 제거하지 않는다. 로짓 가중과 이 경로는 `BeatGridTest`가 고정한다.
- 시각화는 마디 박 수를 `BeatGrid.barBeats`로 받아 그린다. 4박을 가정하지 않으며, 멈춰 있을 때도 같은 칸 수를 그린다. 진자 방향은 마디 위치가 아니라 `oddBeat`로 정한다(홀수 박 마디에서 튀지 않게). 카운트인의 `oddBeat`도 곡의 박 번호에서 거꾸로 세어 본곡과 이어지게 한다(카운트인 첫 클릭부터 따로 세면 본곡으로 넘어갈 때 진자가 반대편으로 튄다).
- 메트로놈 설정은 `PlayerController.lastMetronome`에 두고 새 엔진마다 `configureMetronome`으로 적용한다. `release()`에서 지우지 않는다. Room 응답 전 로딩 상태(`RhythmLoadState.Loading`)에서는 기본값을 엔진에 덮어쓰지 않는다.
- 메트로놈 페이지의 카운트인 숫자는 BPM 표시 자리(`TempoLabel`)에 보여 준다. 시각화 위에 겹치거나 시각화 너비를 줄여 자리를 만들지 않는다. BPM 글자는 숨기기만 하고 자리를 지켜 높이가 바뀌지 않게 한다.
- 플레이어 하단의 구간 반복·메트로놈·카운트인은 `HorizontalPager`로 전환한다. 메트로놈·카운트인 상태 관찰과 `setMetronome` 반영, 다이얼로그·권한 요청은 페이저 바깥(`TransportToolDeck` 안 `rememberRhythmControlState`)에 두어 다른 페이지에서도 설정 반영이 끊기지 않고 200ms 위치 갱신과 분리되게 한다.
- 메트로놈 시각화의 프레임 루프(`RhythmVisual`)는 클릭이 켜져 있거나 카운트인이 남아 있는 동안에만 돈다. 클릭이 꺼져 있으면 카운트인이 끝난 뒤 멈춘다(그릴 것이 없는데 곡 끝까지 프레임마다 엔진 락을 잡지 않게). 클릭 켜짐 여부를 `LaunchedEffect` 키에서 빼면 재생 중에 클릭을 켰을 때 루프가 다시 시작되지 않는다.
- BPM 측정은 `SeparationService.measureTempo`에서 분리와 같은 Job 슬롯으로 직렬화한다(`SepTask.TEMPO`). 분리 경로(`run`)에 측정 분기를 넣지 않고, 실패는 `SepState.Error`가 아닌 `RhythmAnalysis.status`로 알린다. 손상·0프레임 입력 WAV는 `InvalidInputWavException`으로 감지해 `MixCache.delete`로 정리하며, 측정이 끝나면 직전 분리의 `SepState.Error`를 되돌려 놓는다.
- 측정 성공은 수동 BPM을 지운다. 실패·취소는 이전 분석 결과와 수동 BPM을 보존한다.

## 튜너

- 상단바 `튜너` 텍스트 버튼으로 라이브러리·플레이어·설정에서 독립 화면(`tuner`)을 연다. 진입 시 재생 중인 MR을 일시정지(`setPlaying(false)`)하고, 화면 표시 중에는 `keepScreenOn`을 유지한다.
- `RECORD_AUDIO`는 튜너 화면 진입 시에만 런타임 요청한다. 권한이 없어도 기준음 재생은 동작하며, `ON_PAUSE`·화면 이탈 시 `TunerEngine.stop()`으로 `AudioRecord`와 기준음 재생을 즉시 해제한다.
- 피치 검출은 `PitchDetector`의 FFT 가속 MPM(NSDF, 4096샘플 창)으로 5현 베이스 B0(30.9Hz)까지 대응한다. `AudioRecord`는 `UNPROCESSED → VOICE_RECOGNITION → MIC`, `48kHz → 44.1kHz` 순으로 연다.
- 기준음·정음 완료 차임 재생 중에는 `muteMicUntilMs` 동안 마이크 입력을 무시하고 링 버퍼를 비워 스피커 피드백을 막는다.
- 커스텀 튜닝은 외부 직렬화 라이브러리 없이 `CustomTuningCodec`으로 DataStore에 저장한다. `TunerEngine.updateConfig`는 `preset.id`뿐 아니라 `preset.strings` 변경도 감지해 스무더와 완료 상태를 초기화하며, 현재 선택된 커스텀 튜닝 삭제 시 크로매틱으로 되돌린다.

## 파일·캐시

- 내부 산출물 승격은 `FilePromote`를 사용한다. 복사 실패 시 목적지를 지우며, 분리 중 기존 정식 스템을 먼저 지우지 않는다.
- MixCache는 디코딩을 `.part`의 WavWriter에 직접 쓰는 1패스. close 후 승격하고, 0프레임은 거부한다.
- 열 수 없거나 길이가 0인 캐시는 `MixCache.delete`로 WAV·peaks를 함께 버린다.
- 캐시 표시 용량·버튼·삭제 대상은 `CacheStorage.clearable*`로 맞춘다. 집계·삭제는 같은 술어를 쓰고, 일반 정리에서 작업 중 `.part/.tmp`를 제외한다.
- 앱 시작 때 재생 캐시를 일괄 생성하지 않는다. 캐시는 곡 추가 때 만들고, 없으면 재생·분리·내보내기·파형이 그 자리에서 만든다.
- 로컬 곡 추가는 `LocalImportTasks`(`appScope`)에서 실행한다. 디코딩에 성공한 뒤에만 행 삽입과 캐시 승격을 한 트랜잭션으로 공개하고, 실패하면 행·캐시·이번에 얻은 URI 권한을 되돌린다.
- 곡 삭제는 같은 URI를 쓰는 다른 곡이 없을 때만 `content://` 영구 읽기 권한을 반납한다. 판정·반납·행 삭제는 `songRegistrationMutex` 안에서 해 같은 파일을 다시 등록하는 임포트와 겹치지 않게 한다. 이 잠금 안에서 `deleteSong`을 부르지 않는다(재진입 불가).
- 로컬·유튜브 임포트는 `Locator.startupCleanup` 뒤에 시작한다. 시작 정리는 남아 있는 `local-mix-*.part`를 전부 지우므로, 그 전에 임포트 임시 파일을 만들지 않는다.
- 재생 캐시 비우기는 기존 재생 준비에 디코딩 취소를 전달하고 종료한 뒤 삭제한다. 일반 재생 해제는 완료 콜백만 무효화하며, 곡 추가·내보내기가 요청한 캐시 생성은 일괄 차단하지 않는다.
- 전체 스템 삭제는 분리를 취소하고 `withStemMutation` 안에서 `.part` 포함 삭제(`includeInFlight`)와 DB 해제를 함께 수행한다.
- 스템 경로는 `StemFiles`로 통일한다. 분리·고아 정리·용량 집계·삭제에서 별도로 조합하지 않는다.
- 파형 `.peaks`는 FilePromote 대상에서 제외한다. 막대 수·원본 크기 불일치나 손상 시 재계산하며 표시용 파일 오류는 전파하지 않는다.
- 파형 상태는 songId로 remember한다. 준비 상태 변화로 비우지 않으며, 캐시가 없으면 `MixCache.prepare`로 만든 뒤 읽는다.

## 분리·유튜브

- 분리·내보내기 입력은 MixCache WAV. 별도 raw 디코딩을 만들지 않는다.
- ONNX의 `OrtSession`과 GGUF 모델의 ggml 엔진은 분리 시도마다 열고 닫는다. 세션·엔진을 캐시하지 않는다.
- AI 분리는 설정(`gpuAcceleration`, 기본 켜짐)이 켜져 있으면 GPU로만, 꺼져 있으면 CPU로만 한다. 초기화·추론 오류나 비유한 출력(NaN/Inf) 시 GPU 세션이나 엔진을 닫고 부분 파일을 지운 뒤 `GpuSeparationException`의 안내로 끝낸다. CPU나 다른 GPU 방식으로 자동으로 넘기지 않으며, 사용자가 설정을 바꿔 고른다. 사용자 취소(`CancellationException`)와 WAV 입출력 오류는 GPU 실패로 바꾸지 않는다.
- GPU 방식은 설정(`GpuMethod`, 기본 Vulkan)으로 고른다. Vulkan이면 ONNX 모델은 WebGPU, GGUF 모델은 ggml Vulkan을 쓴다. OpenCL이면 `ModelRuntime.openCl`인 모델(BS-Roformer)만 ggml OpenCL로 분리하고, Hexagon NPU이면 `ModelRuntime.hexagon`인 모델(BS-Roformer)만 ggml Hexagon으로 분리한다. 나머지는 입력을 준비하기 전에 `gpuMethodBlocker`의 안내로 끝낸다. 방식에 따른 속도 차이는 앱이 판단해 바꾸지 않는다(SM-S931N의 BS-Roformer는 구간당 Hexagon `OPLOWER=0` 약 2.6초, OpenCL 약 3.3초·후반 8.5초, Vulkan 약 12.2초).
- 설정에서 OpenCL은 `GgufNativeLibrary.openClAvailable`, Hexagon NPU는 `GgufNativeLibrary.hexagonAvailable`로 확인하고, 쓸 수 없는 기기에서는 선택을 바꾸지 않는다. 퀄컴 칩셋(`isAdrenoSoc`)이 아니면 OpenCL·FastRPC 드라이버를 열지 않는다. Hexagon 가용성 확인은 DSP 세션을 열지 않고 `htpdrv_get_arch`로 실제 아키텍처 번호(`73..85`)만 조회해 APK `assets/htp/`의 번들과 대조한다(v73 미만 구형 퀄컴 기기를 v73으로 클램프하는 `ggml_backend_hexagon_reg()` 오탐 방지).
- Hexagon NPU 빌드는 `HEXAGON_SDK_ROOT`가 있는 환경(Linux x86_64 CI 등)에서만 `GGML_HEXAGON=ON`으로 활성화한다(macOS 로컬 빌드는 `OFF` 유지). 빌드된 `libggml-htp-v{73,75,79,81,85}.so`는 APK `assets/htp/`에 번들하고 분리 직전 `HexagonRuntime.ensureExtracted`가 기기 아키텍처에 맞는 1종만 `filesDir/htp/`로 추출한다(`GGML_HEXAGON_LIBHTP_DIR`). `BandMrApp.onCreate`의 `GGML_HEXAGON_OPLOWER=0`을 빼지 않는다(`OPLOWER=1`은 실제 곡에서 드럼 등 일부 스템 SNR이 27 dB대까지 저하; 실측은 [이슈 #32 기록](docs/issue-32-hexagon-npu-poc.md)). 매니페스트의 `libcdsprpc.so` `uses-native-library`를 빼면 앱에서 FastRPC 드라이버를 열 수 없다. 또한 `GGML_HEXAGON=ON` 빌드에서는 `app/src/main/cpp/patches/ggml-hexagon-power-release.patch`를 빼지 않는다(미적용 시 분리 종료 후에도 CDSP가 `BURST` + `sleep_disable=TRUE`로 유지되어 유휴 발열·배터리 소모가 이어진다).
- GGUF는 GPU 시도 마커(`gpuAttemptMarkerFile`)를 기록한 뒤 GPU 백엔드를 초기화한다. 크래시로 남은 마커는 앱 시작 정리(`BandMrApp.cleanUpStaleFiles`)에서 소비해 GPU 설정을 끄며, `SeparationService.run`은 `startupCleanup.await()` 뒤에 설정을 읽고 분리를 시작한다. CPU 모드에서는 ggml CPU 백엔드를 직접 연다.
- `OpenGgufBackend(kGgufBackendVulkan)`은 `ggml_backend_vk_init` 전에 물리 GPU의 Vulkan 1.2와 `timelineSemaphore` 지원을 확인한다. 현재 핀된 ggml은 로더 버전만 봐서 Vulkan 1.1 기기(Adreno 650 등)에서 SIGSEGV가 난다.
- `BandMrApp.onCreate`의 `GGML_VK_MAX_NODES_PER_SUBMIT=20`(ggml 기본 100)을 빼지 않는다. ggml Vulkan은 엔진을 연 뒤 첫 추론을 노드 수로만 나눠 제출하는데, 기본값이면 SM-S931N에서 BS-Roformer 첫 구간이 `ErrorDeviceLost`로 끝난다. Demucs GGUF의 속도와 출력은 두 값에서 같다.
- ggml 백엔드는 `OpenGgufBackend`로 하나만 직접 연다. `ggml_backend_init_by_type` 같은 전역 레지스트리 함수는 등록된 백엔드를 모두 조회해 Vulkan만 쓸 때도 OpenCL 드라이버를 건드리므로 쓰지 않는다.
- `libOpenCL.so`는 링크 의존성으로 두지 않고 `opencl/cl_loader.cpp`가 런타임에 연다. 링크 의존성으로 두면 OpenCL이 없는 기기에서 JNI 라이브러리 전체가 로드되지 않는다. ggml이 새 OpenCL 함수를 쓰면 링크 오류가 나므로 `cl_functions.def`에 추가한다. OpenCL 2.0 드라이버에 없는 함수는 ggml이 그 드라이버에서 부르지 않거나 오류 반환을 처리하는지 확인한 뒤 `CL_FN_OPTIONAL`로 둔다. 매니페스트의 `uses-native-library`를 빼면 앱에서 드라이버를 열 수 없다.
- ggml-opencl은 커널 빌드 실패 등에서 `exit(1)`을 부른다. 링커 옵션 `--wrap=exit`와 `__wrap_exit`이 이를 예외로 바꿔 분리 오류로 끝나게 하므로 빼지 않는다. 빼면 앱이 말없이 종료된다.
- BS-Roformer `MaskEstimator`의 `band_in` 사전 연속화는 `backend_kind_ != kGgufBackendOpenCl` 분기를 유지한다. OpenCL에서 연속화하면 372개 `mlp.0` 행렬곱에 Adreno `adreno_xmem`이 발동해 속도가 느려지고 출력 오차가 생긴다.
- BS-Roformer `BuildTransformersGraph`의 Flash Attention 입력(`Q/K/V`) 연속화는 `backend_kind_ == kGgufBackendVulkan` 분기를 유지한다. Vulkan에서 0-bit 무손실로 FA 커널을 크게 단축하며(`CanSplitQkvWeight == false` 폴백의 기존 `V` 연속화와 중복하지 않는다), Hexagon에서는 `backend_kind_ == kGgufBackendHexagon` 분기로 `K/V`만 `ggml_cast(..., GGML_TYPE_F16)` 단일 변환(`Q` 직접 뷰 유지; HTP FA는 F32 `K/V` 미지원)을 유지하고 OpenCL·CPU 그래프는 그대로 둔다. 상세 실측은 [이슈 #28 기록](docs/issue-28-bs-roformer-vulkan-fa.md)·[이슈 #32 기록](docs/issue-32-hexagon-npu-poc.md).
- `app/src/main/cpp/CMakeLists.txt`의 `GGML_LLAMAFILE=ON`을 유지한다. 선택적 ARM ISA 플래그 없이 `arm64-v8a` 기본 NEON `tinyBLAS`(FP32 누산) 경로로 CPU 모드 분리를 크게 단축한다. 상세 실측은 [추론 최적화 기록](docs/issue-22-inference-optimization.md).
- OpenCL 커널 캐시는 `codeCacheDir/opencl-kernels`에 둔다(`GGML_OPENCL_KERNEL_CACHE_DIR`). 캐시가 없으면 엔진을 열 때마다 커널을 30초가량 다시 컴파일한다.
- ggml OpenCL은 컨텍스트·커널·사전 할당 버퍼를 프로세스가 끝날 때까지 쥐고 있고 해제하는 API가 없다. OpenCL로 분리한 뒤 엔진을 닫아도 GPU 메모리가 남는다(SM-S931N 약 436MB, Vulkan은 약 26MB). 엔진을 닫는 코드의 결함으로 보고 고치지 않는다.
- 양자화(Q8_0) GGUF는 ggml Vulkan에서 값이 유한한 채로 출력이 깨지고(NaN/Inf 검사에 걸리지 않음), ggml OpenCL에서도 FP16보다 25~30% 느리다(SM-S931N의 BS-Roformer). OpenCL 전용으로도 Q8_0으로 바꾸지 않고 FP16을 유지한다. 측정과 원인은 [벤치마크 문서](docs/onnx-gguf-runtime-benchmark.md) 8장.
- 추론은 `Tier.segmentSamples` 고정 shape, 마지막 청크는 0 패딩. 동적 축은 사용하지 않는다.
- ONNX와 GGUF의 PCM 변환·오버랩·WAV 기록은 `separateStemChunks`를 사용한다. 읽은 프레임이 없거나 추론 출력의 샘플 수가 다르거나 비유한 값이 있으면 결과를 확정하지 않는다.
- 분리 WakeLock은 구간 진행 콜백마다 다시 잡아 만료를 미룬다. BS-Roformer CPU 분리는 긴 곡에서 한 시간을 넘긴다.
- 취소는 `currentCoroutineContext()[Job]`으로 판정한다. 새 분리는 이전 Job을 join한 뒤 시작한다.
- 입력 디코딩은 출력 유무와 무관하게 반복마다 취소를 확인하고, 캐시 승격 전에도 다시 확인한다. `MixCache.prepare`의 취소 확인은 `checkCancelled`로 전달한다.
- 마지막 추론 후·결과 반환 전에도 취소를 확인한다. 승격·DB 갱신은 `commitSeparation`의 짧은 `NonCancellable` 구간에서 확정한다. 추론 전체를 감싸지 않는다.
- `SepBus`는 마지막 시도의 진행·오류만 담고, 완료 여부는 `Song.isSeparated`로 판단한다.
- 모델 다운로드는 Range 이어받기. `.tmp`는 네트워크 실패 시 보존하고 무결성 실패 시 삭제한다.
- 같은 유튜브 영상도 키·배속을 따로 설정할 수 있게 매번 새 Song으로 등록한다. 중복 등록은 의도된 기능이며, 버그 수정 명목으로 기존 행 재사용이나 중복 차단으로 바꾸지 않는다.
- 유튜브 원본 경로는 `SourceFiles`로 통일한다. 원본 파일은 있으면 재사용하고 없으면 다시 받는다. 같은 영상의 DB 행이 있다는 이유로 다운로드 경로를 건너뛰지 않는다.
- 길이 미상 다운로드도 수신 중 연결 오류는 실패로 처리해 부분 파일을 버린다. 정상 EOF·전량 수신과 수신 완료 후 입력 close 예외를 구분한다.
- 유튜브 추가 실패·취소 시 이번 신규 행과 캐시만 롤백한다. 기존 곡·설정·캐시는 보존하고, 완성된 다운로드 원본은 재시도용으로 남긴다.
- 유튜브 작업은 `importMutex`로 정리까지 직렬화하고 작업별 임시 파일을 사용한다. 늦은 상태 콜백은 현재 활성 Job만 허용한다.
- 시작 상태 `Resolving`은 Job 등록 후 `next.start()` 전에 발행한다. 대기 UI 누락과 즉시 실패 상태 덮어쓰기를 막는다.
- 유튜브 임포트·모델 다운로드·내보내기는 `appScope`에서 실행하고 `BackgroundTransfers.keepAlive`로 감싼다. 실행 중에는 `TransferService`(dataSync FGS)가 프로세스 동결을 막고, 작업 수가 0이 되면 스스로 멈춘다. FGS 시작은 화면 조작 시점(포그라운드)에 해야 하므로 백그라운드에서 새로 시작하는 작업에 의존하지 않는다.

## 데이터·내보내기·모델

- Song 저장은 컬럼별 UPDATE만 사용한다. `get → copy → update`는 금지한다.
- 곡 이름 변경은 `renameSong`으로 한다. 로드된 곡이면 `PlayerController.renameCurrent`로 알림·잠금화면 제목도 바꾼다(엔진을 다시 열지 않는 `ensureLoaded`는 제목을 갱신하지 않는다).
- 볼륨 기준은 `stemGainsPacked`. AI ON 게인과 AI OFF 체크·muteMask는 `Stem` 변환 함수로 파생한다. DB의 muteMask 컬럼은 v4 스키마 유지용이며 읽거나 쓰지 않는다.
- AI 분리 믹서의 원터치 Mute(기억 볼륨)·복수 Solo는 DB 스키마를 늘리지 않고 `StemMixState`와 `PlayerController` 세션 상태(`SessionStemMix`)로 관리한다. 실제 재생·내보내기 게인은 `effectiveLevelsPacked`로 파생하고, AI OFF·4스템 전환에서는 숨겨진 스템 솔로가 전체를 음소거하지 않도록 `activeSoloMask`·`pruneSolo`로 거른다. 4스템 믹서의 초기화 버튼 활성화는 화면에 보이는 스템 기준으로 판정한다.
- 배포된 릴리스의 DB는 v4(v0.1.20 이하), v7(v0.1.21~v0.1.31), v8(v0.1.32~v0.1.39), v9(v0.1.40 이상)이며, 현재 스키마는 v9이다(4→5 `song_rhythm`, 5→6 `analyzedModel`, 6→7 `downbeatPositions`, 7→8 `subdivision`, 8→9 `song_chords`). 스키마를 바꾸면 9→10부터 마이그레이션을 추가하고 기존 단계는 지우거나 합치지 않는다. `fallbackToDestructiveMigration`이 걸려 있어 누락하면 사용자 라이브러리가 지워진다.
- 믹스 내보내기는 전체 곡·원곡 템포. 볼륨·키만 적용하고 배속·A-B는 제외한다. 피치는 `PitchShifter.renderTo`를 공유한다. 스템 개별 내보내기는 분리 WAV를 그대로 복사한다.
- 저장 문서 MIME은 `Exporter.WAV_MIME`(`audio/x-wav`)을 쓴다. `audio/wav`는 `.wav`와 연결되지 않아 같은 이름 저장 시 `….wav (1)`이 되고 오디오로 인식되지 않는다.
- `writeMixWav`는 저장마다 고유 임시 WAV를 쓰며, close·취소 확인 후 목적지로 복사한다.
- 스템 개별 저장은 열기·복사·close 실패 시 현재 문서만 삭제하고 앞서 완료한 파일은 보존한다. 성공 개수는 close 후 올린다. 입력 스템은 저장 시작 때 모두 열어, 저장 중 재분리가 확정돼도 한 분리 결과만 저장한다.
- `ModelConfig.stemOrder`는 `Tier.stemOrder`와 일치시킨다. 모델 규격·경로는 ModelCatalog/Tier를 기준으로 한다.
- 모델 재업로드 시 `ModelCatalog.kt`·`BeatModels.kt`·`ChordModels.kt`의 SHA-256 핀을 갱신한다. [라이선스 고지](THIRD_PARTY_NOTICES.md)는 유지한다.
- BPM 모델(`small0`, `final0`, 공용 `logmel.onnx`)과 코드 분석 모델(`chordmini_btc_170.onnx`, 앙상블 보조 `chord_cnn_lstm.onnx`)도 APK에 번들하지 않고 `model-v4`에서 SHA-256 검증으로 내려받는다. 공용 `logmel.onnx`는 첫 BPM 모델 다운로드 시 함께 받아 공유하고 마지막 BPM 모델 삭제 시 함께 지운다. 코드 앙상블(`ChordModel.ENSEMBLE`)은 `chordmini_btc_170.onnx`를 `BTC_LARGE`와 공유하고 보조 `chord_cnn_lstm.onnx`를 함께 내려받으며, 앙상블 삭제 시 보조 모델만 지우고 `BTC_LARGE`는 유지한다. 반대로 `BTC_LARGE` 삭제 시에는 고아 파일이 남지 않게 보조 모델도 함께 정리한다.
- 코드 분석은 재생 중 실시간 추론하지 않고 `SeparationService.analyzeChords`(`SepTask.CHORDS`)로 1회 사전 분석해 `song_chords`에 캐싱한다. 설정(`SettingsStore.chordModel`)에서 BTC 170종 단독 또는 `BTC + Chord-CNN-LSTM 5-Fold` 앙상블(슬래시 코드 포함)을 선택한다. 슬래시 베이스는 `ChordSymbol.encodeId`와 `ChordSegmentsCodec` v2로 직렬화하므로 DB 스키마 v9를 바꾸지 않는다. 분석·재분석은 플레이어 화면의 코드 악보 카드에서 시작하고, 전용 코드 악보 화면(`chords/{songId}`) 안에서는 분석·BPM 측정을 시작하지 않는다. 전용 화면은 재생을 유지한 채 `keepScreenOn`과 `PlayerController.audibleFrame`(`QueuedBeatClock.displayAt`)으로 60fps 동기화한다. BPM 미분석 곡에서는 자발적으로 `BeatAnalyzer`를 실행하지 않으며, 코드 악보 화면에는 플레이어의 메트로놈에서 측정하라는 안내만 표시한다. 곡 제목은 생략하고 조성(키)은 지판 카드 상단에 표시하며, 하단 미니 컨트롤에 재생·배속·카포 버튼을 둔다. 가로 회전(`width > height && width >= 520dp`) 시에는 상단 앱바를 숨기고 좌(가로 6현 지판)·우(마디 그리드) 2단 연주 화면으로 전환하며, 하단 미니 컨트롤 왼쪽에 뒤로가기 버튼을 둔다.
- 모델을 추가하면 고지에 가중치 출처·라이선스와 학습 데이터 조건을 적는다. 코드가 MIT여도 가중치는 따로 확인한다(Demucs 가중치는 연구용, MoisesDB는 비상업).
- 기존 모델의 핀 검증은 IO에서 수행하고, 검증 전에는 분리에 공개하지 않는다. 다운로드 완료는 그동안의 수동 모델 선택을 덮지 않는다.
- 다른 모델의 다운로드 버튼 잠금은 `ModelState.Downloading`도 확인해 설정 화면 재진입 후에도 유지한다.
- 플레이어는 모델 `Checking`·`Downloading`을 미다운로드 오류로 처리하지 않는다. 확인·다운로드 중에는 재생을 해제하지 않고 분리 버튼을 비활성화하며, 선택 모델 상태 변화를 관찰해 갱신하고 미다운로드 오류(`missingModelTier`)는 해소되면 숨긴다.
- 등록되지 않은 모델 ID의 기본값은 Demucs 6스템 ONNX다. 모델별 저장 경로와 곡의 분리 기록은 `Tier.id`를 쓴다.
- IO 시작 검증에서 미등록 모델 디렉터리·임시 파일을 정리한다. SHA 마커가 현재 핀과 같은 모델은 `FilePromote`로 옮기고 `model_tier`가 그 ID면 함께 갱신하며, 이전 실패 시 구 디렉터리는 보존한다.
- 곡의 미등록 `separatedTier` 표시는 `Tier.findById`로 구분해 `이전 모델`을 쓰고, 믹서 4/6스템 구성은 `StemFiles.detectLayout`으로 실제 WAV에서 판별한다.
