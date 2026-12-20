package com.bandmr.app.rhythm

import com.bandmr.app.separation.ModelManager
import com.bandmr.app.separation.ModelState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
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
    fun `cancelDownload는 진행 중인 BPM 모델 다운로드를 취소하고 NotDownloaded로 되돌린다`() = runTest {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val manager = BeatModelManager(
            tmp.newFolder(),
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, _, _, _ ->
                partial.writeText("partial")
                started.complete(Unit)
                gate.await()
            },
        )
        runCurrent()

        val job = launch { manager.download(BeatModel.SMALL) }
        runCurrent()
        started.await()
        assertTrue(manager.states.value[BeatModel.SMALL] is ModelState.Downloading)

        manager.cancelDownload(BeatModel.SMALL)
        runCurrent()
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(ModelState.NotDownloaded, manager.states.value[BeatModel.SMALL])
    }

    @Test
    fun `정식 경로로 승격된 뒤 취소되면 디스크 상태와 맞춰 Ready를 유지한다`() = runTest {
        val files = tmp.newFolder()
        val cache = tmp.newFolder()
        val delegate = StandardTestDispatcher(testScheduler)
        var downloadJob: Job? = null
        lateinit var manager: BeatModelManager
        // IO 블록이 승격을 끝내고 외부 디스패처로 복귀하기 직전 취소되는 경합을 재현한다.
        val cancelAfterPromote = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                delegate.dispatch(context) {
                    block.run()
                    if (manager.modelFile(BeatModel.SMALL).isFile) {
                        downloadJob?.cancel()
                    }
                }
            }
        }
        manager = BeatModelManager(
            files,
            cache,
            backgroundScope,
            cancelAfterPromote,
            downloader = { partial, _, _, _ -> partial.writeText("verified-bytes") },
        )
        runCurrent()

        downloadJob = launch { manager.download(BeatModel.SMALL) }
        runCurrent()
        downloadJob.join()

        assertTrue(downloadJob.isCancelled)
        assertEquals(ModelState.Ready, manager.states.value[BeatModel.SMALL])
        assertTrue(manager.isDownloaded(BeatModel.SMALL))
    }

    @Test
    fun `delete는 해당 모델의 잔여 tmp를 지우고 마지막 모델이면 공용 logmel tmp도 정리한다`() = runTest {
        val files = tmp.newFolder()
        val cache = tmp.newFolder()
        val manager = BeatModelManager(
            files,
            cache,
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, _, _, _ -> partial.writeText("verified") },
        )
        runCurrent()

        manager.download(BeatModel.SMALL)
        manager.download(BeatModel.FINAL)
        val smallTmp = File(cache, "rhythm_${BeatModel.SMALL.id}.tmp").apply { writeText("part") }
        val finalTmp = File(cache, "rhythm_${BeatModel.FINAL.id}.tmp").apply { writeText("part") }
        val logmelTmp = File(cache, "rhythm_logmel.tmp").apply { writeText("part") }

        manager.delete(BeatModel.SMALL)
        assertFalse(smallTmp.exists())
        assertTrue(finalTmp.exists())
        assertTrue(logmelTmp.exists())

        manager.delete(BeatModel.FINAL)
        assertFalse(finalTmp.exists())
        assertFalse(logmelTmp.exists())
    }
}
