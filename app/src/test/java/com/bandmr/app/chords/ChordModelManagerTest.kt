package com.bandmr.app.chords

import com.bandmr.app.separation.ModelManager
import com.bandmr.app.separation.ModelState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ChordModelManagerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `IO 검증 전에는 Checking이고 핀 불일치 파일은 정리한다`() = runTest {
        val files = tmp.newFolder()
        val stale = File(files, "chord_models/${ChordModelManager.BTC_DIR}/${ChordModelManager.BTC_FILE_NAME}").apply {
            parentFile!!.mkdirs()
            writeText("stale-model")
        }
        val manager = ChordModelManager(files, tmp.newFolder(), backgroundScope, StandardTestDispatcher(testScheduler))
        assertEquals(ModelState.Checking, manager.states.value[ChordModel.BTC_LARGE])
        assertEquals(ModelState.Checking, manager.states.value[ChordModel.ENSEMBLE])
        assertFalse(manager.isDownloaded(ChordModel.BTC_LARGE))

        runCurrent()
        assertFalse(stale.exists())
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.BTC_LARGE])
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.ENSEMBLE])
    }

    @Test
    fun `다운로드 후 requireFiles 성공 및 삭제 후 ChordModelUnavailable 발생`() = runTest {
        val files = tmp.newFolder()
        val cache = tmp.newFolder()
        val manager = ChordModelManager(
            files,
            cache,
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, _, _, onProgress ->
                onProgress(0.5f)
                partial.writeText("btc-onnx-bytes")
                onProgress(1f)
            },
        )
        runCurrent()

        manager.download(ChordModel.BTC_LARGE)
        assertTrue(manager.isDownloaded(ChordModel.BTC_LARGE))
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.BTC_LARGE])
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.ENSEMBLE])

        val required = async { manager.requireFiles(ChordModel.BTC_LARGE) }
        runCurrent()
        val modelFiles = required.await()
        assertTrue(modelFiles.btc.isFile)
        assertNull(modelFiles.cnnLstm)
        assertEquals(ChordModelManager.BTC_SHA256, File(modelFiles.btc.parentFile, ModelManager.SHA_MARKER).readText())

        manager.delete(ChordModel.BTC_LARGE)
        assertFalse(modelFiles.btc.exists())
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.BTC_LARGE])
        try {
            manager.requireFiles(ChordModel.BTC_LARGE)
            fail("삭제 후 requireFiles는 ChordModelUnavailable을 던져야 한다")
        } catch (_: ChordModelUnavailable) {
        }
    }

    @Test
    fun `앙상블은 BTC 모델을 공유하고 보조 모델만 추가 다운로드·개별 삭제한다`() = runTest {
        val files = tmp.newFolder()
        val cache = tmp.newFolder()
        val downloadedUrls = ArrayList<String>()
        val manager = ChordModelManager(
            files,
            cache,
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, url, _, onProgress ->
                downloadedUrls.add(url)
                onProgress(0.5f)
                partial.writeText("bytes-$url")
                onProgress(1f)
            },
        )
        runCurrent()

        // 먼저 BTC 단독 다운로드
        manager.download(ChordModel.BTC_LARGE)
        assertEquals(listOf(ChordModelManager.BTC_URL), downloadedUrls)

        // 이어서 앙상블 다운로드 시 보조 모델(CNN-LSTM)만 내려받아야 한다
        manager.download(ChordModel.ENSEMBLE)
        assertEquals(listOf(ChordModelManager.BTC_URL, ChordModelManager.CNN_LSTM_URL), downloadedUrls)
        assertTrue(manager.isDownloaded(ChordModel.BTC_LARGE))
        assertTrue(manager.isDownloaded(ChordModel.ENSEMBLE))

        val ensembleFiles = manager.requireFiles(ChordModel.ENSEMBLE)
        assertTrue(ensembleFiles.btc.isFile)
        assertNotNull(ensembleFiles.cnnLstm)
        assertTrue(ensembleFiles.cnnLstm!!.isFile)

        // 앙상블 삭제 시 보조 모델만 지우고 BTC 단독은 Ready 유지
        manager.delete(ChordModel.ENSEMBLE)
        assertTrue(manager.isDownloaded(ChordModel.BTC_LARGE))
        assertFalse(manager.isDownloaded(ChordModel.ENSEMBLE))
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.BTC_LARGE])
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.ENSEMBLE])
    }

    @Test
    fun `앙상블을 처음부터 받으면 BTC와 보조 모델을 모두 받고, BTC 삭제 시 고아 보조 파일도 함께 정리한다`() = runTest {
        val files = tmp.newFolder()
        val downloadedUrls = ArrayList<String>()
        val manager = ChordModelManager(
            files,
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, url, _, _ ->
                downloadedUrls.add(url)
                partial.writeText("bytes-$url")
            },
        )
        runCurrent()

        manager.download(ChordModel.ENSEMBLE)
        assertEquals(listOf(ChordModelManager.BTC_URL, ChordModelManager.CNN_LSTM_URL), downloadedUrls)
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.BTC_LARGE])
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.ENSEMBLE])

        // 공유 BTC 삭제 시 고아 보조 모델 파일까지 함께 삭제해 용량이 남지 않게 한다
        manager.delete(ChordModel.BTC_LARGE)
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.BTC_LARGE])
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.ENSEMBLE])
        assertFalse(manager.btcFile.exists())
        assertFalse(manager.cnnLstmFile.exists())

        // BTC만 다시 받으면 단독만 Ready가 된다
        manager.download(ChordModel.BTC_LARGE)
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.BTC_LARGE])
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.ENSEMBLE])
    }

    @Test
    fun `Ready 상태에서 파일이 사라지면 reconcileDownloadState가 미설치 상태로 되돌린다`() = runTest {
        val files = tmp.newFolder()
        val manager = ChordModelManager(
            files,
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, _, _, _ -> partial.writeText("onnx-bytes") },
        )
        runCurrent()
        manager.download(ChordModel.ENSEMBLE)
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.BTC_LARGE])
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.ENSEMBLE])

        // 보조 모델 파일만 사라지면 앙상블만 미설치로 전환되고 BTC 단독은 유지된다
        manager.cnnLstmFile.delete()
        assertFalse(manager.reconcileDownloadState(ChordModel.ENSEMBLE))
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.ENSEMBLE])
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.BTC_LARGE])

        // BTC 파일도 사라지면 BTC 단독도 미설치로 전환된다
        manager.btcFile.delete()
        assertFalse(manager.reconcileDownloadState(ChordModel.BTC_LARGE))
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.BTC_LARGE])
    }

    @Test
    fun `BTC 파일이 외부에서 삭제된 상태에서 앙상블 다운로드가 실패하면 BTC 상태도 NotDownloaded로 보정한다`() = runTest {
        val files = tmp.newFolder()
        var failDownloads = false
        val manager = ChordModelManager(
            files,
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, _, _, _ ->
                if (failDownloads) throw IOException("network down")
                partial.writeText("onnx-bytes")
            },
        )
        runCurrent()
        manager.download(ChordModel.BTC_LARGE)
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.BTC_LARGE])

        // BTC 파일이 사라진 뒤 앙상블 다운로드 실패
        manager.btcFile.delete()
        failDownloads = true
        val result = runCatching { manager.download(ChordModel.ENSEMBLE) }
        assertTrue(result.isFailure)
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.BTC_LARGE])
        assertTrue(manager.states.value[ChordModel.ENSEMBLE] is ModelState.Failed)
    }

    @Test
    fun `다운로드가 실패하면 Failed 상태를 기록하고 예외를 다시 던진다`() = runTest {
        val manager = ChordModelManager(
            tmp.newFolder(),
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { _, _, _, _ -> throw IOException("network error") },
        )
        runCurrent()

        val result = runCatching { manager.download(ChordModel.BTC_LARGE) }
        assertTrue(result.isFailure)
        val state = manager.states.value[ChordModel.BTC_LARGE]
        assertTrue(state is ModelState.Failed && state.message == "network error")
        assertFalse(manager.isDownloaded(ChordModel.BTC_LARGE))
    }

    @Test
    fun `다운로드가 취소되면 NotDownloaded로 되돌린다`() = runTest {
        val manager = ChordModelManager(
            tmp.newFolder(),
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { _, _, _, _ -> throw CancellationException("cancelled") },
        )
        runCurrent()

        try {
            manager.download(ChordModel.BTC_LARGE)
            fail("취소 예외를 전파해야 한다")
        } catch (_: CancellationException) {
            assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.BTC_LARGE])
        }
    }

    @Test
    fun `cancelDownload는 진행 중인 코드 모델 다운로드를 취소하고 NotDownloaded로 되돌린다`() = runTest {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val manager = ChordModelManager(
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

        val job = launch { manager.download(ChordModel.BTC_LARGE) }
        runCurrent()
        started.await()
        assertTrue(manager.states.value[ChordModel.BTC_LARGE] is ModelState.Downloading)

        manager.cancelDownload(ChordModel.BTC_LARGE)
        runCurrent()
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.BTC_LARGE])
    }

    @Test
    fun `reconcileDownloadState는 다운로드 중인 상태를 덮어쓰지 않는다`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val manager = ChordModelManager(
            tmp.newFolder(),
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, _, _, onProgress ->
                onProgress(0.25f)
                gate.await()
                partial.writeText("btc-onnx-bytes")
            },
        )
        runCurrent()
        val download = async { manager.download(ChordModel.BTC_LARGE) }
        runCurrent()
        assertEquals(ModelState.Downloading(0.25f), manager.states.value[ChordModel.BTC_LARGE])

        assertFalse(manager.reconcileDownloadState(ChordModel.BTC_LARGE))
        assertEquals(ModelState.Downloading(0.25f), manager.states.value[ChordModel.BTC_LARGE])

        gate.complete(Unit)
        runCurrent()
        download.await()
        assertTrue(manager.isDownloaded(ChordModel.BTC_LARGE))
    }
}
