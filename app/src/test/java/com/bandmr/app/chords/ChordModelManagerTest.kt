package com.bandmr.app.chords

import com.bandmr.app.separation.ModelManager
import com.bandmr.app.separation.ModelState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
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

@OptIn(ExperimentalCoroutinesApi::class)
class ChordModelManagerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `IO 검증 전에는 Checking이고 핀 불일치 파일은 정리한다`() = runTest {
        val files = tmp.newFolder()
        val stale = File(files, "chord_models/${ChordModel.BTC_LARGE.id}/${ChordModel.BTC_LARGE.fileName}").apply {
            parentFile!!.mkdirs()
            writeText("stale-model")
        }
        val manager = ChordModelManager(files, tmp.newFolder(), backgroundScope, StandardTestDispatcher(testScheduler))
        assertEquals(ModelState.Checking, manager.states.value[ChordModel.BTC_LARGE])
        assertFalse(manager.isDownloaded(ChordModel.BTC_LARGE))

        runCurrent()
        assertFalse(stale.exists())
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.BTC_LARGE])
    }

    @Test
    fun `다운로드 후 requireFile 성공 및 삭제 후 ChordModelUnavailable 발생`() = runTest {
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

        val required = async { manager.requireFile(ChordModel.BTC_LARGE) }
        runCurrent()
        val modelFile = required.await()
        assertTrue(modelFile.isFile)
        assertEquals(ChordModel.BTC_LARGE.sha256, File(modelFile.parentFile, ModelManager.SHA_MARKER).readText())

        manager.delete(ChordModel.BTC_LARGE)
        assertFalse(modelFile.exists())
        assertEquals(ModelState.NotDownloaded, manager.states.value[ChordModel.BTC_LARGE])
        try {
            manager.requireFile(ChordModel.BTC_LARGE)
            fail("삭제 후 requireFile은 ChordModelUnavailable을 던져야 한다")
        } catch (_: ChordModelUnavailable) {
        }
    }

    @Test
    fun `Ready 상태에서 파일이 사라지면 reconcileDownloadState가 미설치 상태로 되돌린다`() = runTest {
        val files = tmp.newFolder()
        val manager = ChordModelManager(
            files,
            tmp.newFolder(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, _, _, _ -> partial.writeText("btc-onnx-bytes") },
        )
        runCurrent()
        manager.download(ChordModel.BTC_LARGE)
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.BTC_LARGE])

        manager.modelFile(ChordModel.BTC_LARGE).delete()
        assertFalse(manager.isDownloaded(ChordModel.BTC_LARGE))
        assertEquals(ModelState.Ready, manager.states.value[ChordModel.BTC_LARGE])
        assertFalse(manager.reconcileDownloadState(ChordModel.BTC_LARGE))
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
