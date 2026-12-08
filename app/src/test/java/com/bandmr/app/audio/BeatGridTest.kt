package com.bandmr.app.audio

import com.bandmr.app.rhythm.findBeats
import com.bandmr.app.rhythm.snapToBeats
import org.junit.Assert.*
import org.junit.Test

class BeatGridTest {
    @Test
    fun `16박 카운트인은 여덟 초 동안 클릭한 뒤 기준 박으로 이어진다`() {
        val target = 44_100L
        val period = 22_050L
        val beats = MetronomeSettings.MAX_COUNT_IN_BEATS
        val plan = BeatGrid.manual(120.0, target).countIn(target, beats)
        assertEquals(16, beats)
        assertEquals(target - 8 * 44_100, plan.firstFrame)
        assertEquals(target, plan.endFrame)
        for (i in 0 until beats) {
            val tick = plan.firstFrame + i * period
            val output = ShortArray(400 * 2)
            assertEquals(i + 1, plan.beatNumber(tick))
            plan.render(output, tick, 400, 60)
            assertTrue(output.any { it != 0.toShort() })
        }
    }

    @Test
    fun `클릭 믹스는 청크 경계와 무관하고 꺼지면 원본 PCM과 같다`() {
        val grid = BeatGrid.manual(120.0, 740)
        val frames = 45000
        val input = ShortArray(frames * 2) { (it % 800 - 400).toShort() }
        val unsegmented = input.copyOf()
        grid.mixClicks(unsegmented, 0, frames, 60)
        val segmented = input.copyOf()
        for (start in 0 until frames step 1024) {
            val end = minOf(start + 1024, frames)
            val chunk = input.copyOfRange(start * 2, end * 2)
            grid.mixClicks(chunk, start.toLong(), end - start, 60)
            chunk.copyInto(segmented, start * 2)
        }
        assertArrayEquals(unsegmented, segmented)
        assertFalse(input.contentEquals(segmented))
        grid.mixClicks(input, 0, frames, 0)
        assertArrayEquals(ShortArray(frames * 2) { (it % 800 - 400).toShort() }, input)
    }

    @Test
    fun `카운트인 표시가 큐의 재생 헤드에 맞고 A B 랩 뒤에는 위치를 다시 매핑한다`() {
        val grid = BeatGrid.manual(120.0, 100)
        val plan = grid.countIn(100, 4)
        val clock = QueuedBeatClock()
        val leadFrames = (plan.endFrame - plan.firstFrame).toInt()
        clock.record(0u, 0, plan.firstFrame, leadFrames, plan)
        clock.record(0u, leadFrames.toLong(), 100, 300, null)
        clock.record(0u, leadFrames + 300L, 100, 300, null)
        val lead = clock.at((leadFrames - 1).toUInt())!!
        assertEquals(4, lead.countIn!!.beatNumber(lead.frame))
        assertEquals(399L, clock.at((leadFrames + 299).toUInt())!!.frame)
        assertEquals(100L, clock.at((leadFrames + 300).toUInt())!!.frame)
        assertNull(clock.at((leadFrames + 300).toUInt())!!.countIn)
        clock.clear()
        assertNull(clock.at(0u))
    }

    @Test
    fun `50 fps 분석 결과를 원곡의 박과 BPM으로 저장한다`() {
        val logits = FloatArray(85) { -1f }
        listOf(6, 31, 56, 81).forEach { logits[it] = 3f }
        logits[32] = 2f
        val beats = findBeats(logits, 100000L)
        assertArrayEquals(longArrayOf(5292L, 27342L, 49392L, 71442L), beats)
        val grid = BeatGrid.fromPositions(BeatGrid.encodePositions(beats))!!
        assertEquals(120.0, grid.bpm, 0.0001)
        assertEquals(5292L, grid.anchorFrame)
    }

    @Test
    fun `50 fps 양자화로 두 프레임 간격에 걸친 곡도 정수 BPM으로 반올림한다`() {
        // 140 BPM은 50fps에서 약 21.43프레임(21프레임과 22프레임이 섞임)
        val frameStep = PIPELINE_SAMPLE_RATE / 50L
        val beats = LongArray(40) { i ->
            val frameIndex = (i * (50.0 * 60.0 / 140.0)).toLong()
            frameIndex * frameStep
        }
        val grid = BeatGrid.fromPositions(BeatGrid.encodePositions(beats))!!
        assertEquals(140.0, grid.bpm, 0.0001)
    }

    @Test
    fun `재생 헤드가 뒤로 흔들려도 QueuedBeatClock 스팬을 지우지 않는다`() {
        val clock = QueuedBeatClock()
        clock.record(100u, 0, 0, 500, null)
        // HAL 지터로 playbackHead가 이전 값보다 작게 읽혀도 언더플로로 스팬을 날리지 않아야 한다.
        assertEquals(100L, clock.at(99u)?.frame)
        assertEquals(200L, clock.at(200u)?.frame)
        assertNull(clock.at(500u))
    }

    @Test
    fun `잘못된 박 위치 배열은 거부하고 수동 BPM은 안전 범위로 고정한다`() {
        assertNull(BeatGrid.fromPositions(ByteArray(Long.SIZE_BYTES * 2)))
        assertNull(BeatGrid.fromPositions(ByteArray(Long.SIZE_BYTES * 3 + 1)))
        assertNull(BeatGrid.fromPositions(BeatGrid.encodePositions(longArrayOf(-1L, 22050L, 44100L))))
        assertNull(BeatGrid.fromPositions(BeatGrid.encodePositions(longArrayOf(0L, 22050L, 22050L))))
        // 300 BPM 초과(간격 100프레임) 거부
        assertNull(BeatGrid.fromPositions(BeatGrid.encodePositions(longArrayOf(0L, 100L, 200L))))

        assertEquals(BeatGrid.DEFAULT_BPM, BeatGrid.manual(Double.NaN, 0).bpm, 0.0001)
        assertEquals(BeatGrid.bpmRange.start, BeatGrid.manual(0.0, 0).bpm, 0.0001)
        assertEquals(BeatGrid.bpmRange.endInclusive, BeatGrid.manual(999.0, 0).bpm, 0.0001)
    }

    @Test
    fun `비유한 로짓이나 곡 길이 밖 박은 findBeats에서 제외한다`() {
        val nanLogits = FloatArray(10) { 1f }.also { it[5] = Float.NaN }
        assertEquals(0, findBeats(nanLogits, 100000L).size)

        val logits = FloatArray(10) { -1f }.also {
            it[1] = 2f // frame 882
            it[8] = 2f // frame 7056
        }
        assertArrayEquals(longArrayOf(882L), findBeats(logits, 5000L))
    }

    @Test
    fun `분석된 박의 이상치 간격은 카운트인에서 곡 템포로 대체한다`() {
        val period = 22_050L // 120 BPM
        // 0..1 사이만 비정상적으로 긴 5*period 간격, 나머지는 정상 period
        val beats = longArrayOf(0L, period * 5, period * 6, period * 7, period * 8)
        val grid = BeatGrid.fromPositions(BeatGrid.encodePositions(beats))!!
        val plan = grid.countIn(0L, 4)
        assertEquals(-4 * period, plan.firstFrame)
        assertEquals(0L, plan.endFrame)
    }

    @Test
    fun `마지막 분석 박 뒤의 카운트인은 마지막 박에서 이어 센 박에 맞춘다`() {
        val period = 22_050L // 120 BPM
        val last = 4 * period + 300
        val grid = BeatGrid.fromPositions(
            BeatGrid.encodePositions(longArrayOf(0, period, 2 * period, 3 * period, last)),
        )!!
        val target = 100_000L
        val nextBeat = last + period
        val plan = grid.countIn(target, 4)
        assertEquals(nextBeat - 4 * period, plan.firstFrame)
        assertEquals(target, plan.endFrame)
        assertEquals(0f, grid.phase(nextBeat).beatProgress, 0f)
        assertEquals(1, grid.phase(nextBeat).beatInBar)
    }

    @Test
    fun `박 바로 뒤에서 시작하는 카운트인은 그 박에 들어온 것으로 보고 한 박 앞에서 센다`() {
        val period = 22_050L // 120 BPM
        val anchor = 100_000L
        val grid = BeatGrid.manual(120.0, anchor)

        // 박에서 300프레임 뒤: 지난 박까지 세면 마지막 클릭이 곡 시작에 잘린다.
        val snapped = grid.countIn(anchor + 300, 4)
        assertEquals(anchor - 4 * period, snapped.firstFrame)
        assertEquals(anchor + 300, snapped.endFrame)
        val frames = (snapped.endFrame - snapped.firstFrame).toInt()
        val pcm = ShortArray(frames * 2)
        snapped.render(pcm, snapped.firstFrame, frames, 100)
        val onsets = (0 until frames).filter { i ->
            pcm[i * 2] != 0.toShort() && (maxOf(0, i - 2_000) until i).all { pcm[it * 2] == 0.toShort() }
        }
        assertEquals(4, onsets.size)
        // 곡이 들어오는 박(anchor)에는 카운트인 클릭을 치지 않는다.
        assertTrue(((3 * period + 2_000).toInt() until frames).all { pcm[it * 2] == 0.toShort() })
        assertEquals(4, snapped.beatNumber(snapped.endFrame - 1))
        assertEquals(0, snapped.phase(snapped.endFrame - 1).beatInBar)

        // 박에서 충분히 지난 곳은 지난 박까지 센다.
        assertEquals(anchor - 3 * period, grid.countIn(anchor + 2_000, 4).firstFrame)
    }

    @Test
    fun `수동·분석·카운트인 phase는 4박 인덱스와 0에서 1 진행률을 연속 계산한다`() {
        val period = 22_050L // 120 BPM
        val manual = BeatGrid.manual(120.0, 0L)
        val p0 = manual.phase(0L)
        assertEquals(0, p0.beatInBar)
        assertEquals(0f, p0.beatProgress, 0.001f)
        val pHalf = manual.phase(period + period / 2)
        assertEquals(1, pHalf.beatInBar)
        assertEquals(0.5f, pHalf.beatProgress, 0.001f)
        val pWrap = manual.phase(period * 4)
        assertEquals(0, pWrap.beatInBar)
        assertEquals(0f, pWrap.beatProgress, 0.001f)

        val detected = BeatGrid.fromPositions(
            BeatGrid.encodePositions(longArrayOf(1000L, 1000L + period, 1000L + period * 2, 1000L + period * 3, 1000L + period * 4)),
        )!!
        val d2 = detected.phase(1000L + period * 2 + period / 4)
        assertEquals(2, d2.beatInBar)
        assertEquals(0.25f, d2.beatProgress, 0.001f)
        val dBefore = detected.phase(1000L - period / 2)
        assertEquals(3, dBefore.beatInBar)
        assertEquals(0.5f, dBefore.beatProgress, 0.001f)

        val countIn = manual.countIn(0L, 4)
        val c3 = countIn.phase(countIn.firstFrame + period * 2 + period / 2)
        assertEquals(2, c3.beatInBar)
        assertEquals(0.5f, c3.beatProgress, 0.001f)
    }

    @Test
    fun `분석된 타격 프레임에서 다음 박의 진행률이 바로 0이 된다`() {
        val beats = longArrayOf(1_000, 22_100, 44_150, 65_800, 88_500)
        val grid = BeatGrid.fromPositions(BeatGrid.encodePositions(beats))!!

        beats.forEachIndexed { index, tick ->
            val before = grid.phase(tick - 1)
            assertEquals(Math.floorMod(index - 1, BeatGrid.BAR_BEATS), before.beatInBar)
            assertTrue(before.beatProgress > 0.99f)

            val strike = grid.phase(tick)
            assertEquals(index % BeatGrid.BAR_BEATS, strike.beatInBar)
            assertEquals(0f, strike.beatProgress, 0f)
        }
    }

    @Test
    fun `리듬 스크롤은 불규칙한 분석 박의 실제 시간 간격을 표시한다`() {
        val period = 22_050L
        val beats = longArrayOf(0, period, 2 * period, 3 * period, 5 * period, 6 * period)
        val grid = BeatGrid.fromPositions(BeatGrid.encodePositions(beats))!!

        val approaching = grid.scrollBeats(2 * period + period / 2)!!
        assertEquals(listOf(ScrollBeat(0.5f, false), ScrollBeat(2.5f, true)), approaching)

        val atStrike = grid.scrollBeats(3 * period)!!
        assertEquals(listOf(ScrollBeat(0f, false), ScrollBeat(2f, true), ScrollBeat(3f, false)), atStrike)

        val afterStrike = grid.scrollBeats(3 * period + 10)!!
        assertEquals(atStrike.size, afterStrike.size)
        atStrike.zip(afterStrike).forEach { (at, after) ->
            assertEquals(at.distance - 10f / period, after.distance, 0.0001f)
            assertEquals(at.firstInBar, after.firstInBar)
        }
        assertTrue(grid.scrollBeats(7 * period)!!.isEmpty())
        assertNull(BeatGrid.manual(120.0, 0).scrollBeats(0))
    }

    @Test
    fun `다운비트가 있으면 못갖춘마디도 마디 첫 박을 맞추고 카운트인 표시가 본곡으로 이어진다`() {
        val period = 22_050L // 120 BPM
        val beats = LongArray(10) { it * period }
        val grid = BeatGrid.fromPositions(
            BeatGrid.encodePositions(beats),
            BeatGrid.encodePositions(longArrayOf(2 * period, 6 * period)),
        )!!

        assertEquals(listOf(2, 3, 0, 1, 2, 3, 0, 1, 2, 3), beats.map { grid.phase(it).beatInBar })
        assertEquals(4, grid.barBeats)
        // 분석된 박 바깥도 같은 마디 위치에서 이어 센다.
        assertEquals(1, grid.phase(-period).beatInBar)
        assertEquals(0, grid.phase(10 * period).beatInBar)
        assertEquals(listOf(false, false, true), grid.scrollBeats(0)!!.take(3).map { it.firstInBar })

        val intoPickup = grid.countIn(0, 4)
        assertEquals(2, intoPickup.phase(intoPickup.firstFrame).beatInBar)
        assertEquals(1, intoPickup.phase(intoPickup.endFrame - 1).beatInBar)
        val intoDownbeat = grid.countIn(2 * period, 4)
        assertEquals(0, intoDownbeat.phase(intoDownbeat.firstFrame).beatInBar)
        assertEquals(3, intoDownbeat.phase(intoDownbeat.endFrame - 1).beatInBar)
    }

    @Test
    fun `마디 길이는 가장 흔한 다운비트 간격을 쓰고 놓친 다운비트는 이어 센다`() {
        val period = 22_050L
        val beats = LongArray(15) { it * period }
        // 3박 마디. 10번째 박의 다운비트는 놓쳤다.
        val downbeats = longArrayOf(1, 4, 7, 13).map { it * period }.toLongArray()
        val grid = BeatGrid.fromPositions(BeatGrid.encodePositions(beats), BeatGrid.encodePositions(downbeats))!!

        assertEquals(3, grid.barBeats)
        assertEquals(
            listOf(2, 0, 1, 2, 0, 1, 2, 0, 1, 2, 0, 1, 2, 0, 1),
            beats.map { grid.phase(it).beatInBar },
        )
        // 마디 길이가 홀수여도 진자는 박마다 방향을 바꾼다.
        assertEquals(List(15) { it % 2 != 0 }, beats.map { grid.phase(it).oddBeat })
    }

    @Test
    fun `다운비트가 없거나 박과 맞지 않으면 첫 박부터 4박씩 센다`() {
        val period = 22_050L
        val positions = BeatGrid.encodePositions(LongArray(6) { it * period })
        for (downbeats in listOf(null, ByteArray(0), ByteArray(3), BeatGrid.encodePositions(longArrayOf(123L)))) {
            val grid = BeatGrid.fromPositions(positions, downbeats)!!
            assertEquals(listOf(0, 1, 2, 3, 0, 1), (0 until 6).map { grid.phase(it * period).beatInBar })
            assertEquals(4, grid.barBeats)
        }
    }

    @Test
    fun `다운비트는 가장 가까운 박으로 옮기고 겹치면 하나로 합친다`() {
        val beats = longArrayOf(0, 100, 200, 300)
        assertArrayEquals(
            longArrayOf(0, 100, 200, 300),
            snapToBeats(longArrayOf(-20, 10, 150, 151, 290, 1_000), beats),
        )
        assertEquals(0, snapToBeats(longArrayOf(10), LongArray(0)).size)
    }
}
