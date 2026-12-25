package com.bandmr.app.separation

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.annotation.VisibleForTesting
import com.bandmr.app.audio.Biquad
import com.bandmr.app.audio.DspChain
import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 임의 포맷 오디오 파일 → 44.1kHz 스테레오 PCM16 스트림 디코더 */
object AudioDecode {

    /**
     * [uri]를 디코딩·리샘플해 44.1kHz 스테레오 interleaved PCM16을 [sink]로 흘려보낸다.
     * 중간 raw 파일을 만들지 않는다 — 호출부가 [com.bandmr.app.audio.WavWriter] 등에
     * 바로 연결하면 디스크 쓰기와 피크 사용량이 절반이 된다.
     *
     * [sink]는 (버퍼, 유효 short 개수)를 받으며 버퍼는 호출 사이에 재사용된다(복사해서 쓸 것).
     * @return 디코딩된 총 프레임 수 (44.1k 기준)
     */
    fun decodeTo44kStereo(
        context: Context,
        uri: Uri,
        checkCancelled: () -> Unit = {},
        sink: (ShortArray, Int) -> Unit,
    ): Long {
        checkCancelled()
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        val out = ShortSink(sink)
        try {
            extractor.setDataSource(context, uri, null)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIndex = i; format = f; break
                }
            }
            if (trackIndex < 0 || format == null) error("오디오 트랙을 찾을 수 없습니다")
            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val isRawPcm = mime.equals(MediaFormat.MIMETYPE_AUDIO_RAW, ignoreCase = true)

            // audio/raw(WAV)에서는 KEY_PCM_ENCODING이 입력 인코딩 지정 키이므로 덮어쓰지 않는다.
            if (!isRawPcm) {
                format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            }
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            var inSr = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var inCh = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val fallbackEncoding = if (isRawPcm) {
                format.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }
            var pcmEncoding = runCatching {
                codec.outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING, fallbackEncoding)
            }.getOrDefault(fallbackEncoding)
            pcmBytesPerSample(pcmEncoding)
            val resampler = LinearResampler(inSr, PIPELINE_SAMPLE_RATE)

            var sawInputEos = false
            var outFrames = 0L
            val info = MediaCodec.BufferInfo()
            val mix = StereoMixBuf()
            var decodeBuf = ShortArray(0)

            decodeUntilEos(checkCancelled) {
                if (!sawInputEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val ib: ByteBuffer = codec.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(ib, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEos = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                var sawOutputEos = false
                when (val outIdx = codec.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = codec.outputFormat
                        inSr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        inCh = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        pcmEncoding = of.getInteger(MediaFormat.KEY_PCM_ENCODING, fallbackEncoding)
                        pcmBytesPerSample(pcmEncoding)
                        resampler.reset(inSr, PIPELINE_SAMPLE_RATE)
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> {}
                    // 그 밖의 음수(INFO_OUTPUT_BUFFERS_CHANGED 등)는 버퍼 인덱스가 아니다 — 무시하고 다시 받는다
                    else -> if (outIdx >= 0) {
                        val ob = codec.getOutputBuffer(outIdx)!!
                        // 출력 버퍼마다 배열을 새로 만들지 않고 재사용한다(곡당 수천 회 호출)
                        val needed = ob.remaining() / pcmBytesPerSample(pcmEncoding)
                        if (decodeBuf.size < needed) decodeBuf = ShortArray(needed)
                        val count = decodePcmToShorts(ob, pcmEncoding, decodeBuf)
                        codec.releaseOutputBuffer(outIdx, false)

                        outFrames += emitStereo44k(decodeBuf, count, inCh, resampler, out, mix)
                        sawOutputEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    }
                }
                sawOutputEos
            }
            // 리샘플 지연분 플러시 (마지막 샘플 손실 방지)
            outFrames += resampler.flushTo(out)
            out.flush()
            return outFrames
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /** 출력 버퍼 유무와 무관하게 매 디코드 반복 및 마지막 출력 뒤에 취소를 확인한다. */
    internal inline fun decodeUntilEos(checkCancelled: () -> Unit, decodeStep: () -> Boolean) {
        do {
            checkCancelled()
        } while (!decodeStep())
        checkCancelled()
    }

    internal fun pcmBytesPerSample(encoding: Int): Int = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> 1
        AudioFormat.ENCODING_PCM_16BIT -> 2
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        AudioFormat.ENCODING_PCM_32BIT,
        AudioFormat.ENCODING_PCM_FLOAT -> 4
        else -> error("지원하지 않는 PCM 인코딩입니다 ($encoding)")
    }

    @VisibleForTesting
    internal fun decodePcmToShorts(ob: ByteBuffer, encoding: Int, dst: ShortArray): Int {
        ob.order(ByteOrder.LITTLE_ENDIAN)
        val stride = pcmBytesPerSample(encoding)
        val count = ob.remaining() / stride
        when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> {
                for (i in 0 until count) dst[i] = ob.short
            }
            AudioFormat.ENCODING_PCM_FLOAT -> {
                for (i in 0 until count) dst[i] = DspChain.clampShort(ob.float)
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                for (i in 0 until count) {
                    ob.get()
                    val mid = ob.get().toInt() and 0xFF
                    val hi = ob.get().toInt()
                    dst[i] = ((hi shl 8) or mid).toShort()
                }
            }
            AudioFormat.ENCODING_PCM_32BIT -> {
                for (i in 0 until count) dst[i] = (ob.int shr 16).toShort()
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                for (i in 0 until count) dst[i] = (((ob.get().toInt() and 0xFF) - 128) shl 8).toShort()
            }
        }
        return count
    }

    /**
     * 샘플 단위 출력을 모아 청크로 내보낸다. 프레임마다 람다를 부르면 Short 박싱 비용이 크므로
     * 버퍼가 찰 때만 호출한다. 단일 스레드 전용.
     */
    @VisibleForTesting
    internal class ShortSink(private val sink: (ShortArray, Int) -> Unit) {
        private val buf = ShortArray(SINK_BUF)
        private var n = 0

        fun add(v: Short) {
            buf[n++] = v
            if (n == buf.size) flush()
        }

        fun flush() {
            if (n == 0) return
            sink(buf, n)
            n = 0
        }
    }

    /** 디코딩 세션 동안 재사용하는 스테레오 변환 버퍼. 세션당 1개여야 한다(스레드 간 공유 금지) */
    @VisibleForTesting
    internal class StereoMixBuf {
        var l = FloatArray(0)
            private set
        var r = FloatArray(0)
            private set

        fun ensure(frames: Int) {
            if (l.size < frames) {
                l = FloatArray(frames)
                r = FloatArray(frames)
            }
        }
    }

    /**
     * 디코딩된 interleaved shorts([count]개, ch채널)를 리샘플+스테레오 변환해 [out]으로 내보낸다.
     * L/R 버퍼는 [StereoMixBuf]를 재사용한다(출력 버퍼마다 재할당하지 않음).
     * [data]는 호출 사이에 재사용되므로 [count] 밖의 잔여 데이터를 절대 읽지 말 것
     * (`AudioDecodeSinkTest`가 이 계약을 고정한다).
     * @return 기록된 출력 프레임 수
     */
    @VisibleForTesting
    internal fun emitStereo44k(
        data: ShortArray,
        count: Int,
        channels: Int,
        resampler: LinearResampler,
        out: ShortSink,
        mix: StereoMixBuf,
    ): Long {
        val framesIn = count / channels.coerceAtLeast(1)
        if (framesIn == 0) return 0
        mix.ensure(framesIn)
        val l = mix.l
        val r = mix.r
        when (channels) {
            1 -> for (i in 0 until framesIn) {
                val v = data[i] / 32768f
                l[i] = v; r[i] = v
            }
            2 -> for (i in 0 until framesIn) {
                l[i] = data[i * 2] / 32768f
                r[i] = data[i * 2 + 1] / 32768f
            }
            else -> for (i in 0 until framesIn) {
                var sumL = 0f
                var sumR = 0f
                for (c in 0 until channels) {
                    val v = data[i * channels + c] / 32768f
                    if (c % 2 == 0) sumL += v else sumR += v
                }
                // 좌/우에 실제로 합산된 항 수로 나눈다. (channels+1)/2f처럼 실수 나눗셈을 쓰면
                // 짝수 채널에서 나눗수가 항 수와 0.5씩 어긋나(4ch: L÷2.5 vs R÷1.5) 좌우
                // 불균형이 +4.4dB 벌어지고(우측은 정상 대비 +2.5dB) clampShort 포화로
                // 왜곡까지 일으킨다. Int 나눗셈이라 항 수가 어긋난 홀수 채널(3ch: L 2항/R 1항)은
                // 기존과 비트 단위로 같다.
                val leftCount = (channels + 1) / 2
                val rightCount = channels / 2
                l[i] = sumL / leftCount; r[i] = sumR / rightCount
            }
        }
        return resampler.processTo(l, r, framesIn, out)
    }

    /**
     * 스트리밍 선형 보간 리샘플러 (블록 경계 처리 포함).
     * 다운샘플링 시 2단 바이쿼드 안티에일리어싱 필터를 적용한다.
     */
    class LinearResampler(inRate: Int, outRate: Int) {
        private var step = inRate.toDouble() / outRate
        private var pos = 0.0
        private var base = 0L
        private var len = 0
        private var curL = FloatArray(0)
        private var curR = FloatArray(0)
        private var hist1L = 0f; private var hist1R = 0f
        private var hist2L = 0f; private var hist2R = 0f
        private var hasHist = false
        private var aaL: List<Biquad> = emptyList()
        private var aaR: List<Biquad> = emptyList()

        init {
            setupAntiAlias(inRate, outRate)
        }

        /** 다운샘플링(-12dB/oct × 2단) 시에만 동작하는 저역통과 프리필터 */
        private fun setupAntiAlias(inRate: Int, outRate: Int) {
            if (inRate > outRate) {
                val cutoff = outRate * AA_CUTOFF_RATIO
                fun makeStages(): List<Biquad> = List(2) { Biquad() }.onEach {
                    it.setLowPass(inRate.toFloat(), cutoff, 0.707f)
                }
                aaL = makeStages()
                aaR = makeStages()
            } else {
                aaL = emptyList()
                aaR = emptyList()
            }
        }

        fun reset(inRate: Int, outRate: Int) {
            step = inRate.toDouble() / outRate
            pos = 0.0
            base = 0L
            baseOfNextBlock = 0L // 미리셋 시 다음 process가 스테일 base로 폭주한다
            len = 0
            hasHist = false
            setupAntiAlias(inRate, outRate)
        }

        fun process(l: FloatArray, r: FloatArray, n: Int, sink: (Float, Float) -> Unit): Long =
            processLoop(l, r, n, sink)

        /** 람다/Pair 박싱 없이 [ShortSink]로 직접 클램프·기록한다(프로덕션 디코드 핫패스). */
        internal fun processTo(l: FloatArray, r: FloatArray, n: Int, out: ShortSink): Long =
            processLoop(l, r, n) { lo, ro ->
                out.add(DspChain.clampShort(lo))
                out.add(DspChain.clampShort(ro))
            }

        /** 마지막 블록 처리 후 남은 출력 샘플 플러시 */
        fun flush(sink: (Float, Float) -> Unit): Long =
            flushLoop(sink)

        /** [flush]의 박싱 없는 [ShortSink] 직결판. */
        internal fun flushTo(out: ShortSink): Long =
            flushLoop { lo, ro ->
                out.add(DspChain.clampShort(lo))
                out.add(DspChain.clampShort(ro))
            }

        private inline fun processLoop(
            l: FloatArray,
            r: FloatArray,
            n: Int,
            emit: (Float, Float) -> Unit,
        ): Long {
            curL = l; curR = r
            aaL.forEach { f -> for (i in 0 until n) l[i] = f.process(l[i]) }
            aaR.forEach { f -> for (i in 0 until n) r[i] = f.process(r[i]) }
            base = baseOfNextBlock
            len = n
            baseOfNextBlock += n
            var emitted = 0L
            val limit = base + n - 1
            while (pos < limit) {
                val i0 = pos.toLong()
                val frac = (pos - i0).toFloat()
                val al = sampleL(i0)
                val ar = sampleR(i0)
                val bl = sampleL(i0 + 1)
                val br = sampleR(i0 + 1)
                emit(al + (bl - al) * frac, ar + (br - ar) * frac)
                pos += step
                emitted++
            }
            // 블록 말미 2프레임 히스토리 저장
            if (n >= 2) {
                hist2L = l[n - 2]; hist2R = r[n - 2]
                hist1L = l[n - 1]; hist1R = r[n - 1]
                hasHist = true
            }
            return emitted
        }

        private inline fun flushLoop(emit: (Float, Float) -> Unit): Long {
            if (!hasHist || len == 0) return 0
            var emitted = 0L
            val lastIdx = base + len - 1
            while (pos <= lastIdx) {
                val i0 = pos.toLong()
                val frac = (pos - i0).toFloat()
                val al = sampleL(i0)
                val ar = sampleR(i0)
                val bl: Float
                val br: Float
                if (i0 + 1 > lastIdx) {
                    bl = 0f
                    br = 0f
                } else {
                    bl = sampleL(i0 + 1)
                    br = sampleR(i0 + 1)
                }
                emit(al + (bl - al) * frac, ar + (br - ar) * frac)
                pos += step
                emitted++
            }
            return emitted
        }

        private fun sampleL(idx: Long): Float =
            if (idx >= base) curL[(idx - base).toInt()]
            else when (idx - (base - 1)) {
                0L -> hist1L
                -1L -> hist2L
                else -> 0f
            }

        private fun sampleR(idx: Long): Float =
            if (idx >= base) curR[(idx - base).toInt()]
            else when (idx - (base - 1)) {
                0L -> hist1R
                -1L -> hist2R
                else -> 0f
            }

        private var baseOfNextBlock = 0L

        companion object {
            /** 컷오프 = 출력 나이퀴스트(outRate/2)의 90% */
            private const val AA_CUTOFF_RATIO = 0.45f
        }
    }

    /** 싱크 호출 단위(short). 16k short = 32KB */
    @VisibleForTesting
    internal const val SINK_BUF = 16 * 1024
}

