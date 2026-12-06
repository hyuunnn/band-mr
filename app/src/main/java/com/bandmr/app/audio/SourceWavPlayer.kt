package com.bandmr.app.audio

import java.io.File

/**
 * AI OFF 모드 재생기: 원본 전체 믹스 WAV(44.1kHz 스테레오 PCM16)를 읽어
 * 실시간 [DspChain](제거 마스크)과 [PitchShifter](키 조절)를 적용한다.
 * 트랙 출력·A-B·시크·배속 골격은 [AudioTrackEngine]이 담당한다.
 *
 * 기기의 MediaCodec 비동기 디코딩 경로가 불안정한 환경이 있어(일부 Android 16 펌웨어),
 * 압축 원본을 스트리밍하지 않고 가져온 시점에 디코딩해 둔 WAV 캐시([MixCache])를 재생한다.
 *
 * 제거 체인은 출력이 입력보다 [DspChain.latencyFrames](약 0.37초) 늦다. 파일을 통째로 갖고 있으므로
 * 그만큼 앞서 읽어 넣어, 내보내는 소리가 항상 재생 위치와 맞는다. 시크·마스크 변경 뒤에는
 * 원하는 지점 앞에서부터 다시 넣어 채운다([prime]) — 그 구간의 출력은 버린다.
 */
class SourceWavPlayer(
    file: File,
    onEndedCallback: () -> Unit = {},
) : AudioTrackEngine(threadName = "SourceMix", onEndedCallback = onEndedCallback) {

    private val reader: WavReader = WavReader(file)
    private val channels: Int = reader.channels

    override val sampleRate: Int = reader.sampleRate

    override val totalFrames: Long get() = reader.totalFrames

    /** 제거할 스템 비트마크 (Stem.bit 조합). 변경 시 DSP 상태 초기화 */
    @Volatile
    var muteMask: Int = 0
        set(value) {
            if (field == value) return
            field = value
            rebuildChain()
        }

    /** 보컬 제거 강도 0..1. 상태 리셋 없이 즉시 반영된다 */
    @Volatile
    var vocalStrength: Float = 1f
        set(value) {
            field = value
            chain.vocalStrength = value
        }

    // muteMask 변경 때만 객체를 교체한다(공개 전에 마스크를 걸어 경쟁 없음, 탭 1회당 1번).
    // 오디오 스레드가 락 없이 읽으므로 가시성 보장 필요.
    @Volatile
    private var chain = newChain()

    // ---------- 앞서 읽기 상태 (오디오 스레드 전용) ----------

    /** 지금 채워져 있는 체인. 교체됐거나 시크로 비워졌으면 다시 채운다 */
    private var primed: DspChain? = null
    /** 다음에 체인에 넣을 원본 프레임 */
    private var feedFrame = 0L
    /** 체인이 다음에 내놓을 출력의 원본 프레임 */
    private var nextOutFrame = 0L

    // ---------- AudioTrackEngine 훅 ----------

    private val srcShort = ShortArray(CHUNK * 2)

    override fun renderChunk(posFrames: Long, request: Int): Int {
        val c = chain
        if (c.latencyFrames == 0) {
            if (primed != null) {
                primed = null
                resetPitch()
            }
            val got = try {
                reader.read(posFrames, srcShort, request)
            } catch (_: Exception) {
                -1
            }
            if (got <= 0) return got
            pitchShortToOut(srcShort, got)
            return got
        }
        val frames = minOf(request.toLong(), totalFrames - posFrames).toInt()
        if (frames <= 0) return 0
        return try {
            if (primed !== c || nextOutFrame != posFrames) prime(c, posFrames)
            feed(c, frames)
            nextOutFrame = posFrames + frames
            frames
        } catch (_: Exception) {
            primed = null
            -1
        }
    }

    /** 시크마다 호출된다(스크럽 시 초당 10회) — primed만 비워 다음 렌더가 제자리 리셋·프리롤하게 한다 */
    override fun resetProcessors() {
        primed = null
    }

    override fun closeSources() {
        runCatching { reader.close() }
    }

    /**
     * 위치를 곡 끝에 둔다. 캐시가 헤더보다 짧게 잘려 곡 끝 전에 끝났을 때도 다음 재생이
     * 처음부터 시작하게 한다(그대로 두면 같은 자리에서 바로 끝난다).
     * 앞서 읽은 덕에 곡 끝까지의 출력은 이미 나와 있어 밀어낼 잔여분은 없다.
     */
    override fun finish() {
        framePos = totalFrames
        super.finish()
    }

    // ---------- 내부 ----------

    /**
     * [pos]부터의 출력이 곡 처음부터 이어 재생한 것과 같아지도록 체인을 채운다.
     * 시작점을 홉 격자에 맞추므로 같은 위치는 시크 경로와 무관하게 같은 소리가 난다.
     */
    private fun prime(c: DspChain, pos: Long) {
        c.reset()
        resetPitch()
        val start = (pos - c.prerollFrames).coerceAtLeast(0) / SpectralStage.HOP * SpectralStage.HOP
        feedFrame = start
        var discard = pos - start + c.latencyFrames
        while (discard > 0) {
            val n = minOf(CHUNK.toLong(), discard).toInt()
            feed(c, n)
            discard -= n
        }
        primed = c
    }

    /**
     * 원본 [frames]프레임을 [feedFrame]부터 읽어 체인에 넣고, 그만큼의 출력을 [outShort]에 받는다.
     * 내보내기(renderOriginalMix)가 재생 경로와 같은 순서를 유지한다: 피치시프트 → 제거 체인.
     * 곡 끝을 지난 구간은 체인에 무음을 넣어 마지막 구간의 출력을 밀어낸다 — 내보내기의
     * [DspChain.drain]과 같은 입력이라 저장 파일이 들은 소리와 끝까지 같다.
     */
    private fun feed(c: DspChain, frames: Int) {
        val got = if (feedFrame < totalFrames) reader.read(feedFrame, srcShort, frames) else 0
        if (got > 0) pitchShortToOut(srcShort, got)
        java.util.Arrays.fill(outShort, got * 2, frames * 2, 0)
        c.processInPlace(outShort, frames * 2)
        feedFrame += frames
    }

    private fun newChain(): DspChain =
        DspChain(sampleRate, channels).also {
            it.muteMask = muteMask
            it.vocalStrength = vocalStrength
        }

    private fun rebuildChain() {
        chain = newChain()
    }
}
