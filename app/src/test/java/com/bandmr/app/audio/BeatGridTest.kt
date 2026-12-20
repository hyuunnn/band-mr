package com.bandmr.app.audio

import com.bandmr.app.rhythm.BeatAnalyzer
import com.bandmr.app.rhythm.findBeats
import com.bandmr.app.rhythm.snapToBeats
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.roundToLong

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
    fun `서브비트 클릭은 수동 BPM에서 8분·셋잇단·16분 위치에 정박보다 낮고 짧은 톤으로 섞인다`() {
        val period = 22_050L // 120 BPM
        val anchor = 1_000L
        val grid = BeatGrid.manual(120.0, anchor)
        val frames = (anchor + period * 2 + 1_000).toInt()

        fun detectOnsets(pcm: ShortArray): List<Int> = (0 until frames).filter { f ->
            pcm[f * 2] != 0.toShort() && (maxOf(0, f - 1_000) until f).all { pcm[it * 2] == 0.toShort() }
        }

        fun peakAround(pcm: ShortArray, start: Int, window: Int): Int =
            (start until minOf(frames, start + window)).maxOf { kotlin.math.abs(pcm[it * 2].toInt()) }

        fun durationAround(pcm: ShortArray, start: Int, window: Int): Int {
            val last = (start until minOf(frames, start + window)).last { pcm[it * 2] != 0.toShort() }
            return last - start + 1
        }

        val quarterPcm = ShortArray(frames * 2)
        grid.mixClicks(quarterPcm, 0, frames, 100, subdivision = 1)
        assertEquals(listOf(anchor.toInt() + 1, (anchor + period).toInt() + 1, (anchor + period * 2).toInt() + 1), detectOnsets(quarterPcm))

        // 허용 범위 밖 값은 정박(1)으로 정규화한다.
        for (invalid in intArrayOf(-1, 0, 5)) {
            val invalidPcm = ShortArray(frames * 2)
            grid.mixClicks(invalidPcm, 0, frames, 100, subdivision = invalid)
            assertArrayEquals("subdivision=$invalid", quarterPcm, invalidPcm)
        }

        val beatPeak = peakAround(quarterPcm, anchor.toInt(), 800)
        val beatDuration = durationAround(quarterPcm, anchor.toInt(), 800)

        for (div in intArrayOf(2, 3, 4)) {
            val pcm = ShortArray(frames * 2)
            grid.mixClicks(pcm, 0, frames, 100, subdivision = div)
            val expected = buildList {
                for (b in 0..2) {
                    val beat = anchor + b * period
                    add(beat.toInt() + 1)
                    if (b < 2) {
                        for (s in 1 until div) {
                            add((beat + (period.toDouble() * s / div).roundToLong()).toInt() + 1)
                        }
                    }
                }
            }
            assertEquals("div=$div", expected, detectOnsets(pcm))

            val firstSub = (anchor + (period.toDouble() / div).roundToLong()).toInt()
            val subPeak = peakAround(pcm, firstSub, 800)
            val subDuration = durationAround(pcm, firstSub, 800)
            assertTrue("div=$div 서브비트 음량은 정박보다 낮아야 한다 ($subPeak vs $beatPeak)", subPeak in 1 until beatPeak)
            assertTrue("div=$div 서브비트 길이는 정박보다 짧아야 한다 ($subDuration vs $beatDuration)", subDuration in 1 until beatDuration)
        }
    }

    @Test
    fun `서브비트 클릭 믹스는 수동과 분석 박 모두에서 청크 경계와 무관하다`() {
        val manual = BeatGrid.manual(120.0, 740)
        val detectedBeats = longArrayOf(2_000L, 24_050L, 46_800L, 68_100L, 90_150L)
        val detected = BeatGrid.fromPositions(BeatGrid.encodePositions(detectedBeats))!!

        for ((name, grid, startOffset) in listOf(
            Triple("manual", manual, -2_048L),
            Triple("detected", detected, 0L),
            Triple("detected-negative", detected, -2_048L),
        )) {
            val frames = 95_000
            val base = ShortArray(frames * 2) { (it % 800 - 400).toShort() }
            for (div in intArrayOf(1, 2, 3, 4)) {
                val whole = base.copyOf()
                grid.mixClicks(whole, startOffset, frames, 75, subdivision = div)
                for (chunkSize in intArrayOf(1024, 333)) {
                    val segmented = base.copyOf()
                    for (offset in 0 until frames step chunkSize) {
                        val end = minOf(offset + chunkSize, frames)
                        val chunk = base.copyOfRange(offset * 2, end * 2)
                        grid.mixClicks(chunk, startOffset + offset, end - offset, 75, subdivision = div)
                        chunk.copyInto(segmented, offset * 2)
                    }
                    assertArrayEquals("$name div=$div chunk=$chunkSize", whole, segmented)
                }
            }
        }
    }

    @Test
    fun `분석 박의 서브비트는 인접 박 구간을 선형 등분하고 긴 브레이크 구간과 범위 밖에서는 생략한다`() {
        val period = 22_050L // 120 BPM
        // 0..1 정상(22050), 1..2 느린 박(24000, 1.09배), 2..3 빠른 박(20000, 0.91배),
        // 3..4 긴 브레이크(44100, 2.0배 > 1.45배), 4..5 정상(22050)
        val ticks = longArrayOf(
            5_000L,
            5_000L + period,
            5_000L + period + 24_000L,
            5_000L + period + 24_000L + 20_000L,
            5_000L + period + 24_000L + 20_000L + period * 2,
            5_000L + period + 24_000L + 20_000L + period * 3,
        )
        val grid = BeatGrid.fromPositions(BeatGrid.encodePositions(ticks))!!
        val frames = (ticks.last() + period).toInt()

        for (div in intArrayOf(2, 3, 4)) {
            val pcm = ShortArray(frames * 2)
            grid.mixClicks(pcm, 0, frames, 100, subdivision = div)
            val onsets = (0 until frames).filter { f ->
                pcm[f * 2] != 0.toShort() && (maxOf(0, f - 1_000) until f).all { pcm[it * 2] == 0.toShort() }
            }
            val expected = buildList {
                for (i in ticks.indices) {
                    add(ticks[i].toInt() + 1)
                    if (i + 1 < ticks.size && i != 3) {
                        val span = ticks[i + 1] - ticks[i]
                        for (s in 1 until div) {
                            add((ticks[i] + (span.toDouble() * s / div).roundToLong()).toInt() + 1)
                        }
                    }
                }
            }
            assertEquals("div=$div", expected, onsets)

            // 첫 박 앞과 긴 브레이크 내부, 마지막 박 뒤에는 서브비트가 생기지 않는다.
            assertTrue("div=$div 첫 박 앞 무음", (0 until ticks[0].toInt()).all { pcm[it * 2] == 0.toShort() })
            assertTrue("div=$div 브레이크 구간 무음", ((ticks[3] + 800).toInt() until ticks[4].toInt()).all { pcm[it * 2] == 0.toShort() })
            assertTrue("div=$div 마지막 박 뒤 무음", ((ticks.last() + 800).toInt() until frames).all { pcm[it * 2] == 0.toShort() })
        }
    }

    @Test
    fun `분석 박의 극단적으로 짧은 구간은 클릭이 겹치는 분할만 생략한다`() {
        val period = 11_025L // 240 BPM
        val fastSpan = 2_600L // 16분(4 * 678 = 2,712) 미만, 8분(2 * 678 = 1,356) 이상
        // 한 마디(4박 = 44,100) 넘게 이어지는 빠른 구간은 pruneSubBeats가 유지한다.
        val ticks = ArrayList<Long>()
        var t = 1_000L
        repeat(24) {
            ticks += t
            t += period
        }
        val fastStartIndex = ticks.size
        repeat(20) {
            ticks += t
            t += fastSpan
        }
        val fastEndIndex = ticks.size
        repeat(8) {
            ticks += t
            t += period
        }
        ticks += t
        val beatArray = ticks.toLongArray()
        val grid = BeatGrid.fromPositions(BeatGrid.encodePositions(beatArray))!!
        assertEquals(240.0, grid.bpm, 0.0001)

        val fastStart = beatArray[fastStartIndex]
        val fastEnd = beatArray[fastEndIndex]
        val frames = (fastEnd - fastStart + 2_000).toInt()

        // 16분 분할(div=4): fastSpan(2,600) < 4 * 678 이므로 빠른 구간에서는 정박만 울린다.
        val sixteenthPcm = ShortArray(frames * 2)
        grid.mixClicks(sixteenthPcm, fastStart, frames, 100, subdivision = 4)
        val sixteenthOnsets = (0 until (fastEnd - fastStart).toInt()).filter { f ->
            sixteenthPcm[f * 2] != 0.toShort() && (maxOf(0, f - 500) until f).all { sixteenthPcm[it * 2] == 0.toShort() }
        }
        val expectedBeatsOnly = (fastStartIndex until fastEndIndex).map { (beatArray[it] - fastStart).toInt() + 1 }
        assertEquals(expectedBeatsOnly, sixteenthOnsets)

        // 8분 분할(div=2): fastSpan(2,600) >= 2 * 678 이므로 빠른 구간에서도 8분 서브비트가 울린다.
        val eighthPcm = ShortArray(frames * 2)
        grid.mixClicks(eighthPcm, fastStart, frames, 100, subdivision = 2)
        val eighthOnsets = (0 until (fastEnd - fastStart).toInt()).filter { f ->
            eighthPcm[f * 2] != 0.toShort() && (maxOf(0, f - 500) until f).all { eighthPcm[it * 2] == 0.toShort() }
        }
        val expectedWithEighths = buildList {
            for (i in fastStartIndex until fastEndIndex) {
                val base = (beatArray[i] - fastStart).toInt()
                add(base + 1)
                add(base + (fastSpan / 2).toInt() + 1)
            }
        }
        assertEquals(expectedWithEighths, eighthOnsets)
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
    fun `계단식 재생 헤드 사이를 배속만큼 외삽하고 외삽 중에는 뒤로 가지 않는다`() {
        val clock = QueuedBeatClock()
        clock.record(0u, 0, 1000, 100_000, null)
        val ms = 1_000_000L
        val fps = 44_100.0 * 2 // 2배속: 10ms에 882프레임
        // 첫 움직임 전에는 외삽하지 않는다.
        assertEquals(1000L, clock.displayAt(0u, 50 * ms, fps)!!.frame)
        // 헤드가 오른 것을 본 시각에는 그 헤드 위치다.
        assertEquals(1000L + 1764, clock.displayAt(1764u, 100 * ms, fps)!!.frame)
        // 계단 사이를 배속만큼 채운다(1차 보정이 살짝 걸려도 10ms 기대치 882 근처로 매끄럽게 진행).
        val after10ms = clock.displayAt(1764u, 110 * ms, fps)!!.frame
        assertTrue("10ms 외삽이 기대 범위여야 한다: $after10ms", after10ms in (1000L + 1764 + 750)..(1000L + 1764 + 882))
        // 헤드가 멈춘 채 시간이 흐르면 정체 상한에 도달해 무한 폭주하지 않는다.
        var stalled = after10ms
        for (t in 120..500 step 10) {
            val next = clock.displayAt(1764u, t * ms, fps)!!.frame
            assertTrue("외삽 중 뒤로 가지 않는다", next >= stalled)
            stalled = next
        }
        val afterMoreStall = clock.displayAt(1764u, 600 * ms, fps)!!.frame
        assertEquals("정체 상한 도달 뒤에는 더 앞서 나가지 않는다", stalled, afterMoreStall)
        // 실제 헤드가 외삽보다 뒤에 와도 표시가 뒤로 가지 않는다.
        assertTrue(clock.displayAt(2646u, 610 * ms, fps)!!.frame >= stalled)
        // 출력 속도가 없으면(트랙 정지 시 엔진이 넘기는 값) 외삽하지 않은 실제 헤드 위치다.
        assertEquals(1000L + 2646, clock.displayAt(2646u, 611 * ms, 0.0)!!.frame)
        // 일시정지 처리 등 정확한 위치는 외삽하지 않는다.
        assertEquals(1000L + 2646, clock.at(2646u)!!.frame)

        // 비운 뒤에는 이전 외삽 위치에 머물지 않는다.
        clock.clear()
        assertNull(clock.displayAt(0u, 700 * ms, fps))
        clock.record(0u, 0, 500, 10_000, null)
        assertEquals(500L, clock.displayAt(0u, 800 * ms, fps)!!.frame)
        assertEquals(600L, clock.displayAt(100u, 810 * ms, fps)!!.frame)
    }

    @Test
    fun `외삽한 표시 위치가 카운트인을 넘으면 본곡 위치로 매핑한다`() {
        val plan = BeatGrid.manual(120.0, 100).countIn(100, 4)
        val leadFrames = (plan.endFrame - plan.firstFrame).toInt()
        val clock = QueuedBeatClock()
        clock.record(0u, 0, plan.firstFrame, leadFrames, plan)
        clock.record(0u, leadFrames.toLong(), 100, 300, null)
        val fps = 44_100.0
        val head = (leadFrames - 10).toUInt()
        assertEquals(plan, clock.displayAt(head, 0, fps)!!.countIn)
        // 1ms(44프레임) 뒤에는 카운트인 끝을 34프레임 지나 본곡이다.
        val song = clock.displayAt(head, 1_000_000, fps)!!
        assertNull(song.countIn)
        assertEquals(134L, song.frame)
    }

    @Test
    fun `외삽은 큐 끝을 넘겨 뒤로 튀지 않고 새 청크가 들어오면 이어서 진행한다`() {
        val clock = QueuedBeatClock()
        clock.record(0u, 0, 0, 1000, null)
        val ms = 1_000_000L
        val fps = 44_100.0
        assertEquals(600L, clock.displayAt(600u, 10 * ms, fps)!!.frame)
        val mid = clock.displayAt(600u, 18 * ms, fps)!!.frame
        assertTrue("큐 끝 전에는 부드럽게 전진한다: $mid", mid in 900L..960L)
        // 큐 끝(999)에 닿으면 뒤로 튀지 않고 클램프된다.
        assertEquals(999L, clock.displayAt(600u, 22 * ms, fps)!!.frame)
        // 헤드가 올라도 큐 끝에 고정된 채 뒤로 가지 않는다.
        assertEquals(999L, clock.displayAt(800u, 25 * ms, fps)!!.frame)
        // 새 청크가 이어지면 외삽이 멈추지 않고 계속 나아간다.
        clock.record(800u, 1000, 1000, 1000, null)
        val resumed = clock.displayAt(800u, 30 * ms, fps)!!.frame
        assertTrue("새 청크 진입 뒤 끊기지 않고 진행한다: $resumed", resumed > 1000L)
        val next = clock.displayAt(1000u, 35 * ms, fps)!!.frame
        assertTrue("계속 단조 진행한다: $next", next > resumed)
    }

    @Test
    fun `원곡 속도가 아닌 배속의 불규칙한 헤드 버스트에서도 멈춤이나 급점프 없이 매끄럽게 진행한다`() {
        // 타임스트레처(Sonic)의 불규칙한 소비: 작은 보충 풀(+400) 뒤 긴 공백, 이어 큰 버스트(+3600) 반복
        val burstSteps = longArrayOf(400L, 3_600L, 600L, 2_400L, 1_800L, 3_200L)
        for (speed in doubleArrayOf(0.25, 0.5, 0.95, 1.05, 1.5, 2.0)) {
            for (frameMs in doubleArrayOf(16.6667, 8.3333)) {
                val fps = PIPELINE_SAMPLE_RATE * speed
                val clock = QueuedBeatClock()
                clock.record(0u, 0, 0, 500_000, null)

                var head = 0L
                var nextBurstAt = 0.0
                var burstIndex = 0
                var nowNs = 0L
                val frameNs = (frameMs * 1_000_000.0).roundToLong()
                val expectedStep = fps * frameMs / 1000.0

                // 첫 헤드 상승으로 시계 시작
                head = burstSteps[0]
                nextBurstAt = head / fps
                burstIndex = 1
                var prev = clock.displayAt(head.toUInt(), nowNs, fps)!!.frame

                val frames = (3_000.0 / frameMs).toInt()
                for (i in 1..frames) {
                    nowNs += frameNs
                    val nowSec = nowNs / 1_000_000_000.0
                    while (nowSec >= nextBurstAt) {
                        val step = burstSteps[burstIndex % burstSteps.size]
                        burstIndex++
                        head += step
                        nextBurstAt = head / fps
                    }
                    val cur = clock.displayAt(head.toUInt(), nowNs, fps)!!.frame
                    val delta = cur - prev
                    assertTrue(
                        "speed=$speed frameMs=$frameMs i=$i 멈춤/역행 발생: delta=$delta",
                        delta > 0,
                    )
                    assertTrue(
                        "speed=$speed frameMs=$frameMs i=$i 변위가 허용 속도 범위를 벗어남: delta=$delta expected=$expectedStep",
                        delta >= (expectedStep * 0.80).toLong() && delta <= (expectedStep * 1.20).toLong() + 1,
                    )
                    prev = cur
                }
                // 3초 후 드리프트가 누적되지 않고 실제 헤드 근처에 머문다.
                assertTrue(
                    "speed=$speed frameMs=$frameMs 드리프트 과다: prev=$prev head=$head",
                    kotlin.math.abs(prev - head) <= 4_096L,
                )
            }
        }
    }

    @Test
    fun `재생 중 배속이 바뀌어도 소급 점프나 멈춤 없이 새 속도로 이어진다`() {
        val clock = QueuedBeatClock()
        clock.record(0u, 0, 0, 500_000, null)
        val ms = 1_000_000L

        // 1) 헤드가 멈춰 있는 계단 중간에 0.5x → 2.0x로 급증해도 이전 경과 시간에 소급 적용되지 않는다.
        var nowNs = 0L
        assertEquals(2_000L, clock.displayAt(2_000u, nowNs, PIPELINE_SAMPLE_RATE * 0.5)!!.frame)
        var prev = 2_000L
        repeat(4) {
            nowNs += 16 * ms
            val cur = clock.displayAt(2_000u, nowNs, PIPELINE_SAMPLE_RATE * 0.5)!!.frame
            assertTrue(cur > prev)
            prev = cur
        }
        // 계단 중간(head=2000 고정)에서 2.0x로 전환: 1프레임 기대 전진 = 16ms * 88.2 = 1411프레임
        nowNs += 16 * ms
        val jumped = clock.displayAt(2_000u, nowNs, PIPELINE_SAMPLE_RATE * 2.0)!!.frame
        val switchDelta = jumped - prev
        assertTrue("계단 중간 배속 급증에 소급 점프가 없어야 한다: delta=$switchDelta", switchDelta in 1_000L..1_500L)

        // 2) 2.0x에서 정체 상한까지 앞선 뒤 0.25x로 급감해 상한이 줄어들어도 크래시나 역행이 없다.
        var stalled = jumped
        repeat(20) {
            nowNs += 16 * ms
            val cur = clock.displayAt(2_000u, nowNs, PIPELINE_SAMPLE_RATE * 2.0)!!.frame
            assertTrue(cur >= stalled)
            stalled = cur
        }
        nowNs += 16 * ms
        val slowed = clock.displayAt(2_000u, nowNs, PIPELINE_SAMPLE_RATE * 0.25)!!.frame
        assertEquals("정체 중 감속으로 상한이 줄어들어도 뒤로 가지 않는다", stalled, slowed)
    }

    @Test
    fun `실제 헤드가 먼저 카운트인이나 A B 랩 경계를 넘어도 표시 시계가 경계를 부드럽게 통과한다`() {
        val grid = BeatGrid.manual(120.0, 1_000)
        val plan = grid.countIn(1_000, 2)
        val leadFrames = (plan.endFrame - plan.firstFrame).toInt()
        val loopLen = 20_000
        val clock = QueuedBeatClock()
        clock.record(0u, 0, plan.firstFrame, leadFrames, plan)
        clock.record(0u, leadFrames.toLong(), 1_000, loopLen, null)
        clock.record(0u, leadFrames + loopLen.toLong(), 1_000, loopLen, null) // A-B 랩 스팬

        val fps = PIPELINE_SAMPLE_RATE * 0.5
        val ms = 1_000_000L
        // 1) 카운트인 끝 1,000프레임 앞에서 시계 시작
        val beforeCountInEnd = (leadFrames - 1_000).toUInt()
        assertEquals(plan, clock.displayAt(beforeCountInEnd, 0, fps)!!.countIn)

        // 버스트로 실제 헤드가 먼저 본곡(경계 +1,000)에 진입
        val afterCountInEnd = (leadFrames + 1_000).toUInt()
        val exactCountIn = clock.at(afterCountInEnd)!!
        assertNull(exactCountIn.countIn)
        assertEquals(2_000L, exactCountIn.frame)

        // displayAt()은 카운트인 스팬이 조기 삭제되어 점프하지 않고 부드럽게 경계를 지난다.
        val midCountIn = clock.displayAt(afterCountInEnd, 16 * ms, fps)!!
        assertEquals("아직 카운트인 스팬을 부드럽게 통과 중이어야 한다", plan, midCountIn.countIn)
        assertTrue(midCountIn.frame > plan.endFrame - 1_000 && midCountIn.frame < plan.endFrame)

        var pos = midCountIn
        var t = 16L
        while (pos.countIn != null && t < 200L) {
            t += 16
            pos = clock.displayAt(afterCountInEnd, t * ms, fps)!!
        }
        assertNull("카운트인 경계를 지나 본곡으로 전환되어야 한다", pos.countIn)
        assertTrue(pos.frame in 1_000L..1_500L)

        // 2) A-B 랩 경계 직전(-1,000프레임)으로 이동한 뒤 실제 헤드가 먼저 다음 루프(+1,000프레임)로 진입
        val wrapOutput = leadFrames + loopLen
        t += 500 // 긴 공백으로 A-B 경계 직전에 동기화
        assertEquals(1_000L + loopLen - 1_000, clock.displayAt((wrapOutput - 1_000).toUInt(), t * ms, fps)!!.frame)

        val afterWrap = (wrapOutput + 1_000).toUInt()
        // 정확한 at()은 즉시 새 루프의 A+1000을 반환한다.
        assertEquals(2_000L, clock.at(afterWrap)!!.frame)

        // displayAt()은 첫 루프 끝(20_000..20_999)을 부드럽게 지나 새 루프(1_000..)로 랩한다.
        t += 16
        val stillInFirstLoop = clock.displayAt(afterWrap, t * ms, fps)!!
        assertTrue("아직 첫 루프 끝부분을 부드럽게 지나는 중이어야 한다: ${stillInFirstLoop.frame}", stillInFirstLoop.frame > 20_000L)

        var wrapPos = stillInFirstLoop
        val wrapDeadline = t + 200L
        while (wrapPos.frame >= 20_000L && t < wrapDeadline) {
            t += 16
            wrapPos = clock.displayAt(afterWrap, t * ms, fps)!!
        }
        assertTrue("A-B 랩 경계를 지나 새 루프 시작 부근으로 넘어가야 한다: ${wrapPos.frame}", wrapPos.frame in 1_000L..1_600L)
    }

    @Test
    fun `폴링 공백·대폭 점프·역전 타임스탬프·출력 정지 재개에도 시계가 깨지지 않는다`() {
        val clock = QueuedBeatClock()
        clock.record(0u, 0, 0, 200_000, null)
        val ms = 1_000_000L
        val fps = PIPELINE_SAMPLE_RATE.toDouble()
        assertEquals(1_000L, clock.displayAt(1_000u, 100 * ms, fps)!!.frame)

        // 역전 타임스탬프(nowNanos < lastNanos)는 0 경과로 무시하고 lastNanos를 후퇴시키지 않는다.
        assertEquals(1_000L, clock.displayAt(1_000u, 50 * ms, fps)!!.frame)
        val afterNormal = clock.displayAt(1_000u, 110 * ms, fps)!!.frame
        assertTrue("역전 타임스탬프 뒤 정상 프레임이 과도 전진하지 않아야 한다: $afterNormal", afterNormal in 1_350L..1_460L)

        // 짧은 간격에서도 실제 헤드가 budget보다 크게 앞서면 즉시 스냅한다.
        assertEquals(20_000L, clock.displayAt(20_000u, 120 * ms, fps)!!.frame)

        // 500ms 공백 뒤 실제 헤드가 앞서면 즉시 동기화한다.
        assertEquals(42_050L, clock.displayAt(42_050u, 620 * ms, fps)!!.frame)

        // 외삽으로 앞선 뒤 500ms 공백이 와도 실제 헤드가 뒤에 있으면 뒤로 튀지 않는다.
        val advanced = clock.displayAt(42_050u, 640 * ms, fps)!!.frame
        assertTrue(advanced > 42_050L)
        assertEquals(advanced, clock.displayAt(42_050u, 1_140 * ms, fps)!!.frame)

        // 출력 정지(fps=0)는 실제 헤드를 반환하고, clear 없이 재개하면 새 헤드에서 깨끗하게 이어진다.
        assertEquals(42_050L, clock.displayAt(42_050u, 1_150 * ms, 0.0)!!.frame)
        assertEquals(45_000L, clock.displayAt(45_000u, 1_200 * ms, fps)!!.frame)
        val resumed = clock.displayAt(45_000u, 1_210 * ms, fps)!!.frame
        assertTrue("정지 후 재개 시 부드럽게 외삽이 다시 시작된다: $resumed", resumed in 45_350L..45_460L)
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
    fun `첫 박보다 한참 앞에서 시작한 카운트인 표시가 본곡 표시로 그대로 이어진다`() {
        val period = 22_050L // 120 BPM
        val slow = 22_500L // 곡 시작은 대표 템포보다 조금 느리다.
        val first = 400_000L // 박이 잡히지 않은 약 9초 인트로
        val beats = LongArray(40) { i -> first + minOf(i, 4) * slow + maxOf(i - 4, 0) * period }
        val grid = BeatGrid.fromPositions(BeatGrid.encodePositions(beats))!!
        assertEquals(120.0, grid.bpm, 0.0001)

        // 카운트인은 첫 박 주변 간격으로 센다.
        val plan = grid.countIn(0, 4)
        assertEquals(0L, Math.floorMod(first - plan.firstFrame, slow))

        // 카운트인이 끝나는 곳과 본곡이 시작하는 곳의 박 위치·진행률이 같아야 시각화가 튀지 않는다.
        val lead = plan.phase(plan.endFrame - 1)
        val song = grid.phase(plan.endFrame)
        assertEquals(lead.beatInBar, song.beatInBar)
        assertEquals(lead.oddBeat, song.oddBeat)
        assertEquals(lead.beatProgress, song.beatProgress, 0.001f)

        // 인트로의 표시는 첫 박에 진행률 0으로 닿는다.
        assertEquals(1f, grid.phase(first - 1).beatProgress, 0.001f)
        assertEquals(3, grid.phase(first - 1).beatInBar)
        assertEquals(0, grid.phase(first).beatInBar)
    }

    @Test
    fun `카운트인의 진자 방향은 곡의 박 번호에서 이어 세어 본곡으로 넘어갈 때 튀지 않는다`() {
        val period = 22_050L // 120 BPM
        val manual = BeatGrid.manual(120.0, 0L)
        val detected = BeatGrid.fromPositions(BeatGrid.encodePositions(LongArray(20) { it * period }))!!
        for (grid in listOf(manual, detected)) for (beats in 1..5) for (songBeat in 3..6) {
            val label = "beats=$beats songBeat=$songBeat"
            // 박 중간에서 시작하면 넘어가는 앞뒤가 같은 박이라 방향이 같아야 한다.
            val midBeat = grid.countIn(songBeat * period + 5_000, beats)
            assertEquals(label, grid.phase(midBeat.endFrame).oddBeat, midBeat.phase(midBeat.endFrame - 1).oddBeat)
            // 박 위에서 시작하면 넘어가는 순간 박이 바뀌므로 방향도 바뀌어야 한다.
            val onBeat = grid.countIn(songBeat * period, beats)
            assertEquals(label, !grid.phase(onBeat.endFrame).oddBeat, onBeat.phase(onBeat.endFrame - 1).oddBeat)
            // 박 바로 뒤에서 시작하면 그 박에 들어온 것으로 세므로, 넘어가는 앞뒤가 같은 박이다.
            val snapped = grid.countIn(songBeat * period + 300, beats)
            assertEquals(label, grid.phase(snapped.endFrame).oddBeat, snapped.phase(snapped.endFrame - 1).oddBeat)
            // 카운트인 안에서도 박마다 방향을 바꾼다.
            assertEquals(label, !onBeat.phase(onBeat.firstFrame).oddBeat, onBeat.phase(onBeat.firstFrame + period).oddBeat)
        }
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

    @Test
    fun `중간 청크가 2배속으로 쪼개져도 대표 BPM과 4박 마디와 카운트인 속도를 유지한다`() {
        val period = 37_800L // 70 BPM (0.857s)
        val rawBeats = mutableListOf<Long>()
        val downbeats = mutableListOf<Long>()
        // 0..15박: 정상 1x, 16..31박: 2배속 반박 쪼개짐(다운비트는 4박마다 유지), 32..47박: 정상 1x
        for (b in 0 until 48) {
            val frame = b * period
            rawBeats += frame
            if (b % 4 == 0) downbeats += frame
            if (b in 16..30) rawBeats += frame + period / 2
        }
        val grid = BeatGrid.fromPositions(
            BeatGrid.encodePositions(rawBeats.toLongArray()),
            BeatGrid.encodePositions(downbeats.toLongArray()),
        )!!
        assertEquals(70.0, grid.bpm, 0.0001)
        assertEquals(4, grid.barBeats)
        // 쪼개졌던 구간 안에서도 마디 4박 진행과 정박 위상이 깨지지 않는다.
        for (b in 16..30) {
            val onBeat = grid.phase(b * period)
            assertEquals(b % 4, onBeat.beatInBar)
            assertEquals(0f, onBeat.beatProgress, 0.001f)
            // 반박 위치는 새 박의 시작(0f)이 아니라 진행률 약 0.5여야 한다.
            val halfBeat = grid.phase(b * period + period / 2)
            assertEquals(0.5f, halfBeat.beatProgress, 0.02f)
        }
        // 쪼개졌던 구간의 카운트인도 140 BPM이 아니라 70 BPM 간격으로 센다.
        val countIn = grid.countIn(20 * period, 4)
        assertEquals(16 * period, countIn.firstFrame)
    }

    @Test
    fun `2배속 청크가 박 개수의 과반을 차지해도 음악 시간 과반인 원 템포를 대표 BPM으로 쓴다`() {
        val period = 37_800L // 70 BPM
        val beats = mutableListOf<Long>()
        // 60초 정상(70박 = 70간격) + 40초 2배속(93박 = 93간격): 개수로는 2배속이 과반이지만 시간으로는 1배속이 60%
        var t = 0L
        repeat(70) {
            beats += t
            t += period
        }
        repeat(93) {
            beats += t
            t += period / 2
        }
        val grid = BeatGrid.fromPositions(BeatGrid.encodePositions(beats.toLongArray()))!!
        assertEquals(70.0, grid.bpm, 0.0001)

        // 정확히 50:50 시간 동률이나 홀수 총합(49.9% vs 50.1%)에서는 1배속이 우선된다.
        val tieBeats = mutableListOf<Long>()
        var tt = 0L
        repeat(20) {
            tieBeats += tt
            tt += period
        }
        repeat(40) {
            tieBeats += tt
            tt += period / 2
        }
        tieBeats += tt
        val tieGrid = BeatGrid.fromPositions(BeatGrid.encodePositions(tieBeats.toLongArray()))!!
        assertEquals(70.0, tieGrid.bpm, 0.0001)
    }

    @Test
    fun `누락 박 뒤 2배속 쪼개짐에서도 엇박에 고정되지 않고 정박 위상을 고른다`() {
        val period = 22_050L // 120 BPM
        // 정상 0..2박 뒤 3박이 빠지고 3.5~6.0이 2배속으로 들어와도 정박(0, 1, 2, 4, 5, 6, 7, 8)을 고른다.
        val raw = longArrayOf(
            0L,
            period,
            period * 2,
            period * 7 / 2,
            period * 4,
            period * 9 / 2,
            period * 5,
            period * 11 / 2,
            period * 6,
            period * 7,
            period * 8,
        )
        val cleaned = BeatGrid.cleanDetectedBeats(raw)
        assertArrayEquals(
            longArrayOf(0L, period, period * 2, period * 4, period * 5, period * 6, period * 7, period * 8),
            cleaned,
        )

        // 맨 앞 0.4박 노이즈 피크가 있어도 첫 정박(0.4) 이후 열을 유지한다.
        val leadingNoise = longArrayOf(
            0L,
            (period * 0.4).toLong(),
            (period * 1.4).toLong(),
            (period * 2.4).toLong(),
            (period * 3.4).toLong(),
        )
        assertArrayEquals(
            longArrayOf(
                (period * 0.4).toLong(),
                (period * 1.4).toLong(),
                (period * 2.4).toLong(),
                (period * 3.4).toLong(),
            ),
            BeatGrid.cleanDetectedBeats(leadingNoise),
        )
    }

    @Test
    fun `2배속 쪼개짐이 아닌 빠른 구간은 솎아내지 않고 그 구간의 카운트인도 실제 간격을 따른다`() {
        val period = 22_050L // 120 BPM
        fun run(vararg sections: Pair<Int, Long>): LongArray {
            val beats = ArrayList<Long>()
            var frame = 0L
            for ((count, gap) in sections) repeat(count) {
                beats += frame
                frame += gap
            }
            beats += frame
            return beats.toLongArray()
        }

        // 셋잇단 간격(1/3박)은 두 간격을 합쳐도 한 박이 되지 않는다. 2/3박 간격으로 솎으면 어느 박과도 맞지 않는다.
        val triplets = run(32 to period, 24 to period / 3, 32 to period)
        assertArrayEquals(triplets, BeatGrid.cleanDetectedBeats(triplets))

        // 실제로 빨라진 구간(0.6박 간격)도 그대로 둔다.
        val fast = (period * 0.6).toLong()
        val faster = run(60 to period, 66 to fast)
        assertArrayEquals(faster, BeatGrid.cleanDetectedBeats(faster))

        // 같은 곡에 2배속 쪼개짐이 섞여 있으면 그 구간만 정리한다.
        val mixed = run(16 to period, 16 to period / 2, 16 to period, 20 to fast, 8 to period)
        val expected = run(16 to period, 8 to period, 16 to period, 20 to fast, 8 to period)
        assertArrayEquals(expected, BeatGrid.cleanDetectedBeats(mixed))

        val grid = BeatGrid.fromPositions(BeatGrid.encodePositions(faster))!!
        assertEquals(120.0, grid.bpm, 0.0001)
        val target = 60 * period + 10 * fast
        assertEquals(target - 4 * fast, grid.countIn(target, 4).firstFrame)
    }

    @Test
    fun `한 마디보다 짧게 끝나는 짧은 간격 묶음은 빠른 구간으로 보지 않고 정박만 남긴다`() {
        val period = 22_050L // 120 BPM
        val hop = 882L // 50 fps 분석 프레임
        val onBeats = LongArray(41) { it * period }
        fun withExtras(vararg offsets: Long) = (onBeats + offsets.map { 20 * period + it }).sortedArray()

        // 한 박 안에 피크가 둘 더 잡히면 짧은 간격이 이어지지만, 둘씩 합쳐도 한 박이 되지 않는다.
        for (first in 4..17) for (second in first + 4..21) {
            val label = "+$first +$second"
            val raw = withExtras(first * hop, second * hop)
            assertArrayEquals(label, onBeats, BeatGrid.cleanDetectedBeats(raw))
            // 0.1.24·0.1.25가 그대로 저장한 것도 읽을 때 정박만 쓴다.
            val grid = BeatGrid.fromPositions(BeatGrid.encodePositions(raw))!!
            assertEquals(label, first * hop / period.toFloat(), grid.phase(20 * period + first * hop).beatProgress, 0.001f)
            assertEquals(label, 1, grid.phase(21 * period).beatInBar)
        }
        assertArrayEquals(onBeats, BeatGrid.cleanDetectedBeats(withExtras(4 * hop, 9 * hop, 14 * hop)))
        // 한 박짜리 셋잇단·16분 피크
        assertArrayEquals(onBeats, BeatGrid.cleanDetectedBeats(withExtras(period / 3, 2 * period / 3)))
        assertArrayEquals(onBeats, BeatGrid.cleanDetectedBeats(withExtras(period / 4, period / 2, 3 * period / 4)))

        // 한 마디를 넘겨 이어지는 셋잇단은 50 fps 격자에 놓여 길이가 조금 짧아져도 그대로 둔다.
        for (bpm in intArrayOf(80, 100, 126, 140, 180)) {
            val beat = 60.0 * PIPELINE_SAMPLE_RATE / bpm
            val steps = (0 until 32).map { it * 3 } + (96..120).toList() + (41..72).map { it * 3 }
            val triplets = steps.map { (it * beat / 3 / hop).roundToLong() * hop }.toLongArray()
            assertArrayEquals("bpm=$bpm", triplets, BeatGrid.cleanDetectedBeats(triplets))
        }
    }

    @Test
    fun `카운트인 간격은 주변 정상 간격을 평균하고 2배속이나 누락 간격을 제외한다`() {
        val period = 22_050L // 120 BPM
        // 1..2 사이가 2*period(누락 박)여도 카운트인은 절반 속도(2*period)로 느려지지 않는다.
        val beats = longArrayOf(0L, period, period * 3, period * 4, period * 5)
        val grid = BeatGrid.fromPositions(BeatGrid.encodePositions(beats))!!
        val plan = grid.countIn(period, 4)
        assertEquals(period - 4 * period, plan.firstFrame)
    }

    @Test
    fun `2배속으로 쪼개진 구간에서는 로짓이 강한 박 열을 남기고 다운비트가 있으면 다운비트를 따른다`() {
        val period = 22_050L // 120 BPM
        // 0..15박 정상, 16..31박은 반박이 끼어 2배속, 32..48박 정상.
        val raw = ArrayList<Long>()
        for (b in 0..48) {
            raw += b * period
            if (b in 16..31) raw += b * period + period / 2
        }
        val beats = raw.toLongArray()
        val onBeats = LongArray(49) { it * period }
        fun logits(onBeat: Float, halfBeat: Float) =
            FloatArray(beats.size) { if (beats[it] % period == 0L) onBeat else halfBeat }

        // 로짓이 없거나 정박 쪽이 강하면 정박만 남는다.
        assertArrayEquals(onBeats, BeatGrid.cleanDetectedBeats(beats))
        assertArrayEquals(onBeats, BeatGrid.cleanDetectedBeats(beats, logits = logits(onBeat = 8f, halfBeat = 0.2f)))
        // 박 수와 길이가 다른 로짓은 쓰지 않는다.
        assertArrayEquals(onBeats, BeatGrid.cleanDetectedBeats(beats, logits = FloatArray(3) { 8f }))

        // 반박 쪽 로짓이 훨씬 강하면 그 구간은 반박 열을 남긴다. 구간 앞뒤의 위상 감점보다 로짓 합이 크다.
        val halfStrong = logits(onBeat = 0.2f, halfBeat = 8f)
        val halfBeatRun = ((0..15).map { it * period } +
            (16..31).map { it * period + period / 2 } +
            (33..48).map { it * period }).toLongArray()
        assertArrayEquals(halfBeatRun, BeatGrid.cleanDetectedBeats(beats, logits = halfStrong))

        // 다운비트가 정박에 있으면 반박 로짓이 강해도 정박을 남긴다.
        val downbeats = LongArray(13) { it * 4 * period }
        assertArrayEquals(onBeats, BeatGrid.cleanDetectedBeats(beats, downbeats, halfStrong))
    }

    @Test
    fun `2배속 구간 안에 중복 피크가 있어도 저장한 뒤 읽은 박자표는 정박만 쓴다`() {
        val period = 22_050L // 120 BPM
        val duplicate = 10 * period + 4 * 882L // 10박의 80ms 뒤
        val raw = ArrayList<Long>()
        for (b in 0..20) {
            raw += b * period
            if (b == 10) raw += duplicate
            if (b in 8..14) raw += b * period + period / 2
        }
        // 앞뒤 간격이 모두 짧은 중복 피크도 분석 때 빠진다.
        val onBeats = LongArray(21) { it * period }
        assertArrayEquals(onBeats, BeatGrid.cleanDetectedBeats(raw.toLongArray()))
        // 0.1.24·0.1.25는 이 피크를 남긴 채 저장했다. 그때 저장한 것은 읽을 때 다시 정리해야 빠진다.
        val stored = (onBeats + duplicate).sortedArray()
        val grid = BeatGrid.fromPositions(BeatGrid.encodePositions(stored))!!
        assertEquals(120.0, grid.bpm, 0.0001)
        for (b in 8..14) {
            val onBeat = grid.phase(b * period)
            assertEquals(b % 4, onBeat.beatInBar)
            assertEquals(0f, onBeat.beatProgress, 0.001f)
            assertEquals(0.5f, grid.phase(b * period + period / 2).beatProgress, 0.001f)
        }
        // 중복 피크 자리는 새 박의 시작이 아니라 10박이 진행 중인 위치다.
        val atDuplicate = grid.phase(duplicate)
        assertEquals(10 % 4, atDuplicate.beatInBar)
        assertEquals(0.16f, atDuplicate.beatProgress, 0.001f)
    }

    @Test
    fun `손상되거나 0프레임인 입력 WAV는 BeatAnalyzer가 InvalidInputWavException으로 알린다`() {
        val dir = Files.createTempDirectory("beat-analyzer-test").toFile()
        try {
            val dummyModel = File(dir, "dummy.onnx").apply { writeBytes(ByteArray(4)) }
            val analyzer = BeatAnalyzer(dummyModel, dummyModel)

            val corrupt = File(dir, "corrupt.wav").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            assertThrows(InvalidInputWavException::class.java) {
                analyzer.analyze(corrupt) {}
            }

            val zeroFrames = File(dir, "zero.wav")
            WavWriter.create(zeroFrames, sampleRate = PIPELINE_SAMPLE_RATE, channels = 2).close()
            assertThrows(InvalidInputWavException::class.java) {
                analyzer.analyze(zeroFrames) {}
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
