package com.bandmr.app.audio

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference

class AudioTrackEngineTest {
    @Test
    fun `출력 오류는 곡 위치와 DSP를 건드리지 않고 재생 중단을 알린다`() {
        var ended = 0
        val engine = Engine { ended++ }
        engine.setPosition(123)
        engine.setFlag("running", true)
        engine.setFlag("isPlaying", true)

        engine.failOutput()

        assertFalse(engine.isPlaying)
        assertEquals(123L, engine.positionFrames())
        assertEquals(0, engine.finishCalls)
        assertEquals(0, ended)
        assertFalse(engine.await())
        engine.deliver()
        assertEquals(1, ended)
    }

    @Test
    fun `출력 오류 뒤 해제된 엔진은 늦은 중단 통보를 보내지 않는다`() {
        var ended = 0
        val engine = Engine { ended++ }
        engine.setFlag("isPlaying", true)
        engine.failOutput()
        engine.release()
        engine.deliver()
        assertEquals(0, ended)
    }

    @Test
    fun `출력 오류 뒤 재시작하면 이전 중단 통보는 재생을 덮지 않는다`() {
        var ended = 0
        val engine = Engine { ended++ }
        engine.setFlag("isPlaying", true)
        engine.failOutput()
        engine.setFlag("isPlaying", true)
        engine.deliver()
        assertTrue(engine.isPlaying)
        assertEquals(0, ended)
    }

    @Test
    fun `다시 재생한 뒤 도착한 이전 종료 콜백은 무시한다`() {
        var ended = 0
        val engine = Engine { ended++ }
        engine.end()
        engine.setFlag("isPlaying", true) // 메인 큐가 실행되기 전에 재시작한 순서
        engine.deliver()
        assertEquals(0, ended)
        assertTrue(engine.isPlaying)
    }

    @Test
    fun `정상 곡 끝은 알리고 해제 뒤 늦게 도착한 콜백은 무시한다`() {
        var ended = 0
        val engine = Engine { ended++ }
        engine.end()
        engine.deliver()
        assertEquals(1, ended)
        engine.end()
        engine.release()
        engine.deliver()
        assertEquals(1, ended)
    }

    @Test(timeout = 5000)
    fun `종료 통지가 대기 진입보다 먼저 지나가도 스레드는 끝난다`() {
        val engine = Engine()
        engine.setFlag("running", true)
        val result = AtomicReference<Boolean>()
        val failure = AtomicReference<Throwable>()
        val worker = Thread {
            try { result.set(engine.await()) } catch (t: Throwable) { failure.set(t) }
        }.apply { isDaemon = true }
        engine.setWorker(worker)
        try {
            synchronized(engine.lock) {
                worker.start()
                awaitState(worker, Thread.State.BLOCKED)
                // 이 통지가 끝난 뒤에야 worker가 모니터를 얻는다.
                engine.stop()
            }
            worker.join(1000)
            assertFalse("종료 뒤 wait에 남아 있다", worker.isAlive)
            assertNull(failure.get())
            assertEquals(false, result.get())
        } finally {
            engine.stop()
            worker.join(1000)
        }
    }

    @Test(timeout = 5000)
    fun `일시정지 대기는 재개 통지를 받으면 재생을 허용한다`() {
        val engine = Engine()
        engine.setFlag("running", true)
        val result = AtomicReference<Boolean>()
        val worker = Thread { result.set(engine.await()) }.apply { isDaemon = true }
        engine.setWorker(worker)
        try {
            worker.start()
            awaitState(worker, Thread.State.WAITING)
            synchronized(engine.lock) {
                engine.setFlag("isPlaying", true)
                engine.lock.notifyAll()
            }
            worker.join(1000)
            assertFalse(worker.isAlive)
            assertEquals(true, result.get())
        } finally {
            engine.stop()
            worker.join(1000)
        }
    }

    @Test(timeout = 5000)
    fun `짧은 곡도 모든 PCM이 소비되기 전에는 종료하지 않는다`() {
        val output = Output(capacityFrames = 4)
        val engine = Engine(frames = 4, output = output)
        try {
            engine.play()
            await { output.frames() == listOf(0, 1, 2, 3) && output.playing }
            assertTrue(engine.isPlaying)
            assertFalse(engine.hasCallback())

            output.head = 3u
            assertTrue(engine.isPlaying)
            output.head = 4u
            await { engine.hasCallback() }
            assertFalse(engine.isPlaying)
            assertTrue(output.stopped)
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `A B 반복은 부분 쓰기를 이어서 B 직전과 A부터의 PCM을 보존한다`() {
        val output = Output(capacityFrames = 11)
        val engine = Engine(frames = 20, output = output)
        try {
            engine.setLoopFrames(2, 5)
            engine.seekToFrame(2)
            engine.play()
            await { output.frames().size == 11 }
            assertEquals(listOf(2, 3, 4, 2, 3, 4, 2, 3, 4, 2, 3), output.frames())
            assertEquals(0, output.flushes)
            assertTrue(engine.isPlaying)
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `카운트인 뒤 A B 반복에서도 다음 반복은 바로 시작한다`() {
        val leadFrames = PIPELINE_SAMPLE_RATE / 5 // 300 BPM, 한 박
        val output = Output(capacityFrames = leadFrames + 9)
        val engine = Engine(frames = 20, output = output)
        try {
            engine.metronome = MetronomeSettings(BeatGrid.manual(300.0, 2), false, 1, 60)
            engine.setLoopFrames(2, 5)
            engine.seekToFrame(2)
            engine.play()
            await { output.frames().size == leadFrames + 9 }

            assertEquals(1, engine.metronomeVisual()?.count)
            assertTrue(output.frames().take(leadFrames).any { it != 0 })
            assertEquals(listOf(2, 3, 4, 2, 3, 4, 2, 3, 4), output.frames().drop(leadFrames))
            assertEquals(0, output.flushes)
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `카운트인 재생 중 일시정지하면 기준 위치로 돌아가고 다음 재생에 카운트인을 다시 한다`() {
        val leadFrames = PIPELINE_SAMPLE_RATE / 5 // 300 BPM, 한 박
        val output = Output(capacityFrames = (leadFrames + 10_000) * 2)
        val engine = Engine(frames = 10_000, output = output)
        try {
            engine.metronome = MetronomeSettings(BeatGrid.manual(300.0, 2), false, 1, 60)
            engine.seekToFrame(2)
            engine.play()
            // 카운트인과 본곡 일부가 큐에 모두 들어가도 playbackHead는 아직 0(카운트인 구간)이다.
            await { output.frames().size >= leadFrames + 4 }

            engine.pause()
            assertEquals(2L, engine.positionFrames())

            val before = output.frames().size
            engine.play()
            await { output.frames().size >= before + leadFrames + 4 }
            assertEquals(1, engine.metronomeVisual()?.count)
            assertEquals(listOf(2, 3, 4, 5), output.frames().subList(before + leadFrames, before + leadFrames + 4))
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `일시정지 상태에서 카운트인을 새로 켜면 다음 재생부터 카운트인한다`() {
        val leadFrames = PIPELINE_SAMPLE_RATE / 5 // 300 BPM, 한 박
        val output = Output(capacityFrames = leadFrames + 20_000)
        val engine = Engine(frames = 10_000, output = output)
        try {
            engine.metronome = MetronomeSettings(BeatGrid.manual(300.0, 0), false, 0, 60)
            engine.play()
            await { output.frames().size >= 3 }
            engine.pause()
            val pausedPos = engine.positionFrames()

            engine.metronome = MetronomeSettings(BeatGrid.manual(300.0, pausedPos), false, 1, 60)
            val before = output.frames().size
            engine.play()
            await { output.frames().size >= before + leadFrames + 2 }

            assertEquals(1, engine.metronomeVisual()?.count)
            assertTrue(output.frames().subList(before, before + leadFrames).any { it != 0 })
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `본곡 재생 중 일시정지했다가 다시 재생하면 카운트인을 한다`() {
        val leadFrames = PIPELINE_SAMPLE_RATE / 5 // 300 BPM, 한 박
        val grid = BeatGrid.manual(300.0, 0)
        val output = Output(capacityFrames = leadFrames + 10)
        val engine = Engine(frames = 20_000, output = output)
        try {
            engine.metronome = MetronomeSettings(grid, false, 1, 60)
            engine.play()
            await { output.frames().size == leadFrames + 10 }
            // 본곡 재생 중으로 playbackHead를 넘긴 뒤 일시정지한다.
            output.head = (leadFrames + 5).toUInt()
            engine.pause()
            assertEquals(10L, engine.positionFrames())

            val expectedLead = grid.countIn(10L, 1).let { (it.endFrame - it.firstFrame).toInt() }
            val before = output.frames().size
            output.capacityFrames = before + expectedLead + 4
            engine.play()
            await { output.frames().size == before + expectedLead + 4 }

            assertEquals(1, engine.metronomeVisual()?.count)
            val resumed = output.frames().drop(before)
            assertTrue(resumed.take(expectedLead).any { it != 0 })
            assertEquals(listOf(10, 11, 12, 13), resumed.subList(expectedLead, expectedLead + 4))
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `withCountIn이 false이거나 재생 중 시크하면 카운트인 없이 바로 이어 재생한다`() {
        val output = Output(capacityFrames = 4)
        val engine = Engine(frames = 1_000, output = output)
        try {
            engine.metronome = MetronomeSettings(BeatGrid.manual(300.0, 0), false, 1, 60)
            engine.seekToFrame(10)
            engine.play(withCountIn = false)
            await { output.frames().size == 4 }
            assertEquals(listOf(10, 11, 12, 13), output.frames())
            assertNull(engine.countInBeat())

            engine.seekToFrame(50)
            output.capacityFrames = 8
            await { output.frames().size == 8 }
            assertEquals(listOf(10, 11, 12, 13, 50, 51, 52, 53), output.frames())
            assertNull(engine.countInBeat())
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `들리는 위치는 출력 큐에 쌓인 만큼 쓰기 위치보다 뒤에 있다`() {
        val output = Output(capacityFrames = 600)
        val engine = Engine(frames = 10_000, output = output)
        try {
            engine.play()
            await { output.frames().size == 600 }

            assertEquals(600L, engine.positionFrames())
            assertEquals(0L, engine.audibleFrame())
            output.head = 250u
            assertEquals(250L, engine.audibleFrame())

            engine.pause()
            assertEquals(engine.positionFrames(), engine.audibleFrame())
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `키를 바꾸면 피치 시프터 지연만큼 클릭과 들리는 위치를 늦춘다`() {
        val delay = PitchShifter.latencyFrames(2)
        assertEquals(0, PitchShifter.latencyFrames(0))
        for (semitones in intArrayOf(0, 2)) {
            val output = Output(capacityFrames = 2_000)
            val engine = Engine(frames = 10_000, output = output)
            try {
                engine.semitones = semitones
                engine.metronome = MetronomeSettings(BeatGrid.manual(300.0, 0), true, 0, 100)
                engine.play()
                await { output.frames().size == 2_000 }

                // 가짜 엔진은 프레임 번호를 샘플로 쓰므로, 차이가 곧 섞인 클릭이다.
                val click = output.frames().mapIndexed { frame, sample -> sample - frame }
                val shift = if (semitones == 0) 0 else delay
                assertTrue(click.take(shift).all { it == 0 })
                assertTrue(click.subList(shift, shift + 600).any { it != 0 })
                assertTrue(click.drop(shift + 700).all { it == 0 })
                output.head = 1_500u
                assertEquals(1_500L - shift, engine.audibleFrame())
            } finally {
                engine.release()
            }
        }
    }

    @Test(timeout = 5000)
    fun `박 바로 뒤에서 시작해도 카운트인 클릭 수가 줄지 않는다`() {
        val period = PIPELINE_SAMPLE_RATE / 5 // 300 BPM
        for (semitones in intArrayOf(0, 2)) {
            val output = Output(capacityFrames = 3 * period)
            val engine = Engine(frames = 100_000, output = output)
            try {
                engine.semitones = semitones
                // 클릭은 끄고 카운트인만 쓴다. 기준 박에서 300프레임 지난 곳에서 시작한다.
                engine.metronome = MetronomeSettings(BeatGrid.manual(300.0, 20_000), false, 2, 100)
                engine.seekToFrame(20_300)
                engine.play()
                await { output.frames().size == 3 * period }

                val frames = output.frames()
                val songStart = frames.indexOfFirst { it == 20_300 }
                val lead = frames.take(songStart)
                // 카운트인은 무음 위의 클릭뿐이다. 클릭 사이의 긴 무음으로 클릭 수를 센다.
                val clicks = lead.indices.count { i -> lead[i] != 0 && (i == 0 || lead.subList(maxOf(0, i - 2_000), i).all { it == 0 }) }
                assertEquals("semitones=$semitones", 2, clicks)
                // 마지막 클릭이 곡 시작에 잘리지 않는다.
                assertTrue("semitones=$semitones", lead.takeLast(50).all { it == 0 })
            } finally {
                engine.release()
            }
        }
    }

    @Test(timeout = 5000)
    fun `카운트인 클릭과 본곡 클릭은 박 중간에서 시작해도 한 간격으로 이어진다`() {
        val period = PIPELINE_SAMPLE_RATE / 5 // 300 BPM
        val target = 3_000 // 박에서 3,000프레임 지난 곳. 다음 박(8,820)에 맞춰 센다.
        val leadFrames = 3 * period - (period - target)
        for (semitones in intArrayOf(0, 2)) {
            // 쓰기가 청크보다 작게 끊겨도 결과가 같아야 한다.
            val output = Output(capacityFrames = 40_000, chunkFrames = 777)
            val engine = Engine(frames = 100_000, output = output)
            try {
                engine.semitones = semitones
                engine.metronome = MetronomeSettings(BeatGrid.manual(300.0, 0), true, 3, 100)
                engine.seekToFrame(target.toLong())
                engine.play()
                await { output.frames().size == 40_000 }

                val frames = output.frames()
                // 키를 바꿔도 카운트인 길이는 같고, 끝나면 바로 목표 위치부터 본곡을 쓴다.
                assertEquals("semitones=$semitones", leadFrames, frames.indexOfFirst { it == target })
                // 가짜 엔진은 프레임 번호를 샘플로 쓰므로, 본곡에서는 차이가 곧 섞인 클릭이다.
                val click = frames.mapIndexed { i, sample -> if (i < leadFrames) sample else sample - (target + i - leadFrames) }
                val onsets = click.indices.filter { i ->
                    click[i] != 0 && click.subList(maxOf(0, i - 2_000), i).all { it == 0 }
                }
                // 카운트인 3번, 들어오는 박, 그다음 박.
                assertEquals("semitones=$semitones", 5, onsets.size)
                assertEquals("semitones=$semitones", List(4) { period }, onsets.zipWithNext { a, b -> b - a })
                assertEquals("semitones=$semitones", PitchShifter.latencyFrames(semitones) + 1, onsets.first())
            } finally {
                engine.release()
            }
        }
    }

    @Test(timeout = 5000)
    fun `카운트인은 정박만 치고 본곡 클릭에만 서브비트를 적용한다`() {
        val period = PIPELINE_SAMPLE_RATE / 5 // 300 BPM (8,820프레임)
        val countInBeats = 2
        val leadFrames = countInBeats * period
        for (semitones in intArrayOf(0, 2)) {
            val shift = PitchShifter.latencyFrames(semitones)
            val totalOut = leadFrames + period * 2 + shift + 1_000
            val output = Output(capacityFrames = totalOut, chunkFrames = 777)
            val engine = Engine(frames = 100_000, output = output)
            try {
                engine.semitones = semitones
                engine.metronome = MetronomeSettings(
                    grid = BeatGrid.manual(300.0, 0),
                    clickEnabled = true,
                    countInBeats = countInBeats,
                    volume = 100,
                    subdivision = 2,
                )
                engine.play()
                await { output.frames().size == totalOut }

                val frames = output.frames()
                val click = frames.mapIndexed { i, sample -> if (i < leadFrames) sample else sample - (i - leadFrames) }
                val onsets = click.indices.filter { i ->
                    click[i] != 0 && click.subList(maxOf(0, i - 1_000), i).all { it == 0 }
                }
                // 카운트인 2박(정박만) + 본곡 2박(정박 3회 + 8분 서브비트 2회)
                val expected = listOf(
                    shift + 1,
                    shift + period + 1,
                    shift + leadFrames + 1,
                    shift + leadFrames + period / 2 + 1,
                    shift + leadFrames + period + 1,
                    shift + leadFrames + period + period / 2 + 1,
                    shift + leadFrames + period * 2 + 1,
                )
                assertEquals("semitones=$semitones", expected, onsets)
            } finally {
                engine.release()
            }
        }
    }

    @Test(timeout = 5000)
    fun `끝을 재생하는 동안 반복을 걸면 종료하지 않고 A부터 이어 쓴다`() {
        val output = Output(capacityFrames = 10)
        val engine = Engine(frames = 5, output = output)
        try {
            engine.play()
            await { output.frames().size == 5 }
            engine.setLoopFrames(1, 4)
            await { output.frames().size == 10 }
            assertEquals(listOf(0, 1, 2, 3, 4, 1, 2, 3, 1, 2), output.frames())
            assertFalse(engine.hasCallback())
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `곡끝 큐를 기다리는 동안 시크하고 재생하면 이전 곡끝 통보를 보내지 않는다`() {
        val output = Output(capacityFrames = 6)
        val engine = Engine(frames = 4, output = output)
        try {
            engine.play()
            await { output.frames().size == 4 }
            engine.seekToFrame(2)
            await { output.frames().size == 6 }
            assertEquals(listOf(0, 1, 2, 3, 2, 3), output.frames())
            assertEquals(1, output.flushes)
            assertTrue(engine.isPlaying)
            assertFalse(engine.hasCallback())
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `A B 반복 중 렌더가 음수를 반환하면 무한 반복하지 않고 종료한다`() {
        val output = Output(capacityFrames = 10)
        val engine = Engine(frames = 20, output = output, renderResult = -1)
        try {
            engine.setLoopFrames(2, 5)
            engine.seekToFrame(2)
            engine.play()
            await { engine.hasCallback() }
            assertFalse(engine.isPlaying)
            assertEquals(1, engine.renderCalls)
            assertTrue(output.stopped)
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `A B 반복 시작 위치에서 0프레임이 반환되면 무한 반복하지 않고 종료한다`() {
        val output = Output(capacityFrames = 10)
        val engine = Engine(frames = 20, output = output, renderResult = 0)
        try {
            engine.setLoopFrames(2, 5)
            engine.seekToFrame(2)
            engine.play()
            await { engine.hasCallback() }
            assertFalse(engine.isPlaying)
            assertEquals(1, engine.renderCalls)
            assertTrue(output.stopped)
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `A가 현재 곡 길이 밖이면 반복하지 않고 끝까지 재생한 뒤 종료한다`() {
        val output = Output(capacityFrames = 10)
        val engine = Engine(frames = 5, output = output)
        try {
            engine.setLoopFrames(6, 8)
            engine.seekToFrame(5)
            engine.play()
            await { output.frames().size == 5 }
            assertEquals(listOf(0, 1, 2, 3, 4), output.frames())
            output.head = 5u
            await { engine.hasCallback() }
            assertFalse(engine.isPlaying)
            assertTrue(output.stopped)
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `A가 곡 안이고 B만 곡 끝을 넘으면 A부터 곡 끝까지 반복한다`() {
        val output = Output(capacityFrames = 8)
        val engine = Engine(frames = 5, output = output)
        try {
            engine.setLoopFrames(2, 9)
            engine.seekToFrame(2)
            engine.play()
            await { output.frames().size == 8 }
            assertEquals(listOf(2, 3, 4, 2, 3, 4, 2, 3), output.frames())
            assertFalse(engine.hasCallback())
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `countInBeat은 카운트인 동안 박 번호를 돌려주고 본곡으로 넘어가면 null이 된다`() {
        val grid = BeatGrid.manual(300.0, anchorFrame = 0) // 1박 = 8,820프레임
        val output = Output(capacityFrames = 25_000, chunkFrames = 4_096)
        val engine = Engine(frames = 20_000, output = output)
        try {
            engine.metronome = MetronomeSettings(grid, clickEnabled = false, countInBeats = 2, volume = 80)
            assertNull(engine.countInBeat())

            engine.play()
            await { output.frames().size >= 20_000 }
            assertEquals(1, engine.countInBeat())

            output.head = 9_000u
            assertEquals(2, engine.countInBeat())

            output.head = 18_000u
            assertNull(engine.countInBeat())

            engine.pause()
            assertNull(engine.countInBeat())
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `반음 변경은 호출 스레드에서 shifter를 직접 건드리지 않고 오디오 루프에서 동기화한다`() {
        val output = Output(capacityFrames = 10)
        val engine = Engine(frames = 10_000, output = output)
        val shifter = AudioTrackEngine::class.java.getDeclaredField("shifter")
            .apply { isAccessible = true }.get(engine) as PitchShifter
        try {
            engine.semitones = 4
            assertEquals("호출 스레드는 shifter를 직접 바꾸지 않는다", 0, shifter.semitones)

            engine.play()
            await { output.frames().size == 10 }
            assertEquals("오디오 루프가 shifter.semitones를 동기화한다", 4, shifter.semitones)
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `렌더 예외가 나면 오디오 스레드를 안전하게 정지하고 종료 콜백을 보낸다`() {
        var ended = 0
        val output = Output(capacityFrames = 100)
        val engine = Engine(frames = 10_000, output = output, onEnded = { ended++ })
        engine.throwOnRender = IllegalStateException("render boom")
        try {
            engine.play()
            await { !engine.isPlaying && engine.hasCallback() }
            engine.deliver()
            assertEquals(1, ended)
            assertEquals(0L, engine.currentFrame)

            // 오류 복구 뒤에는 새 스레드로 다시 재생할 수 있어야 한다.
            engine.throwOnRender = null
            engine.play()
            await { output.frames().size >= 5 }
            assertTrue(engine.isPlaying)
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `카운트인 도중 메트로놈이 해제되면 큐의 카운트인을 비우고 본곡으로 진행한다`() {
        val output = Output(capacityFrames = 500, chunkFrames = 500)
        val engine = Engine(frames = 100_000, output = output)
        try {
            engine.metronome = MetronomeSettings(BeatGrid.manual(300.0, 0), true, 2, 100)
            engine.seekToFrame(5_000)
            engine.play()
            await { output.frames().size == 500 }

            val flushesBefore = output.flushes
            engine.metronome = null
            assertEquals(flushesBefore + 1, output.flushes)
            assertNull(engine.countInBeat())

            output.capacityFrames = 1_000
            await { output.frames().size == 1_000 }
            assertEquals(5_000, output.frames()[500])
            assertNull(engine.countInBeat())
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `카운트인 도중 카운트인을 끄면 큐의 카운트인을 비우고 본곡으로 진행한다`() {
        val output = Output(capacityFrames = 500, chunkFrames = 500)
        val engine = Engine(frames = 100_000, output = output)
        try {
            engine.metronome = MetronomeSettings(BeatGrid.manual(300.0, 0), true, 2, 100)
            engine.seekToFrame(5_000)
            engine.play()
            await { output.frames().size == 500 }

            val flushesBefore = output.flushes
            engine.metronome = MetronomeSettings(BeatGrid.manual(300.0, 0), true, 0, 100)
            assertEquals(flushesBefore + 1, output.flushes)
            assertNull(engine.countInBeat())

            output.capacityFrames = 1_000
            await { output.frames().size == 1_000 }
            assertEquals(5_000, output.frames()[500])
            assertNull(engine.countInBeat())
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `본곡 재생 중 카운트인을 끄면 출력 큐를 비우지 않는다`() {
        val output = Output(capacityFrames = 500, chunkFrames = 500)
        val engine = Engine(frames = 100_000, output = output)
        try {
            engine.metronome = MetronomeSettings(BeatGrid.manual(300.0, 0), true, 2, 100)
            engine.seekToFrame(5_000)
            engine.play(withCountIn = false)
            await { output.frames().size == 500 }

            val flushesBefore = output.flushes
            engine.metronome = MetronomeSettings(BeatGrid.manual(300.0, 0), true, 0, 100)
            assertEquals(flushesBefore, output.flushes)
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `카운트인이 들리는 동안 본곡이 미리 큐에 쌓였어도 카운트인을 끄면 시작 위치부터 다시 재생한다`() {
        val period = PIPELINE_SAMPLE_RATE / 5 // 300 BPM (8,820프레임)
        val output = Output(capacityFrames = period + 1_000, chunkFrames = 500)
        val engine = Engine(frames = 100_000, output = output)
        try {
            engine.metronome = MetronomeSettings(BeatGrid.manual(300.0, 0), true, 1, 100)
            engine.seekToFrame(5_000)
            engine.play()
            await { output.frames().size == period + 1_000 }
            assertTrue(engine.currentFrame > 5_000)

            output.head = 100u
            val flushesBefore = output.flushes
            engine.metronome = MetronomeSettings(BeatGrid.manual(300.0, 0), true, 0, 100)
            assertEquals(flushesBefore + 1, output.flushes)
            assertEquals(5_000L, engine.currentFrame)

            output.capacityFrames = period + 1_500
            await { output.frames().size == period + 1_500 }
            assertEquals(5_000, output.frames()[period + 1_000])
        } finally {
            engine.release()
        }
    }

    @Test(timeout = 5000)
    fun `카운트인이 들리는 동안 출력 오류가 나면 선버퍼링된 위치 대신 카운트인 시작 위치로 되돌린다`() {
        val period = PIPELINE_SAMPLE_RATE / 5 // 300 BPM (8,820프레임)
        val output = Output(capacityFrames = period + 1_000, chunkFrames = 500)
        val engine = Engine(frames = 100_000, output = output)
        try {
            engine.metronome = MetronomeSettings(BeatGrid.manual(300.0, 0), true, 1, 100)
            engine.seekToFrame(5_000)
            engine.play()
            await { output.frames().size == period + 1_000 }
            assertTrue(engine.currentFrame > 5_000)

            output.head = 100u
            output.failNextWrite = true
            output.capacityFrames = period + 1_500
            await { engine.hasCallback() }

            assertFalse(engine.isPlaying)
            assertEquals(5_000L, engine.currentFrame)
        } finally {
            engine.release()
        }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 1_000_000_000L
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(1)
        assertTrue(condition())
    }

    private fun awaitState(thread: Thread, state: Thread.State) {
        val deadline = System.nanoTime() + 1_000_000_000L
        while (thread.state != state && System.nanoTime() < deadline) Thread.yield()
        assertEquals(state, thread.state)
    }

    private class Output(
        @Volatile var capacityFrames: Int,
        private val chunkFrames: Int = 1,
    ) : PlaybackOutput {
        private val written = mutableListOf<Int>()

        @Volatile var head = 0u
        @Volatile override var playing = false
        @Volatile var stopped = false
        @Volatile var flushes = 0
        @Volatile var failNextWrite = false

        override val playbackHead: UInt get() = head

        @Synchronized
        override fun write(pcm: ShortArray, offset: Int, samples: Int): Int {
            if (failNextWrite) return -1
            val frames = minOf(chunkFrames, samples / 2, capacityFrames - written.size)
            repeat(frames) { written += pcm[offset + it * 2].toInt() }
            return frames * 2
        }

        @Synchronized fun frames(): List<Int> = written.toList()

        override fun play() { playing = true }
        override fun pause() { playing = false }
        override fun stop() { playing = false; stopped = true }
        override fun flush() { flushes++; head = 0u }
        override fun setSpeed(speed: Float) {}
        override fun release() {}
    }

    private class Engine(
        frames: Long = 44_100,
        private val output: Output? = null,
        private val renderResult: Int? = null,
        onEnded: () -> Unit = {},
    ) : AudioTrackEngine("test", onEnded) {
        private val callbacks = ConcurrentLinkedQueue<() -> Unit>()
        var finishCalls = 0
        @Volatile var renderCalls = 0
        @Volatile var throwOnRender: RuntimeException? = null
        override val totalFrames = frames
        override val sampleRate = PIPELINE_SAMPLE_RATE

        override fun openOutput(): PlaybackOutput = checkNotNull(output)

        override fun renderChunk(posFrames: Long, request: Int): Int {
            renderCalls++
            throwOnRender?.let { throw it }
            renderResult?.let { return it }
            repeat(request) { frame ->
                val sample = (posFrames + frame).toShort()
                outShort[frame * 2] = sample
                outShort[frame * 2 + 1] = sample
            }
            return request
        }

        override fun closeSources() {}
        override fun postToMain(callback: () -> Unit) { callbacks.add(callback) }
        override fun finish() { finishCalls++; super.finish() }
        val lock get() = stateLock
        fun setPosition(frame: Long) { framePos = frame }
        val currentFrame: Long get() = framePos
        fun failOutput() {
            AudioTrackEngine::class.java.getDeclaredMethod("onOutputError")
                .apply { isAccessible = true }.invoke(this)
        }
        fun end() = finish()
        fun hasCallback() = callbacks.isNotEmpty()
        fun deliver() = callbacks.remove().invoke()
        fun stop() = stopEngine()
        fun setFlag(name: String, value: Boolean) {
            AudioTrackEngine::class.java.getDeclaredField(name).apply { isAccessible = true }.setBoolean(this, value)
        }
        fun setWorker(thread: Thread) {
            AudioTrackEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.set(this, thread)
        }
        fun await(): Boolean = AudioTrackEngine::class.java.getDeclaredMethod("awaitPlayback")
            .apply { isAccessible = true }.invoke(this) as Boolean
    }
}
