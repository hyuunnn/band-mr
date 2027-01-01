package com.bandmr.app.audio

import android.content.Context
import android.content.IntentFilter
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.content.BroadcastReceiver
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.bandmr.app.data.Song
import com.bandmr.app.data.Stem
import com.bandmr.app.playback.PlaybackService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

private const val TAG = "PlayerController"

/**
 * AI ON: StemMixPlayer(스템 믹서) / AI OFF: SourceWavPlayer(원본 WAV 캐시 + 실시간 DSP).
 * 모드 전환 시 재생 위치를 유지한다.
 * 오디오 포커스 요청과 이어폰 분리(BECOMING_NOISY) 시 일시정지를 처리한다.
 *
 * AI OFF는 일부 기기에서 MediaCodec 스트리밍 디코딩이 깨지는 문제(무음·노이즈)가 있어
 * 압축 원본을 직접 스트리밍하지 않고, [MixCache]로 미리 디코딩해 둔 44.1kHz WAV를
 * AudioTrack으로 재생한다. 캐시는 곡 추가 때 백그라운드로 만들어지고,
 * 없는 상태로 재생하면 그 자리에서 준비한 뒤([preparingSongId]) 자동으로 이어 재생한다.
 */
class PlayerController(private val context: Context) {

    private var mixer: StemMixPlayer? = null
    private var source: SourceWavPlayer? = null

    /**
     * 현재 모드의 엔진. 두 엔진 모두 [AudioTrackEngine]이라 재생/일시정지·시크·위치 조회는
     * 이 하나를 지나간다 — 모드별 분기를 컨트롤 메서드마다 반복하면 한쪽만 고치는 버그가 생긴다.
     * 반면 파라미터(키·배속·A-B·게인)는 모드를 바꿔도 유지되어야 하므로 [eachEngine]으로 양쪽에 건다.
     */
    private val active: AudioTrackEngine?
        get() = if (aiMode) mixer else source

    private inline fun eachEngine(block: (AudioTrackEngine) -> Unit) {
        mixer?.let(block)
        source?.let(block)
    }

    @Volatile
    private var aiMode = false

    private var currentSong: Song? = null
    private var rhythmSongId: Long? = null
    private var lastMetronome: MetronomeSettings? = null
    private var lastMetronomeEpoch: Long = -1L

    internal fun metronomeFor(songId: Long): MetronomeSettings? =
        lastMetronome.takeIf { rhythmSongId == songId }

    internal fun metronomeEpochFor(songId: Long): Long =
        if (rhythmSongId == songId && lastMetronome != null) lastMetronomeEpoch else -1L

    internal fun setMetronome(
        songId: Long,
        settings: MetronomeSettings,
        completedEpoch: Long = lastMetronomeEpoch.takeIf { rhythmSongId == songId } ?: 0L,
    ) {
        rhythmSongId = songId
        lastMetronome = settings
        lastMetronomeEpoch = completedEpoch
        if (currentSong?.id == songId) eachEngine { it.metronome = settings }
    }

    internal fun metronomeVisual(songId: Long, includeScrollBeats: Boolean): MetronomeVisual? =
        if (currentSong?.id == songId) active?.metronomeVisual(includeScrollBeats) else null

    internal fun countInBeat(songId: Long): Int? =
        if (currentSong?.id == songId) active?.countInBeat() else null

    private fun configureMetronome(engine: AudioTrackEngine) {
        engine.metronome = lastMetronome.takeIf { rhythmSongId == currentSong?.id }
    }

    val isPlaying = MutableStateFlow(false)
    val durationMs = MutableStateFlow(0L)

    /** 현재 컨트롤러에 로드된 곡 id. 새 곡 진입 직후 이전 곡의 위치·길이를 읽지 않게 구분한다. */
    val loadedSongId = MutableStateFlow<Long?>(null)

    /** 엔진 로드·캐시 준비 완료 때마다 증가한다. 곡 전환과 재준비 뒤 화면 위치·알림 세션을 동기화한다. */
    val loadEpoch = MutableStateFlow(0)

    /** 알림 등에 표시할 현재 곡 제목 */
    val nowPlayingTitle = MutableStateFlow<String?>(null)

    /** 원본 WAV 캐시 생성 중인 곡 id (없으면 null) */
    val preparingSongId = MutableStateFlow<Long?>(null)

    /** 원본 WAV 캐시 준비에 실패한 곡 id (재생 버튼으로 재시도 가능) */
    val prepareFailedSongId = MutableStateFlow<Long?>(null)

    /**
     * [release]가 호출될 때마다 증가한다. 알림을 지워 엔진을 놓아준 뒤에도
     * 플레이어 화면이 남아 있으면 로드 조건(곡 id·모드)이 그대로여서 다시 준비되지 않는다.
     * 화면이 이 값을 보고 엔진을 재준비한다 — 없으면 재생 버튼이 영구 무반응이 된다.
     */
    val releaseEpoch = MutableStateFlow(0)

    /**
     * 시크할 때마다 증가한다(파형 스크럽·점프 버튼 모두 [seekTo]를 지나감).
     * [com.bandmr.app.playback.PlaybackService]가 이 신호로 알림 진행바를 갱신한다.
     */
    val seekEpoch = MutableStateFlow(0)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val sourcePreparation = SourcePreparation(scope)

    // ---------- 오디오 포커스 / 이어폰 분리 ----------

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private var noisyReceiver: BroadcastReceiver? = null

    /**
     * 포커스를 잃으면 멈춘다(다른 미디어 앱 시작·통화). 리스너가 없으면 이 앱은 남을 멈추게만 하고
     * 자기는 안 멈춰서, 다른 앱이 켜져도 곡이 소리 없이 진행되고 알림은 "재생 중"으로 남는다.
     * 통화 중에는 시스템이 뮤트만 하므로 그 사이 구간을 잃는다.
     *
     * 이어폰 분리와 같은 "멈추면 끝" 규칙이다. GAIN 자동 재개는 하지 않는다 — [pauseAll]이 포커스를
     * 즉시 반납하므로 어차피 오지 않고, 덕킹(CAN_DUCK)은 프레임워크가 대신 처리해 통보도 안 온다.
     * 핸들러를 명시하는 이유: 생략하면 AudioManager를 만든 스레드의 Looper에 묶이는데, 엔진 필드는
     * 메인 스레드 전용이다.
     */
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            pauseAll()
        }
    }

    private fun requestFocus(): Boolean {
        val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setOnAudioFocusChangeListener(focusListener, Handler(Looper.getMainLooper()))
            .build()
            .also { focusRequest = it }
        return audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
    }

    private fun registerNoisyReceiver() {
        if (noisyReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                    pauseAll()
                }
            }
        }
        noisyReceiver = receiver
        ContextCompat.registerReceiver(
            context, receiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    private fun unregisterNoisyReceiver() {
        noisyReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        noisyReceiver = null
    }

    private fun pauseAll() {
        active?.pause()
        isPlaying.value = false
        // 캐시 준비 완료 자동 재생에 대기해 둔 의도까지 취소한다 — 두면 포커스 상실·이어폰
        // 분리 직후 준비가 끝나는 시점에 방금 멈춘 명령을 뒤집고 스피커로 재생이 시작된다
        pendingPlayback.value = false
        abandonFocus()
    }

    /**
     * 곡이 끝까지 재생되어 엔진이 스스로 멈췄을 때 (양쪽 엔진 공용).
     *
     * "끝났다"는 별도 플래그로 기억하지 않는다. [AudioTrackEngine.finish]가 `isPlaying=false`를
     * 세운 **뒤에** 이 콜백을 post하므로, 이후 [ensureLoaded]의 `activeIsPlaying()`은 사용자가
     * 다시 재생하지 않는 한 false다. 예전의 `wasAutoEnded` 플래그는 그래서 막는 사례가 없었고,
     * 반대로 재생 재개 때 리셋되지 않아 "끝까지 듣고 → 다시 재생 → AI 토글"이면 새 엔진이
     * 시작하지 않는데 화면·알림은 재생 중으로 남는 버그만 만들었다.
     */
    private fun onAutoEnded() {
        isPlaying.value = false
        abandonFocus()
    }

    // ---------- 로딩 ----------

    fun ensureLoaded(song: Song, aiOn: Boolean, stemGainsPacked: Long, semitones: Int, speed: Float) {
        setStemLevels(stemGainsPacked)
        lastSemitones = semitones
        lastSpeed = PlaybackSpeed.snap(speed)
        val newAiMode = aiOn && song.isSeparated
        val songChanged = currentSong?.id != song.id
        if (!shouldReloadEngine(
                currentSong?.id, aiMode,
                currentSong?.separatedTier, currentSong?.stemsDir,
                song, newAiMode,
            ) && active != null
        ) {
            applyParams(semitones, lastSpeed)
            applyLoopToEngines()
            snapIntoLoopIfNeeded()
            return
        }
        val wasActivePlaying = activeIsPlaying()
        val waitingToPlay = pendingPlayback.value && pendingResumeSongId == currentSong?.id
        val wasPlaying = wasActivePlaying || (waitingToPlay && !songChanged)
        val playWithCountIn = resumeWithCountIn(wasActivePlaying, waitingToPlay, songChanged, pendingCountIn)
        val pos = startPositionMs(songChanged, positionMs())

        releaseEngines()
        if (songChanged) {
            if (sessionStemMix?.songId != song.id) sessionStemMix = null
            pendingResumeSongId?.let { clearPendingResume(it) }
        }
        if (waitingToPlay && songChanged && !wasPlaying) abandonFocus()
        aiMode = newAiMode
        currentSong = song
        registerNoisyReceiver()

        if (aiMode) {
            loadMixer(song, lastGains, semitones, lastSpeed, pos)
        } else {
            loadSource(song, lastMask, semitones, lastSpeed, wasPlaying, pos)
        }
        applyLoopToEngines()
        snapIntoLoopIfNeeded()
        // 루프를 적용하고 구간 안으로 스냅한 뒤 재생을 시작한다(beginPrepare 경로와 같은 순서).
        if (wasPlaying) active?.play(withCountIn = playWithCountIn)
        // 엔진 상태가 진실이고 StateFlow는 그 사영이다 — 다른 로드 경로(beginPrepare 완료·setPlaying)와
        // 같은 규칙. 여기만 빠져 있으면 새 엔진이 시작하지 않은 경우(스템이 비어 totalFrames==0 등)
        // 화면·알림이 재생 중으로 남는다. 캐시 준비 중이면 엔진이 없어 false — 실제로 무음이므로 맞다
        isPlaying.value = activeIsPlaying()
        if (active != null) {
            clearPendingResume(song.id)
            if (wasPlaying && !isPlaying.value) abandonFocus()
        }
        // 위치·길이·재생 상태가 모두 맞춰진 뒤 공개해야 화면과 알림이 이전 곡 값을 읽지 않는다.
        loadedSongId.value = song.id
        nowPlayingTitle.value = song.title
        loadEpoch.value += 1
    }

    private fun loadMixer(song: Song, gains: FloatArray, semi: Int, speed: Float, pos: Long) {
        mixer = StemMixPlayer(onEndedCallback = ::onAutoEnded).also {
            it.load(File(song.stemsDir!!))
            it.semitones = semi
            it.speed = speed
            it.gains = gains
            configureMetronome(it)
            durationMs.value = framesToMs(it.durationFrames)
            it.seekToFrame(msToFrames(pos))
        }
    }

    /** AI OFF 엔진 구성. 캐시가 없으면 준비 후 자동으로 이어 재생한다 */
    private fun loadSource(song: Song, mask: Int, semi: Int, speed: Float, wasPlaying: Boolean, pos: Long) {
        val f = MixCache.cacheFile(context, song.id)
        val player = if (f.exists()) openSourceOrDiscardCache(song.id) else null
        if (player == null) {
            // 준비 중 재입장 시 사용자가 저장한 재생 의도를 덮어쓰지 않는다
            if (pendingResumeSongId != song.id) {
                pendingResume(song.id, wasPlaying, pos, withCountIn = false)
            }
            beginPrepare(song.id, song.uri.toUri())
            durationMs.value = song.durationMs
            return
        }
        attachSource(player, mask, semi, speed, pos)
    }

    /**
     * 캐시 WAV로 엔진을 만든다. 파일이 있는데 쓸 수 없으면(헤더 손상, 길이 0) **캐시를 버리고** null.
     *
     * 열기 실패를 그냥 null로 흘리면 "캐시 없음"과 구분되지 않아 [beginPrepare]로 가는데,
     * [MixCache.prepare]는 `exists()`만 보고 즉시 반환하므로 지우지 않으면 열기 실패가 영구히
     * 반복된다 — 준비도 실패도 표시되지 않고 재생 버튼만 무반응이 되며 로그에도 흔적이 없다.
     * 파형 캐시(.peaks)도 함께 버린다: 유효성 검사가 원본 WAV **크기** 기준이라
     * 다시 만든 WAV가 같은 크기면 손상본으로 계산한 막대가 살아남을 수 있다.
     *
     * 길이 0도 버린다(**일회성 마이그레이션**): 헤더만 있는 44바이트 WAV는 [WavReader]가 예외 없이
     * 열어서 위 규칙으로 걸러지지 않는다. 지금은 [MixCache.prepare]가 승격 자체를 막으므로 새로
     * 생기지 않는다 — 그 검사가 없던 버전이 남긴 파일만 해당하고, 그 경로가 사라지면 지워도 된다.
     */
    private fun openSourceOrDiscardCache(songId: Long): SourceWavPlayer? =
        try {
            newSourcePlayer(MixCache.cacheFile(context, songId)).also {
                // 마이그레이션 전용 분기 (위 KDoc 참조) — 새로 만든 캐시는 여기 걸리지 않는다
                if (it.durationFrames <= 0) {
                    it.release()
                    error("캐시 WAV가 비어 있습니다 (0프레임)")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "캐시 WAV를 쓸 수 없어 버리고 다시 만든다: songId=$songId", e)
            MixCache.delete(context, songId)
            null
        }

    private fun newSourcePlayer(file: File): SourceWavPlayer =
        SourceWavPlayer(file, onEndedCallback = ::onAutoEnded)

    private fun attachSource(player: SourceWavPlayer, mask: Int, semi: Int, speed: Float, pos: Long) {
        player.muteMask = mask
        player.semitones = semi
        player.speed = speed
        player.vocalStrength = vocalStrength
        configureMetronome(player)
        source = player
        durationMs.value = framesToMs(player.durationFrames)
        player.seekToFrame(msToFrames(pos))
    }

    // 캐시 준비 중 저장해 둔 재생 의도 (준비 완료 직후 자동 반영)
    private var pendingResumeSongId: Long? = null
    internal val pendingPlayback = MutableStateFlow(false)
    private var pendingResumePosMs = 0L
    private var pendingCountIn = true

    private fun pendingResume(songId: Long, play: Boolean, posMs: Long, withCountIn: Boolean = true) {
        pendingResumeSongId = songId
        pendingPlayback.value = play
        pendingResumePosMs = posMs
        pendingCountIn = withCountIn
    }

    private fun clearPendingResume(songId: Long) {
        if (pendingResumeSongId == songId) {
            pendingResumeSongId = null
            pendingPlayback.value = false
            pendingResumePosMs = 0L
        }
    }

    /** 원본 WAV 캐시 생성 (중복 호출 안전). 완료 시 대기 중이던 재생을 이어간다 */
    private fun beginPrepare(songId: Long, uri: android.net.Uri) {
        if (preparingSongId.value == songId) return
        preparingSongId.value = songId
        if (prepareFailedSongId.value == songId) prepareFailedSongId.value = null
        sourcePreparation.start(prepare = {
            val prepareContext = currentCoroutineContext()
            MixCache.prepare(context, songId, uri, checkCancelled = { prepareContext.ensureActive() })
        }) { ok ->
            if (preparingSongId.value == songId) preparingSongId.value = null
            if (!ok) {
                // 실패를 노출하고 저장해 둔 재생 의도도 폐기 (스테일 자동 재생 방지)
                prepareFailedSongId.value = songId
                clearPendingResume(songId)
                abandonFocus() // 재생 대기 중 잡아둔 포커스 반납
                return@start
            }
            val cur = currentSong ?: return@start
            if (cur.id == songId && !aiMode) {
                val player = openSourceOrDiscardCache(songId)
                if (player != null) {
                    val resume = pendingResumeSongId == songId
                    attachSource(
                        player,
                        lastMask,
                        lastSemitones,
                        lastSpeed,
                        if (resume) pendingResumePosMs else 0L,
                    )
                    applyLoopToEngines()
                    snapIntoLoopIfNeeded()
                    if (resume && pendingPlayback.value) player.play(withCountIn = pendingCountIn)
                    isPlaying.value = player.isPlaying
                    loadEpoch.value += 1
                } else {
                    // 준비는 성공했는데 캐시를 열지 못한 경우(위에서 그 캐시를 버렸다).
                    // 실패를 노출해야 재생 버튼이 실제 재시도 진입점이 된다 — 조용히 지나가면
                    // 화면에 아무 표시 없이 재생만 안 되는 상태로 남는다
                    prepareFailedSongId.value = songId
                    abandonFocus()
                }
                clearPendingResume(songId)
            }
        }
    }

    private var lastMask = 0
    private var lastGains = Stem.gainArrayFromPacked(Stem.DEFAULT_PACKED)
    private var lastSemitones = 0
    private var lastSpeed = PlaybackSpeed.DEFAULT

    /** 현재 배속 (알림 미디어 카드의 진행바 추정에 쓰임) */
    val currentSpeed: Float get() = lastSpeed
    private var vocalStrength = 1f
    private var vocalStrengthInitialized = false
    private var lastLoopStartMs: Long? = null
    private var lastLoopEndMs: Long? = null

    private fun activeIsPlaying(): Boolean = active?.isPlaying == true

    private fun applyParams(semitones: Int, speed: Float) {
        setSemitones(semitones)
        setSpeed(speed)
    }

    // ---------- 컨트롤 ----------

    /** 화면의 재생 버튼용 토글. 현재 상태를 읽는 지점이 여기 한 곳이어야 한다 */
    fun playPause() = setPlaying(!activeIsPlaying())

    /**
     * 재생 상태를 [shouldPlay]로 맞춘다(절대 명령).
     *
     * 알림 미디어 카드·잠금화면·블루투스에서 오는 play/pause는 토글이 아니라 "재생해라 / 멈춰라"다.
     * 호출부가 상태를 읽어 토글로 바꾸면, 읽는 순간과 실행 사이에 자동 일시정지(오디오 포커스
     * 상실·이어폰 분리)가 끼면 명령이 정반대로 뒤집힌다 — 그래서 절대 명령을 그대로 받는다.
     * 이미 그 상태여도 안전하다(엔진의 play/pause와 포커스 요청·반납이 모두 멱등).
     */
    fun setPlaying(shouldPlay: Boolean) = setPlaying(shouldPlay, startService = true)

    internal fun setPlaying(shouldPlay: Boolean, startService: Boolean) {
        if (shouldPlay && !requestFocus()) return // 포커스 거부 시 재생하지 않음
        val engine = active
        if (engine != null) {
            // 재생용 FGS는 "재생 의도 시점"에 띄운다(아래 pendingResume 경로도 동일).
            // isPlaying이 켜지는 시점에 띄우면 준비 완료 자동 재생이 화면 이탈 뒤에 일어날 때
            // 백그라운드 startForegroundService로 죽거나, 화면이 dispose돼 아예 안 뜬다
            if (shouldPlay) {
                if (startService) PlaybackService.start(context)
                engine.play()
            } else engine.pause()
            isPlaying.value = engine.isPlaying
            // 이어폰 분리(pauseAll)와 동일하게 일시정지 시 포커스 반납
            if (!engine.isPlaying) abandonFocus()
            return
        }
        // 여기부터는 엔진이 없는 경우. 멈추라는 명령이면 대기 중인 자동 재생 의도까지 멈춘다
        if (!shouldPlay) {
            pauseAll()
            return
        }
        // AI ON에서 믹서가 없으면 스템 로드가 실패한 것이라 준비할 것이 없다
        if (aiMode) {
            abandonFocus()
            return
        }
        // 캐시 준비 중/실패: 재생 의도를 저장해 두면 준비 완료 직후 자동 재생된다.
        // 실패 후라면 beginPrepare가 재시도 진입점이 된다 (준비 중이면 no-op)
        val song = currentSong ?: run { abandonFocus(); return }
        val keepPos = if (pendingResumeSongId == song.id) pendingResumePosMs else 0L
        val keepCountIn = pendingCountInOnPlay(pendingResumeSongId, song.id, pendingPlayback.value, pendingCountIn)
        if (startService) PlaybackService.start(context)
        pendingResume(song.id, true, keepPos, withCountIn = keepCountIn)
        beginPrepare(song.id, song.uri.toUri())
    }

    fun seekTo(ms: Long) {
        val target = PlaybackLoop.clampSeek(ms, lastLoopStartMs, lastLoopEndMs, knownDurationMs())
        val engine = active
        if (engine != null) {
            engine.seekToFrame(msToFrames(target))
        } else {
            // 엔진이 없으면 준비 완료 후 이어갈 위치만 기억한다. 기존 카운트인 생략 의도는 유지한다.
            val songId = currentSong?.id ?: return
            pendingResume(
                songId,
                pendingPlayback.value,
                target,
                withCountIn = pendingCountInAfterSeek(pendingResumeSongId, songId, pendingCountIn),
            )
        }
        // 알림 미디어 카드가 진행바를 바로 따라오게 한다(앱 → 알림 방향 반영)
        seekEpoch.value += 1
    }

    /** 현재 위치에서 [deltaMs]만큼 이동. 범위는 [seekTo]가 자른다. */
    fun skipBy(deltaMs: Long) {
        seekTo(positionMs() + deltaMs)
    }

    /**
     * A-B 반복. 유효 구간이면 엔진이 B에서 A로 되돌리고, 시크/점프도 그 안에 가둔다.
     * [apply] false면 값만 기억한다. 곡 로드 직후 이전 곡 엔진을 건드리지 않기 위함.
     */
    fun setLoop(startMs: Long?, endMs: Long?, apply: Boolean = true) {
        lastLoopStartMs = startMs
        lastLoopEndMs = endMs
        if (!apply) return
        applyLoopToEngines()
        snapIntoLoopIfNeeded()
    }

    private fun snapIntoLoopIfNeeded() {
        if (!PlaybackLoop.isArmed(lastLoopStartMs, lastLoopEndMs)) return
        val pos = positionMs()
        val clamped = PlaybackLoop.clampSeek(pos, lastLoopStartMs, lastLoopEndMs, knownDurationMs())
        if (clamped != pos) seekTo(clamped)
    }

    private fun applyLoopToEngines() {
        val start = lastLoopStartMs
        val end = lastLoopEndMs
        val startFrame: Long
        val endFrame: Long
        if (start != null && end != null && PlaybackLoop.isArmed(start, end)) {
            startFrame = msToFrames(start)
            endFrame = msToFrames(end)
        } else {
            startFrame = PlaybackLoop.DISABLED_FRAME
            endFrame = PlaybackLoop.DISABLED_FRAME
        }
        eachEngine { it.setLoopFrames(startFrame, endFrame) }
    }

    /** 스템 유지 퍼센트. 믹서 게인과 AI OFF 뮤트 마스크를 같이 갱신한다. */
    fun setStemLevels(packed: Long) {
        lastMask = Stem.muteMaskFromPacked(packed)
        lastGains = Stem.gainArrayFromPacked(packed)
        mixer?.gains = lastGains
        source?.muteMask = lastMask
    }

    fun setSemitones(n: Int) {
        lastSemitones = n
        eachEngine { it.semitones = n }
    }

    fun setSpeed(v: Float) {
        lastSpeed = PlaybackSpeed.snap(v)
        eachEngine { it.speed = lastSpeed }
    }

    /** AI OFF 보컬 제거 강도 0..1 (설정에서 로드/변경 시 호출) */
    fun setVocalStrength(v: Float) {
        vocalStrength = v
        vocalStrengthInitialized = true
        source?.vocalStrength = v
    }

    /** 아직 한 번도 적용되지 않았으면 null. 화면 진입 시 늦게 커밋된 DataStore 값으로 라이브 값을 덮지 않게 한다. */
    internal fun liveVocalStrength(): Float? = vocalStrength.takeIf { vocalStrengthInitialized }

    /** 현재 로드된 곡의 세션 전용 솔로·기억 볼륨 상태(화면 이탈 후 재진입 시 유지). */
    internal data class SessionStemMix(
        val songId: Long,
        val soloMask: Int,
        val rememberedLevelsPacked: Long,
    )

    /** 현재 컨트롤러에 적용 중인 곡별 재생 파라미터(비동기 DB 저장 전 화면 전환 시 구값 되돌림 방지). */
    internal data class LivePlaybackParams(
        val semitones: Int,
        val speed: Float,
        val loopStartMs: Long?,
        val loopEndMs: Long?,
    )

    @Volatile
    private var sessionStemMix: SessionStemMix? = null

    internal fun sessionStemMixFor(songId: Long): SessionStemMix? =
        sessionStemMix?.takeIf { it.songId == songId }

    internal fun updateSessionStemMix(songId: Long, soloMask: Int, rememberedLevelsPacked: Long) {
        sessionStemMix = SessionStemMix(songId, soloMask, rememberedLevelsPacked)
    }

    internal fun liveParamsFor(songId: Long): LivePlaybackParams? =
        if (currentSong?.id == songId) {
            LivePlaybackParams(
                semitones = lastSemitones,
                speed = lastSpeed,
                loopStartMs = lastLoopStartMs,
                loopEndMs = lastLoopEndMs,
            )
        } else {
            null
        }

    internal fun isLoadedOrPreparingFor(song: Song, aiOn: Boolean): Boolean =
        (active != null || preparingSongId.value == song.id) && !shouldReloadEngine(
            currentSong?.id,
            aiMode,
            currentSong?.separatedTier,
            currentSong?.stemsDir,
            song,
            aiOn && song.isSeparated,
        )

    /** 현재 로드된 곡 id (곡 삭제 시 재생 중 여부 판별용) */
    fun currentSongId(): Long? = currentSong?.id

    /** 로드된 곡의 이름이 바뀌면 알림·잠금화면 제목도 따라가게 한다. */
    fun renameCurrent(songId: Long, title: String) {
        if (currentSong?.id == songId) nowPlayingTitle.value = title
    }

    /** 지금 들리는 곡 위치(프레임). 귀로 맞춘 박을 기록하거나 코드 악보 동기화에 쓴다. */
    internal fun audibleFrame(): Long = active?.audibleFrame() ?: msToFrames(positionMs())

    internal fun audibleFrame(songId: Long): Long =
        if (currentSong?.id == songId) audibleFrame() else 0L

    internal fun seekToFrame(frame: Long) {
        val engine = active
        if (engine != null) {
            engine.seekToFrame(
                clampSeekFrame(frame, lastLoopStartMs, lastLoopEndMs, engine.durationFrames),
            )
        } else {
            val songId = currentSong?.id ?: return
            val safeFrame = frame.coerceAtLeast(0L)
            val msCeil = (safeFrame * 1000L + PIPELINE_SAMPLE_RATE - 1L) / PIPELINE_SAMPLE_RATE
            val targetMs = PlaybackLoop.clampSeek(msCeil, lastLoopStartMs, lastLoopEndMs, knownDurationMs())
            pendingResume(
                songId,
                pendingPlayback.value,
                targetMs,
                withCountIn = pendingCountInAfterSeek(pendingResumeSongId, songId, pendingCountIn),
            )
        }
        seekEpoch.value += 1
    }

    fun positionMs(): Long =
        active?.let { framesToMs(it.positionFrames()) }
            // 엔진이 없으면 준비 완료 후 이어갈 위치를 그대로 보여준다(진행바가 0으로 튀지 않게)
            ?: if (pendingResumeSongId == currentSong?.id) pendingResumePosMs else 0L

    private fun knownDurationMs(): Long =
        durationMs.value.takeIf { it > 0 } ?: currentSong?.durationMs ?: 0L

    /** 캐시 비우기에서는 이미 시작한 디코딩도 끝나야 삭제 뒤 WAV가 다시 생기지 않는다. */
    internal suspend fun releaseForCacheClear() {
        release()
        sourcePreparation.cancelAndJoin()
    }

    fun release() {
        releaseEngines()
        unregisterNoisyReceiver()
        abandonFocus()
        // 주의: scope는 취소하지 않는다. 싱글턴 컨트롤러에서 cancel하면
        // 이후 모든 캐시 준비 코루틴이 조용히 무시된다(문구만 남는 버그).
        currentSong = null
        loadedSongId.value = null
        nowPlayingTitle.value = null
        isPlaying.value = false
        durationMs.value = 0L
        prepareFailedSongId.value = null
        lastLoopStartMs = null
        lastLoopEndMs = null
        sessionStemMix = null
        pendingResumeSongId?.let { clearPendingResume(it) }
        // 화면이 열려 있으면 이 신호로 엔진을 다시 준비한다
        releaseEpoch.value += 1
    }

    // ---------- 유틸 ----------

    private fun releaseEngines() {
        sourcePreparation.invalidate()
        preparingSongId.value = null
        mixer?.release(); mixer = null
        source?.release(); source = null
    }

    // MixCache·스템 WAV가 전부 PIPELINE_SAMPLE_RATE(44.1kHz)로 고정되어 프레임 수학이 이 값에 묶인다
    private fun msToFrames(ms: Long): Long = ms * PIPELINE_SAMPLE_RATE / 1000

    private fun framesToMs(frames: Long): Long =
        if (frames <= 0) 0 else frames * 1000 / PIPELINE_SAMPLE_RATE

    companion object {
        /**
         * 엔진을 새로 만들 때 넘길 시작 위치.
         *
         * 위치 유지는 **같은 곡의 모드 전환**(AI ON↔OFF)에만 해당한다. 곡이 바뀌면 0에서 시작해야
         * 한다 — 이전 곡의 위치를 그대로 넘기면 `seekToFrame`의 클램프 때문에 **새 곡보다 긴
         * 위치는 끝으로 접힌다**. 실기기 재현: 3분35초 곡을 0:59에서 두고 12초 곡을 열면
         * "0:12 / 0:12"(곡 끝)로 열렸다. 긴 곡을 열면 엉뚱한 중간에서 열린다.
         *
         * 곡별 재생 위치는 저장하지 않으므로([com.bandmr.app.data.Song]에 위치 컬럼이 없다)
         * 새 곡의 올바른 시작점은 0뿐이다.
         */
        internal fun startPositionMs(songChanged: Boolean, currentPosMs: Long): Long =
            if (songChanged) 0L else currentPosMs

        /**
         * 엔진이 활성 상태일 때 프레임 단위 시크 대상을 곡 길이·A-B 구간 안으로 직접 가둔다.
         * ms 올림/내림 왕복으로 루프 시작점 앞이나 곡 끝 1ms 안쪽에서 프레임이 어긋나는 문제를 막는다.
         */
        internal fun clampSeekFrame(
            frame: Long,
            loopStartMs: Long?,
            loopEndMs: Long?,
            totalFrames: Long,
        ): Long {
            val maxFrame = totalFrames.coerceAtLeast(0L)
            val clamped = frame.coerceIn(0L, maxFrame)
            if (loopStartMs != null && loopEndMs != null && PlaybackLoop.isArmed(loopStartMs, loopEndMs)) {
                val startFrame = loopStartMs * PIPELINE_SAMPLE_RATE / 1000L
                val endFrame = minOf(loopEndMs * PIPELINE_SAMPLE_RATE / 1000L, maxFrame)
                if (PlaybackLoop.startsInside(startFrame, maxFrame) && endFrame > startFrame) {
                    return clamped.coerceIn(startFrame, endFrame)
                }
            }
            return clamped
        }

        /**
         * 엔진을 다시 열 때 카운트인을 살릴지 결정한다.
         * 이미 재생 중이던 엔진을 교체할 때는 카운트인을 생략하고, 캐시 준비를 기다리며
         * 정지 상태에서 재생을 요청해 둔 경우에만 대기 중이던 카운트인 의도를 유지한다.
         */
        internal fun resumeWithCountIn(
            wasActivePlaying: Boolean,
            waitingToPlay: Boolean,
            songChanged: Boolean,
            pendingCountIn: Boolean,
        ): Boolean = !wasActivePlaying && waitingToPlay && !songChanged && pendingCountIn

        /**
         * 캐시 준비 중(엔진 부재) 시크는 이어갈 위치만 바꾼다.
         * 같은 곡의 대기 의도가 이미 있으면 카운트인 여부(예: 재생 중 AI OFF 전환의 false)를 유지한다.
         */
        internal fun pendingCountInAfterSeek(
            pendingSongId: Long?,
            targetSongId: Long,
            currentCountIn: Boolean,
        ): Boolean = if (pendingSongId == targetSongId) currentCountIn else true

        /**
         * 캐시 준비 중(엔진 부재)에 재생 명령이 다시 들어왔을 때 카운트인 여부를 정한다.
         * 이미 같은 곡이 재생 대기 중이면(예: 재생 중 AI OFF 전환의 false) 기존 의도를 유지하고,
         * 정지·일시정지 상태에서 새로 재생을 요청한 경우에만 카운트인을 켠다.
         */
        internal fun pendingCountInOnPlay(
            pendingSongId: Long?,
            targetSongId: Long,
            pendingPlayback: Boolean,
            currentCountIn: Boolean,
        ): Boolean = if (pendingSongId == targetSongId && pendingPlayback) currentCountIn else true

        /**
         * 엔진을 다시 열어야 하는 조건.
         *
         * 곡 id와 AI 모드만 보면 **다시 분리**가 빠진다. `isSeparated`는 그대로 true라
         * 화면이 `separatedTier`만 바꿔 [ensureLoaded]를 다시 호출해도 이전 스템 fd를 붙잡는다.
         * 위치는 [startPositionMs]가 곡 id로만 판단하므로 티어 변경은 위치를 유지한다.
         * 게인·키·배속은 여기 넣지 않는다 — 그건 setter 경로다.
         */
        internal fun shouldReloadEngine(
            currentSongId: Long?,
            currentAiMode: Boolean,
            currentSeparatedTier: String?,
            currentStemsDir: String?,
            incoming: Song,
            newAiMode: Boolean,
        ): Boolean {
            val songChanged = currentSongId != incoming.id
            val stemsChanged = currentSeparatedTier != incoming.separatedTier ||
                currentStemsDir != incoming.stemsDir
            return newAiMode != currentAiMode || songChanged || stemsChanged
        }
    }
}
