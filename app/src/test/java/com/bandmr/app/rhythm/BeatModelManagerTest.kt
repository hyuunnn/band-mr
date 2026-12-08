package com.bandmr.app.rhythm

import com.bandmr.app.separation.ModelManager
import com.bandmr.app.separation.ModelState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class BeatModelManagerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `생성자에서는 동기 검증하지 않고 IO 검증 전에는 모든 BPM 모델이 Checking이다`() = runTest {
        val files = tmp.newFolder()
        val unpinned = File(files, "rhythm_models/${BeatModel.SMALL.id}/${BeatModel.SMALL.fileName}").apply {
            parentFile!!.mkdirs()
            writeText("stale-small")
        }
        val manager = BeatModelManager(files, tmp.newFolder(), backgroundScope, StandardTestDispatcher(testScheduler))
        assertTrue(unpinned.exists())
        BeatModel.entries.forEach { model ->
            assertEquals(ModelState.Checking, manager.states.value[model])
            assertFalse(manager.isDownloaded(model))
        }

        runCurrent()
        assertFalse(unpinned.exists())
        BeatModel.entries.forEach { model ->
            assertEquals(ModelState.NotDownloaded, manager.states.value[model])
        }
    }

    @Test
    fun `검증된 모델과 logmel을 재사용하고 마지막 모델을 삭제하면 logmel도 정리한다`() = runTest {
        val files = tmp.newFolder()
        val logmel = File(files, "rhythm_models/logmel/${BeatModelManager.LOGMEL_FILE_NAME}").apply {
            parentFile!!.mkdirs()
            writeText("verified-logmel")
        }
        File(logmel.parentFile, ModelManager.SHA_MARKER).writeText(BeatModelManager.LOGMEL_SHA256)

        val small = File(files, "rhythm_models/${BeatModel.SMALL.id}/${BeatModel.SMALL.fileName}").apply {
            parentFile!!.mkdirs()
            writeText("verified-small")
        }
        File(small.parentFile, ModelManager.SHA_MARKER).writeText(BeatModel.SMALL.sha256)

        var downloadCalls = 0
        val manager = BeatModelManager(
            files,
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { _, _, _, _ -> downloadCalls++ },
        )
        val required = async { manager.requireFiles(BeatModel.SMALL) }
        assertFalse(required.isCompleted)
        runCurrent()

        assertEquals(BeatModelFiles(logmel, small), required.await())
        assertEquals(ModelState.Ready, manager.states.value[BeatModel.SMALL])
        assertEquals(ModelState.NotDownloaded, manager.states.value[BeatModel.FINAL])

        manager.download(BeatModel.SMALL)
        assertEquals(0, downloadCalls)

        manager.delete(BeatModel.SMALL)
        assertFalse(small.exists())
        assertFalse(logmel.exists())
        assertFalse(manager.isDownloaded(BeatModel.SMALL))
        assertEquals(ModelState.NotDownloaded, manager.states.value[BeatModel.SMALL])
        try {
            manager.requireFiles(BeatModel.SMALL)
            fail("삭제된 모델은 예외를 던져야 한다")
        } catch (_: BeatModelUnavailable) {
        }
    }

    @Test
    fun `첫 모델 다운로드 시 logmel을 함께 받고 두 번째 모델은 공용 logmel을 재사용한다`() = runTest {
        val files = tmp.newFolder()
        val cache = tmp.newFolder()
        val downloadedUrls = mutableListOf<String>()
        val manager = BeatModelManager(
            files,
            cache,
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, url, _, onProgress ->
                downloadedUrls += url
                onProgress(0.5f)
                partial.writeText("payload:$url")
            },
        )
        runCurrent()

        manager.download(BeatModel.SMALL)
        assertEquals(listOf(BeatModelManager.LOGMEL_URL, BeatModel.SMALL.url), downloadedUrls)
        assertEquals(ModelState.Ready, manager.states.value[BeatModel.SMALL])
        assertTrue(manager.isDownloaded(BeatModel.SMALL))

        downloadedUrls.clear()
        manager.download(BeatModel.FINAL)
        assertEquals(listOf(BeatModel.FINAL.url), downloadedUrls)
        assertEquals(ModelState.Ready, manager.states.value[BeatModel.FINAL])
        assertEquals(BeatModelFiles(manager.logmelFile, manager.modelFile(BeatModel.FINAL)), manager.requireFiles(BeatModel.FINAL))

        // 하나만 삭제해도 다른 모델이 남아 있으므로 logmel은 유지된다.
        manager.delete(BeatModel.SMALL)
        assertTrue(manager.logmelFile.exists())
        assertTrue(manager.isDownloaded(BeatModel.FINAL))

        // 마지막 모델까지 삭제하면 공용 logmel도 함께 정리된다.
        manager.delete(BeatModel.FINAL)
        assertFalse(manager.logmelFile.exists())
    }

    @Test
    fun `다운로드가 실패하면 Failed 상태를 기록하고 예외를 다시 던진다`() = runTest {
        val manager = BeatModelManager(
            tmp.newFolder(),
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { _, _, _, _ -> throw IOException("network error") },
        )
        runCurrent()

        val result = runCatching { manager.download(BeatModel.FINAL) }
        assertTrue(result.isFailure)
        val state = manager.states.value[BeatModel.FINAL]
        assertTrue(state is ModelState.Failed && state.message == "network error")
        assertFalse(manager.isDownloaded(BeatModel.FINAL))
    }

    @Test
    fun `다운로드가 취소되면 NotDownloaded로 되돌린다`() = runTest {
        val manager = BeatModelManager(
            tmp.newFolder(),
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { _, _, _, _ -> throw CancellationException("cancelled") },
        )
        runCurrent()

        try {
            manager.download(BeatModel.SMALL)
            fail("취소 예외를 전파해야 한다")
        } catch (_: CancellationException) {
            assertEquals(ModelState.NotDownloaded, manager.states.value[BeatModel.SMALL])
        }
    }

    @Test
    fun `logmel 수신 중 취소되면 후속 모델 다운로드를 시작하지 않는다`() = runTest {
        val calls = mutableListOf<String>()
        val scope = backgroundScope
        var downloadJob: kotlinx.coroutines.Job? = null
        val manager = BeatModelManager(
            tmp.newFolder(),
            tmp.newFolder(),
            scope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, url, _, _ ->
                calls += url
                partial.writeText("logmel-bytes")
                downloadJob?.cancel()
            },
        )
        runCurrent()

        downloadJob = launch { manager.download(BeatModel.FINAL) }
        runCurrent()
        downloadJob.join()

        assertEquals(listOf(BeatModelManager.LOGMEL_URL), calls)
        assertEquals(ModelState.NotDownloaded, manager.states.value[BeatModel.FINAL])
    }

    @Test
    fun `다른 모델 마커 확인이 실패해도 방금 받은 모델의 Ready 상태는 유지된다`() = runTest {
        val files = tmp.newFolder()
        // FINAL 모델은 이미 디스크에 있고, sha256 마커 위치가 디렉터리라 readText가 실패하도록 만든다.
        val finalFile = File(files, "rhythm_models/${BeatModel.FINAL.id}/${BeatModel.FINAL.fileName}").apply {
            parentFile!!.mkdirs()
            writeText("existing-final")
        }
        File(finalFile.parentFile, ModelManager.SHA_MARKER).mkdirs()

        val manager = BeatModelManager(
            files,
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, _, _, _ -> partial.writeText("payload") },
        )
        runCurrent()

        manager.download(BeatModel.SMALL)
        assertEquals(ModelState.Ready, manager.states.value[BeatModel.SMALL])
        assertTrue(manager.isDownloaded(BeatModel.SMALL))
    }
}
