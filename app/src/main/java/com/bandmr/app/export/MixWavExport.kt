package com.bandmr.app.export

import com.bandmr.app.audio.DspChain
import com.bandmr.app.audio.InvalidInputWavException
import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import com.bandmr.app.audio.PitchShifter
import com.bandmr.app.audio.WavReader
import com.bandmr.app.audio.WavWriter
import com.bandmr.app.audio.readInputWav
import com.bandmr.app.io.CacheStorage
import kotlinx.coroutines.ensureActive
import java.io.File
import kotlin.coroutines.coroutineContext

private const val EXPORT_MIX_PREFIX = "export_mix-"
private const val EXPORT_MIX_SUFFIX = ".wav"

internal fun cleanUpStaleExports(cacheDir: File, processStartMs: Long) {
    cacheDir.listFiles { f ->
        f.isFile &&
            f.name.startsWith(EXPORT_MIX_PREFIX) &&
            f.name.endsWith(EXPORT_MIX_SUFFIX) &&
            CacheStorage.isStaleTempFile(f.lastModified(), processStartMs)
    }?.forEach { it.delete() }
}

/**
 * 내보내기마다 임시 WAV를 소유한다. 취소된 렌더가 늦게 끝나도 다른 저장의
 * 파일을 지울 수 없으며, WAV 헤더를 닫은 뒤 취소를 확인해 목적지 복사 시작을 막는다.
 */
internal suspend fun writeMixWav(
    cacheDir: File,
    render: suspend (WavWriter) -> Unit,
    copyToDestination: (File) -> Unit,
) {
    coroutineContext.ensureActive()
    val tmp = File.createTempFile(EXPORT_MIX_PREFIX, EXPORT_MIX_SUFFIX, cacheDir)
    try {
        WavWriter.create(tmp, PIPELINE_SAMPLE_RATE).use { render(it) }
        coroutineContext.ensureActive()
        copyToDestination(tmp)
    } finally {
        tmp.delete()
    }
}

/**
 * 원본 믹스에 키와 제거 체인을 적용해 [writer]에 쓴다. 결과는 원본과 길이·위치가 같다:
 * 체인이 앞에 붙이는 지연 무음([DspChain.latencyFrames])은 버리고, 그만큼의 꼬리를 [DspChain.drain]으로 받는다.
 */
internal suspend fun renderOriginalMix(
    reader: WavReader,
    chain: DspChain,
    shifter: PitchShifter,
    writer: WavWriter,
) {
    var skip = chain.latencyFrames * 2
    fun write(buf: ShortArray, count: Int) {
        val drop = minOf(skip, count)
        skip -= drop
        if (drop == 0) writer.writeShorts(buf, count)
        else if (drop < count) writer.writeShorts(buf.copyOfRange(drop, count), count - drop)
    }
    val totalFrames = reader.totalFrames
    val buf = ShortArray(RENDER_CHUNK * 2)
    var pos = 0L
    while (pos < totalFrames) {
        coroutineContext.ensureActive()
        val want = minOf(RENDER_CHUNK.toLong(), totalFrames - pos).toInt()
        val frames = readInputWav { reader.read(pos, buf, want) }
        if (frames != want) {
            throw InvalidInputWavException("입력 WAV가 헤더 길이보다 짧습니다 ($pos/$totalFrames 프레임)")
        }
        // 재생 경로(SourceWavPlayer)와 동일한 순서: 피치시프트 → 제거 체인
        shifter.renderTo(buf, frames, buf)
        chain.processInPlace(buf, frames * 2)
        write(buf, frames * 2)
        pos += frames
    }
    chain.drain(::write)
}

/** 열 수 없거나 형식이 맞지 않거나 길이가 0인 입력 WAV를 거부한다. 호출부가 캐시를 버리고 재시도할 수 있게 [InvalidInputWavException]을 던진다. */
internal fun openValidInputWav(file: File): WavReader = readInputWav {
    WavReader(file).also { reader ->
        if (reader.totalFrames <= 0 || reader.sampleRate != PIPELINE_SAMPLE_RATE || reader.channels != 2) {
            reader.close()
            throw InvalidInputWavException(
                "입력 WAV 형식이 올바르지 않습니다 (${reader.sampleRate}Hz, ${reader.channels}ch, ${reader.totalFrames}프레임)",
            )
        }
    }
}

private const val RENDER_CHUNK = 8192
