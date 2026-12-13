package com.bandmr.app.separation

import com.bandmr.app.audio.DspChain
import com.bandmr.app.audio.WavReader
import com.bandmr.app.audio.WavWriter
import com.bandmr.app.data.Stem
import com.bandmr.app.separation.DemucsSeparator.Companion.FADE_DIVISOR
import com.bandmr.app.separation.DemucsSeparator.Companion.chunkPlan
import com.bandmr.app.separation.DemucsSeparator.Companion.closeWriters
import com.bandmr.app.separation.DemucsSeparator.Companion.interleavedS16ToPlanar
import com.bandmr.app.separation.DemucsSeparator.Companion.isAllFinite
import com.bandmr.app.separation.DemucsSeparator.Companion.weightAt
import com.bandmr.app.separation.DemucsSeparator.ExecutionBackend
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.CancellationException

internal class InvalidInputWavException(message: String, cause: Throwable? = null) :
    IOException(message, cause)

// 입력을 열고 읽는 부분만 감싸서 추론 오류는 기존 CPU 재시도 경로로 보낸다.
private inline fun <T> readInputWav(block: () -> T): T = try {
    block()
} catch (e: FileNotFoundException) {
    // 정리로 사라진 캐시는 손상으로 처리하지 않는다. 같은 경로에 새 캐시가 생길 수 있다.
    throw e
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    throw InvalidInputWavException(e.message ?: "분리 입력 WAV를 읽을 수 없습니다", e)
}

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
