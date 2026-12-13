package com.bandmr.app.separation

import com.bandmr.app.audio.DspChain
import com.bandmr.app.audio.InvalidInputWavException
import com.bandmr.app.audio.WavReader
import com.bandmr.app.audio.WavWriter
import com.bandmr.app.audio.readInputWav
import com.bandmr.app.data.Stem
import com.bandmr.app.separation.DemucsSeparator.ExecutionBackend
import java.io.Closeable
import java.io.File
import java.util.concurrent.CancellationException

internal const val FADE_DIVISOR = 4

/** Reads one shared WAV stream and writes overlap-added PCM stems from either model runtime. */
internal fun separateStemChunks(
    backend: ExecutionBackend,
    config: ModelConfig,
    inputWav: File,
    outDir: File,
    seg: Int,
    onProgress: (Float, String) -> Unit,
    isCancelled: () -> Boolean,
    planar: Boolean,
    infer: (FloatArray, FloatArray) -> Int,
): Map<Stem, File> {
    val sr = config.sampleRate
    val nStems = config.stemOrder.size
    val fade = seg / FADE_DIVISOR
    val hop = seg - fade

    val stride = if (planar) 1 else 2
    val rightOffset = if (planar) seg else 1

    outDir.mkdirs()
    val stemIndex = HashMap<Stem, Int>()
    config.stemOrder.forEachIndexed { idx, name ->
        Stem.fromFileName(name)?.let { stemIndex[it] = idx }
    }
    require(stemIndex.isNotEmpty()) { "모델 출력에 유효한 스템이 없습니다" }

    val writers = LinkedHashMap<Stem, WavWriter>()
    var completed = false
    try {
        Stem.entries.forEach { stem ->
            if (stem !in stemIndex) return@forEach
            writers[stem] = WavWriter.create(File(outDir, "${stem.fileName}.wav"), sr)
        }

        // 이전 구간 꼬리(fade 샘플) 보관용: [stem][L/R][fade]
        val carry = FloatArray(nStems * 2 * fade)
        val input = FloatArray(2 * seg)
        val outArr = FloatArray(nStems * 2 * seg)
        val readShorts = ShortArray(seg * 2)
        val shortBuf = ShortArray(seg * 2)
        var chunkIdx = 0

        // 입력을 열고 읽는 부분만 감싸서 추론 오류는 기존 CPU 재시도 경로로 보낸다.
        readInputWav { WavReader(inputWav) }.use { reader ->
            if (reader.sampleRate != sr || reader.channels != 2) {
                throw InvalidInputWavException(
                    "분리 입력은 ${sr}Hz 스테레오 WAV여야 합니다 (got ${reader.sampleRate}Hz/${reader.channels}ch)"
                )
            }
            val totalFrames = reader.totalFrames
            var written = 0L
            for (chunk in chunkPlan(totalFrames, seg)) {
                if (isCancelled()) throw CancellationException("사용자가 취소했습니다")
                val len = readInputWav { reader.read(chunk.pos, readShorts, chunk.len) }
                // 정상적인 마지막 구간의 길이도 chunkPlan이 이미 계산했다.
                if (len != chunk.len) {
                    throw InvalidInputWavException(
                        if (written == 0L && len == 0) "분리할 오디오 데이터가 없습니다"
                        else "분리 입력 WAV가 중간에 잘렸습니다"
                    )
                }
                if (planar) {
                    interleavedS16ToPlanar(readShorts, len, seg, input)
                } else {
                    interleavedS16ToFloat(readShorts, len, input)
                }

                val outCount = infer(input, outArr)

                if (isCancelled()) throw CancellationException("사용자가 취소했습니다")
                if (outCount != outArr.size || !isAllFinite(outArr)) {
                    throw IllegalStateException("${backend.name} 추론 출력이 비정상입니다 (count=$outCount/${outArr.size})")
                }

                val writable = chunk.writable
                for ((stem, writer) in writers) {
                    val si = stemIndex.getValue(stem)
                    val base = si * 2 * seg
                    val co = si * 2 * fade
                    for (j in 0 until writable) {
                        val w = weightAt(j, len, chunkIdx == 0, chunk.isLast, fade)
                        var vl = outArr[base + j * stride] * w
                        var vr = outArr[base + j * stride + rightOffset] * w
                        if (chunkIdx > 0 && j < fade) {
                            vl += carry[co + j]
                            vr += carry[co + fade + j]
                        }
                        shortBuf[j * 2] = DspChain.clampShort(vl)
                        shortBuf[j * 2 + 1] = DspChain.clampShort(vr)
                    }
                    if (!chunk.isLast) {
                        for (j in hop until len) {
                            val w = weightAt(j, len, chunkIdx == 0, false, fade)
                            carry[co + (j - hop)] = outArr[base + j * stride] * w
                            carry[co + fade + (j - hop)] = outArr[base + j * stride + rightOffset] * w
                        }
                    }
                    writer.writeShorts(shortBuf, writable * 2)
                }

                written += writable
                chunkIdx++
                onProgress((written.toFloat() / totalFrames).coerceIn(0f, 1f), "분리 중${backend.stageSuffix}… ${chunkIdx}구간")
            }
            if (isCancelled()) throw CancellationException("사용자가 취소했습니다")
            if (written == 0L) throw InvalidInputWavException("분리할 오디오 데이터가 없습니다")
        }
        completed = true
    } finally {
        closeWriters(writers.values, rethrow = completed)
    }
    if (isCancelled()) throw CancellationException("사용자가 취소했습니다")
    return writers.keys.associateWith { File(outDir, "${it.fileName}.wav") }
}

/** 16비트 스테레오 입력을 interleaved float로 변환하고 마지막 청크의 꼬리를 0으로 채운다. */
internal fun interleavedS16ToFloat(src: ShortArray, frames: Int, dst: FloatArray) {
    val samples = frames * 2
    for (i in 0 until samples) dst[i] = src[i] / 32768f
    dst.fill(0f, fromIndex = samples)
}

internal fun isAllFinite(values: FloatArray): Boolean = values.all { it.isFinite() }

/**
 * 전부 닫은 뒤 첫 닫기 실패를 던진다. 닫기 실패(남은 버퍼 flush·헤더 패치)를 삼키면
 * 잘린 스템이 분리 완료로 확정된다. 앞선 예외가 있으면([rethrow]=false) 그 예외를 가리지 않는다.
 */
internal fun closeWriters(writers: Collection<Closeable>, rethrow: Boolean) {
    val failure = writers.mapNotNull { runCatching { it.close() }.exceptionOrNull() }.firstOrNull()
    if (rethrow && failure != null) throw failure
}

/** [chunkPlan]의 한 걸음. [pos]에서 [len]프레임을 읽어 [writable]프레임을 기록한다 */
internal data class Chunk(
    val pos: Long,
    val len: Int,
    val writable: Int,
    val isLast: Boolean,
)

/**
 * 오버랩-애드 루프가 밟을 청크 순서. 루프와 테스트가 **같은 표**를 보게 하려고 분리했다.
 *
 * **기록 길이(writable)의 합은 [totalFrames]와 정확히 같아야 한다.** 어긋나면 스템이
 * 원본보다 길어져 AI ON 재생 길이가 AI OFF와 달라지고(StemWavSet이 가장 긴 스템을
 * 길이로 쓴다) 내보낸 파일도 함께 늘어난다.
 *
 * 예전 구현은 두 곳에서 초과 기록을 했다.
 *  - 남은 전체를 읽은 청크(`pos + len >= totalFrames`) 뒤에도 `pos += hop`이 아직
 *    끝보다 앞이면 루프가 한 바퀴 더 돌아 꼬리를 fade만큼 **다시 썼다**. 실기기 실측:
 *    3분35초 곡(9,486,336프레임)을 262144프레임 구간으로 분리하면 9,551,872프레임(+1.49초)이
 *    나오고 마지막 약 1.1초가 중복 재생됐다. 길이·세그먼트 조합에 따라 약 1/3의 곡에서 발생
 *  - 마지막 청크를 `maxOf(len, fade)`로 기록해 남은 프레임이 fade보다 적으면 곡 끝을
 *    넘겼다. 그 구간의 캐리는 0 패딩된 입력에서 나온 것이라 버려야 한다
 *
 * 그래서 마지막 청크는 읽은 만큼만 기록하고 거기서 멈춘다.
 */
internal fun chunkPlan(totalFrames: Long, seg: Int): List<Chunk> {
    val fade = seg / FADE_DIVISOR
    val hop = seg - fade
    val plan = ArrayList<Chunk>()
    var pos = 0L
    while (pos < totalFrames) {
        val len = minOf(seg.toLong(), totalFrames - pos).toInt()
        val isLast = pos + len >= totalFrames
        plan += Chunk(pos, len, if (isLast) len else hop, isLast)
        if (isLast) break
        pos += hop
    }
    return plan
}

/**
 * interleaved stereo s16 → 모델 입력 planar float [L(seg) | R(seg)].
 * [frames] 이후는 0 패딩(마지막 청크).
 */
internal fun interleavedS16ToPlanar(
    src: ShortArray,
    frames: Int,
    seg: Int,
    dst: FloatArray,
) {
    java.util.Arrays.fill(dst, 0f)
    var i = 0
    while (i < frames) {
        dst[i] = src[i * 2] / 32768f
        dst[seg + i] = src[i * 2 + 1] / 32768f
        i++
    }
}

/**
 * 크로스페이드 가중치.
 *  - 첫 구간: 램프인 없음(1로 시작)
 *  - 마지막 구간: 램프아웃 없음(1로 끝남)
 *  - 중간 구간: 앞뒤 [fade] 샘플씩 선형 램프 — 인접 구간 가중치 합 = 1
 */
internal fun weightAt(j: Int, len: Int, isFirst: Boolean, isLast: Boolean, fade: Int): Float {
    if (fade == 0) return 1f
    var w = 1f
    if (!isFirst && j < fade) w *= j.toFloat() / fade
    if (!isLast) {
        val dEnd = len - 1 - j
        if (dEnd < fade) w *= dEnd.toFloat() / fade
    }
    return w.coerceIn(0f, 1f)
}
