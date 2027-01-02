package com.bandmr.app.chords

import com.bandmr.app.separation.ModelManager
import com.bandmr.app.separation.ModelState
import com.bandmr.app.ui.settings.chordModelSizeLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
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
import kotlin.coroutines.CoroutineContext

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

    @Test
    fun `앙상블 다운로드 중 BTC가 승격되면 즉시 Ready로 반영되고 CNN 실패·취소 시에도 BTC는 유지된다`() = runTest {
        val files = tmp.newFolder()
        val cache = tmp.newFolder()
        val cnnGate = CompletableDeferred<Unit>()
        val cnnStarted = CompletableDeferred<Unit>()
        val changedEvents = ArrayList<Set<ChordModel>>()
        var failCnn = false
        val manager = ChordModelManager(
            files,
            cache,
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, url, _, _ ->
                if (url == ChordModelManager.BTC_URL) {
                    partial.writeText("btc-bytes")
                } else {
                    cnnStarted.complete(Unit)
                    cnnGate.await()
                    if (failCnn) throw IOException("cnn network error")
                    partial.writeText("cnn-bytes")
                }
            },
            onModelsChanged = { changedEvents += it },
        )
        runCurrent()

        val job = launch { runCatching { manager.download(ChordModel.ENSEMBLE) } }
        runCurrent()
        cnnStarted.await()
        // CNN 다운로드 진행 중에도 승격된 BTC는 즉시 Ready 상태여야 한다
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.BTC_LARGE])
        assertTrue(manager.states.value[ChordModel.ENSEMBLE] is ModelState.Downloading)

        failCnn = true
        cnnGate.complete(Unit)
        runCurrent()
        job.join()

        assertEquals(ModelState.Ready, manager.states.value[ChordModel.BTC_LARGE])
        assertTrue(manager.states.value[ChordModel.ENSEMBLE] is ModelState.Failed)
        assertEquals(listOf(setOf(ChordModel.BTC_LARGE)), changedEvents)

        // 이미 BTC가 Ready인 상태에서 앙상블 CNN 다운로드가 취소되어도 BTC는 유지되고 불필요한 BTC 변경 알림을 보내지 않는다
        changedEvents.clear()
        val cancelStarted = CompletableDeferred<Unit>()
        val cancelGate = CompletableDeferred<Unit>()
        val manager2 = ChordModelManager(
            files,
            cache,
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, url, _, _ ->
                if (url == ChordModelManager.CNN_LSTM_URL) {
                    cancelStarted.complete(Unit)
                    cancelGate.await()
                    partial.writeText("cnn-bytes")
                } else {
                    partial.writeText("btc-bytes")
                }
            },
            onModelsChanged = { changedEvents += it },
        )
        runCurrent()
        assertEquals(ModelState.Ready, manager2.states.value[ChordModel.BTC_LARGE])

        val cancelJob = launch { manager2.download(ChordModel.ENSEMBLE) }
        runCurrent()
        cancelStarted.await()
        manager2.cancelDownload(ChordModel.ENSEMBLE)
        runCurrent()
        cancelJob.join()

        assertTrue(cancelJob.isCancelled)
        assertEquals(ModelState.Ready, manager2.states.value[ChordModel.BTC_LARGE])
        assertEquals(ModelState.NotDownloaded, manager2.states.value[ChordModel.ENSEMBLE])
        assertTrue("기존 Ready 상태인 BTC는 변경 콜백을 중복 호출하지 않아야 함", changedEvents.isEmpty())
    }

    @Test
    fun `앙상블 BTC 단계 실패 후 BTC 단독이 성공하면 앙상블 Failed가 NotDownloaded로 정리된다`() = runTest {
        val files = tmp.newFolder()
        var failBtc = true
        val manager = ChordModelManager(
            files,
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, _, _, _ ->
                if (failBtc) throw IOException("btc failed")
                partial.writeText("btc-bytes")
            },
        )
        runCurrent()

        assertTrue(runCatching { manager.download(ChordModel.ENSEMBLE) }.isFailure)
        assertTrue(manager.states.value[ChordModel.ENSEMBLE] is ModelState.Failed)
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.BTC_LARGE])

        failBtc = false
        manager.download(ChordModel.BTC_LARGE)
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.BTC_LARGE])
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.ENSEMBLE])
    }

    @Test
    fun `앙상블 BTC 수신 중 취소되면 CNN 보조 모델 다운로드를 시작하지 않는다`() = runTest {
        val calls = ArrayList<String>()
        var downloadJob: Job? = null
        val manager = ChordModelManager(
            tmp.newFolder(),
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, url, _, _ ->
                calls += url
                partial.writeText("btc-part")
                downloadJob?.cancel()
            },
        )
        runCurrent()

        downloadJob = launch { manager.download(ChordModel.ENSEMBLE) }
        runCurrent()
        downloadJob.join()

        assertEquals(listOf(ChordModelManager.BTC_URL), calls)
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.BTC_LARGE])
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.ENSEMBLE])
    }

    @Test
    fun `잔존 유효 CNN 파일이 있을 때 BTC 다운로드 후 승격 직후 취소가 겹쳐도 두 모델 모두 Ready를 유지한다`() = runTest {
        val files = tmp.newFolder()
        val cache = tmp.newFolder()
        // 유효한 CNN 파일과 마커만 미리 존재하는 상태(BTC만 사라진 상황)
        val cnnDir = File(files, "chord_models/${ChordModelManager.CNN_LSTM_DIR}").apply { mkdirs() }
        File(cnnDir, ChordModelManager.CNN_LSTM_FILE_NAME).writeText("valid-cnn")
        File(cnnDir, ModelManager.SHA_MARKER).writeText(ChordModelManager.CNN_LSTM_SHA256)

        val delegate = StandardTestDispatcher(testScheduler)
        var downloadJob: Job? = null
        lateinit var manager: ChordModelManager
        val cancelAfterPromote = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                delegate.dispatch(context) {
                    block.run()
                    if (manager.btcFile.isFile) {
                        downloadJob?.cancel()
                    }
                }
            }
        }
        manager = ChordModelManager(
            files,
            cache,
            backgroundScope,
            cancelAfterPromote,
            downloader = { partial, _, _, _ -> partial.writeText("verified-btc") },
        )
        runCurrent()
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.BTC_LARGE])
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.ENSEMBLE])

        downloadJob = launch { manager.download(ChordModel.BTC_LARGE) }
        runCurrent()
        downloadJob.join()

        assertTrue(downloadJob.isCancelled)
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.BTC_LARGE])
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.ENSEMBLE])
    }

    @Test
    fun `사전 검증된 파일이 있으면 시작 시 Ready로 인식하고 download는 네트워크 호출을 건너뛴다`() = runTest {
        val files = tmp.newFolder()
        File(files, "chord_models/${ChordModelManager.BTC_DIR}").apply {
            mkdirs()
            File(this, ChordModelManager.BTC_FILE_NAME).writeText("btc")
            File(this, ModelManager.SHA_MARKER).writeText(ChordModelManager.BTC_SHA256)
        }
        File(files, "chord_models/${ChordModelManager.CNN_LSTM_DIR}").apply {
            mkdirs()
            File(this, ChordModelManager.CNN_LSTM_FILE_NAME).writeText("cnn")
            File(this, ModelManager.SHA_MARKER).writeText(ChordModelManager.CNN_LSTM_SHA256)
        }
        var downloadCalls = 0
        val manager = ChordModelManager(
            files,
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { _, _, _, _ -> downloadCalls++ },
        )
        runCurrent()

        assertEquals(ModelState.Ready, manager.states.value[ChordModel.BTC_LARGE])
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.ENSEMBLE])
        manager.download(ChordModel.BTC_LARGE)
        manager.download(ChordModel.ENSEMBLE)
        assertEquals(0, downloadCalls)
    }

    @Test
    fun `delete는 대상 모델의 tmp 파일을 정리하고 변경 콜백을 알린다`() = runTest {
        val files = tmp.newFolder()
        val cache = tmp.newFolder()
        val changed = ArrayList<Set<ChordModel>>()
        val manager = ChordModelManager(
            files,
            cache,
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, _, _, _ -> partial.writeText("verified") },
            onModelsChanged = { changed += it },
        )
        runCurrent()
        manager.download(ChordModel.ENSEMBLE)
        changed.clear()

        val btcTmp = File(cache, "chord_${ChordModelManager.BTC_DIR}.tmp").apply { writeText("part") }
        val cnnTmp = File(cache, "chord_${ChordModelManager.CNN_LSTM_DIR}.tmp").apply { writeText("part") }

        manager.delete(ChordModel.ENSEMBLE)
        assertFalse(cnnTmp.exists())
        assertTrue(btcTmp.exists())
        assertEquals(listOf(setOf(ChordModel.ENSEMBLE)), changed)

        val cnnTmp2 = File(cache, "chord_${ChordModelManager.CNN_LSTM_DIR}.tmp").apply { writeText("part") }
        manager.delete(ChordModel.BTC_LARGE)
        assertFalse(btcTmp.exists())
        assertFalse(cnnTmp2.exists())
        assertEquals(setOf(ChordModel.BTC_LARGE, ChordModel.ENSEMBLE), changed.last())
    }

    @Test
    fun `BTC 파일이 있어도 보조 파일이 사라졌으면 reconcileDownloadState(BTC_LARGE)가 ENSEMBLE Ready도 함께 정리한다`() = runTest {
        val files = tmp.newFolder()
        val changed = ArrayList<Set<ChordModel>>()
        val manager = ChordModelManager(
            files,
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, _, _, _ -> partial.writeText("verified") },
            onModelsChanged = { changed += it },
        )
        runCurrent()
        manager.download(ChordModel.ENSEMBLE)
        changed.clear()

        manager.cnnLstmFile.delete()
        assertTrue(manager.reconcileDownloadState(ChordModel.BTC_LARGE))
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.BTC_LARGE])
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.ENSEMBLE])
        assertEquals(listOf(setOf(ChordModel.ENSEMBLE)), changed)
    }

    @Test
    fun `BTC 재다운로드 중 손상된 보조 CNN 파일이 삭제되면 ENSEMBLE Ready도 NotDownloaded로 무효화한다`() = runTest {
        val files = tmp.newFolder()
        val changed = ArrayList<Set<ChordModel>>()
        val manager = ChordModelManager(
            files,
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, _, _, _ -> partial.writeText("verified-btc") },
            onModelsChanged = { changed += it },
        )
        runCurrent()
        manager.download(ChordModel.ENSEMBLE)
        changed.clear()

        // 외부에서 BTC 삭제 + CNN 마커 변조(손상) 발생 후 BTC 단독 재다운로드
        manager.btcFile.delete()
        manager.cnnLstmMarker.writeText("corrupted-sha")

        manager.download(ChordModel.BTC_LARGE)
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.BTC_LARGE])
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.ENSEMBLE])
        assertFalse(manager.cnnLstmFile.exists())
        assertTrue(changed.any { ChordModel.ENSEMBLE in it })
    }

    @Test
    fun `공유 BTC 파일이 사라진 상태에서 BTC 다운로드가 실패·취소되면 ENSEMBLE Ready도 NotDownloaded로 보정한다`() = runTest {
        val files = tmp.newFolder()
        var failMode: String? = null
        val manager = ChordModelManager(
            files,
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, _, _, _ ->
                when (failMode) {
                    "io" -> throw IOException("network down")
                    "cancel" -> throw CancellationException("cancelled")
                    else -> partial.writeText("verified")
                }
            },
        )
        runCurrent()
        manager.download(ChordModel.ENSEMBLE)
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.BTC_LARGE])
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.ENSEMBLE])

        // BTC 파일 유실 + BTC 다운로드 실패
        manager.btcFile.delete()
        failMode = "io"
        assertTrue(runCatching { manager.download(ChordModel.BTC_LARGE) }.isFailure)
        assertTrue(manager.states.value[ChordModel.BTC_LARGE] is ModelState.Failed)
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.ENSEMBLE])

        // 복구 후 다시 BTC 파일 유실 + BTC 다운로드 취소
        failMode = null
        manager.download(ChordModel.ENSEMBLE)
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.ENSEMBLE])

        manager.btcFile.delete()
        failMode = "cancel"
        try {
            manager.download(ChordModel.BTC_LARGE)
            fail("취소 예외를 전파해야 한다")
        } catch (_: CancellationException) {
        }
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.BTC_LARGE])
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.ENSEMBLE])
    }

    @Test
    fun `앙상블 추가 다운로드 여부는 시작 시 BTC 설치 상태에 맞춰 다운로드 중에도 유지되고 완료·취소 시 초기화된다`() = runTest {
        val files = tmp.newFolder()
        val cnnStarted = CompletableDeferred<Unit>()
        val cnnGate = CompletableDeferred<Unit>()
        val manager = ChordModelManager(
            files,
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, url, _, _ ->
                if (url == ChordModelManager.CNN_LSTM_URL) {
                    cnnStarted.complete(Unit)
                    cnnGate.await()
                }
                partial.writeText("bytes-$url")
            },
        )
        runCurrent()

        // 1) BTC 미설치 상태에서 앙상블 처음부터 다운로드: BTC 승격으로 BTC가 Ready가 되어도 전체(22MB) 다운로드 유지
        val fullJob = launch { manager.download(ChordModel.ENSEMBLE) }
        runCurrent()
        cnnStarted.await()
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.BTC_LARGE])
        assertTrue(manager.states.value[ChordModel.ENSEMBLE] is ModelState.Downloading)
        assertFalse(manager.ensembleDownloadIncremental.value)
        assertEquals(
            "약 22 MB",
            chordModelSizeLabel(
                ChordModel.ENSEMBLE,
                manager.states.value[ChordModel.ENSEMBLE],
                manager.states.value[ChordModel.BTC_LARGE],
                manager.ensembleDownloadIncremental.value,
            ),
        )
        cnnGate.complete(Unit)
        runCurrent()
        fullJob.join()
        assertFalse(manager.ensembleDownloadIncremental.value)

        // 2) BTC 기설치 상태에서 앙상블만 삭제 후 재다운로드: 진행 중에도 추가 약 10 MB 라벨 유지
        manager.delete(ChordModel.ENSEMBLE)
        assertEquals(
            "추가 약 10 MB (총 22 MB)",
            chordModelSizeLabel(
                ChordModel.ENSEMBLE,
                manager.states.value[ChordModel.ENSEMBLE],
                manager.states.value[ChordModel.BTC_LARGE],
                manager.ensembleDownloadIncremental.value,
            ),
        )

        val incStarted = CompletableDeferred<Unit>()
        val incGate = CompletableDeferred<Unit>()
        val manager2 = ChordModelManager(
            files,
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, url, _, _ ->
                incStarted.complete(Unit)
                incGate.await()
                partial.writeText("bytes-$url")
            },
        )
        runCurrent()
        assertEquals(ModelState.Ready, manager2.states.value[ChordModel.BTC_LARGE])

        val incJob = launch { manager2.download(ChordModel.ENSEMBLE) }
        runCurrent()
        incStarted.await()
        assertTrue(manager2.states.value[ChordModel.ENSEMBLE] is ModelState.Downloading)
        assertTrue(manager2.ensembleDownloadIncremental.value)
        assertEquals(
            "추가 약 10 MB (총 22 MB)",
            chordModelSizeLabel(
                ChordModel.ENSEMBLE,
                manager2.states.value[ChordModel.ENSEMBLE],
                manager2.states.value[ChordModel.BTC_LARGE],
                manager2.ensembleDownloadIncremental.value,
            ),
        )

        incGate.complete(Unit)
        runCurrent()
        incJob.join()
        assertFalse(manager2.ensembleDownloadIncremental.value)
        assertEquals(
            "약 22 MB",
            chordModelSizeLabel(
                ChordModel.ENSEMBLE,
                manager2.states.value[ChordModel.ENSEMBLE],
                manager2.states.value[ChordModel.BTC_LARGE],
                manager2.ensembleDownloadIncremental.value,
            ),
        )
    }
}
