package com.bandmr.app.separation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * 핀 검증 전 파일은 분리에 공개하지 않으며, 검증은 생성자 호출 뒤 IO 작업에서 한다.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ModelManagerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `생성자에서는 본문을 검사하지 않고 IO 검증 전에는 사용을 막는다`() = runTest {
        val files = tmp.newFolder()
        val tier = Tier.DEMUCS_6
        val file = File(files, "models/${tier.id}/${tier.fileName}").apply {
            parentFile!!.mkdirs()
            writeText("unpinned model")
        }
        val manager = ModelManager(files, tmp.newFolder(), backgroundScope, StandardTestDispatcher(testScheduler))
        assertTrue("생성자가 동기 검증으로 파일을 지워서는 안 된다", file.exists())
        assertEquals(ModelState.Checking, manager.states.value[tier])
        assertFalse(manager.isDownloaded(tier))
        runCurrent()
        assertFalse(file.exists())
        assertEquals(ModelState.NotDownloaded, manager.states.value[tier])
    }

    @Test
    fun `분리와 다운로드는 시작 검증을 기다리고 검증된 파일을 재사용한다`() = runTest {
        val files = tmp.newFolder()
        val tier = Tier.DEMUCS_6
        val file = File(files, "models/${tier.id}/${tier.fileName}").apply {
            parentFile!!.mkdirs()
            writeText("previously verified")
        }
        File(file.parentFile, ModelManager.SHA_MARKER).writeText(tier.sha256)
        val manager = ModelManager(files, tmp.newFolder(), backgroundScope, StandardTestDispatcher(testScheduler))
        assertFalse(manager.isDownloaded(tier))
        val required = async { manager.requireModel(tier) }
        val download = async { manager.download(tier) }
        assertFalse(required.isCompleted)
        runCurrent()
        assertEquals(file, required.await())
        download.await() // 네트워크 호출 없이 기존 검증 파일을 재사용해야 한다.
        assertTrue(manager.isDownloaded(tier))
        assertEquals(ModelState.Ready, manager.states.value[tier])
        manager.delete(tier)
        assertFalse(manager.isDownloaded(tier))
    }

    @Test
    fun `핀 검증에 실패한 파일을 분리에서 요구하면 거부한다`() = runTest {
        val files = tmp.newFolder()
        val tier = Tier.DEMUCS_6
        File(files, "models/${tier.id}/${tier.fileName}").apply {
            parentFile!!.mkdirs()
            writeText("stale model")
        }
        val manager = ModelManager(files, tmp.newFolder(), backgroundScope, StandardTestDispatcher(testScheduler))
        try {
            manager.requireModel(tier)
            org.junit.Assert.fail("검증되지 않은 모델을 반환하면 안 된다")
        } catch (expected: IllegalStateException) {
            assertFalse(manager.isDownloaded(tier))
        }
    }

    @Test
    fun `핀과 다른 파일은 지운다`() {
        val file = tmp.newFile("model.onnx").apply { writeText("stale") }
        val marker = File(tmp.root, "sha256")
        val pin = ModelManager.sha256Hex(tmp.newFile("pin-src").apply { writeText("pinned") })

        assertFalse(ModelManager.retainPinnedModel(file, pin, marker))
        assertFalse(file.exists())
        assertFalse(marker.exists())
    }

    @Test
    fun `핀과 같으면 남기고 마커를 쓴다`() {
        val file = tmp.newFile("model.onnx").apply { writeText("current") }
        val marker = File(tmp.root, "sha256")
        val pin = ModelManager.sha256Hex(file)

        assertTrue(ModelManager.retainPinnedModel(file, pin, marker))
        assertTrue(file.exists())
        assertEquals(pin, marker.readText())
    }

    @Test
    fun `마커가 핀과 같으면 본문을 다시 보지 않고 남긴다`() {
        val file = tmp.newFile("model.onnx").apply { writeText("replaced-after-marker") }
        val pin = "abc"
        val marker = File(tmp.root, "sha256").apply { writeText(pin) }

        assertTrue(ModelManager.retainPinnedModel(file, pin, marker))
        assertEquals("replaced-after-marker", file.readText())
    }

    @Test
    fun `파일이 없으면 마커도 지운다`() {
        val file = File(tmp.root, "missing.onnx")
        val marker = File(tmp.root, "sha256").apply { writeText("stale") }

        assertFalse(ModelManager.retainPinnedModel(file, "abc", marker))
        assertFalse(marker.exists())
    }

    @Test
    fun `시작 검증에서 구 모델 디렉터리와 임시 파일을 정리하고 동일 핀 모델은 옮겨 재사용한다`() = runTest {
        val files = tmp.newFolder()
        val cache = tmp.newFolder()

        val legacy4sDir = File(files, "models/old-4s").apply { mkdirs() }
        File(legacy4sDir, Tier.DEMUCS_4.fileName).writeText("demucs-4s-payload")
        File(legacy4sDir, ModelManager.SHA_MARKER).writeText(Tier.DEMUCS_4.sha256)

        val retiredDir = File(files, "models/retired-model").apply { mkdirs() }
        File(retiredDir, "model-retired.onnx").writeText("retired-model")
        File(retiredDir, ModelManager.SHA_MARKER).writeText("0".repeat(64))

        val retiredTmp = File(cache, "model_retired-model.tmp").apply { writeText("partial-old") }
        val activeTmp = File(cache, "model_${Tier.DEMUCS_6.id}.tmp").apply { writeText("partial-active") }
        val unrelatedTmp = File(cache, "other.tmp").apply { writeText("keep") }

        val migrated = mutableListOf<Pair<String, String>>()
        val manager = ModelManager(files, cache, backgroundScope, StandardTestDispatcher(testScheduler)) { oldId, newId ->
            migrated += oldId to newId
        }
        assertTrue(legacy4sDir.exists())
        assertTrue(retiredDir.exists())

        runCurrent()

        assertFalse(legacy4sDir.exists())
        assertFalse(retiredDir.exists())
        assertFalse(retiredTmp.exists())
        assertTrue(activeTmp.exists())
        assertTrue(unrelatedTmp.exists())
        assertEquals(listOf("old-4s" to Tier.DEMUCS_4.id), migrated)

        assertTrue(manager.isDownloaded(Tier.DEMUCS_4))
        assertEquals(ModelState.Ready, manager.states.value[Tier.DEMUCS_4])
        assertEquals("demucs-4s-payload", manager.modelFile(Tier.DEMUCS_4).readText())
        assertEquals(ModelState.NotDownloaded, manager.states.value[Tier.DEMUCS_6])
    }

    @Test
    fun `새 경로에 이미 모델이 있으면 구 모델 디렉터리만 지우고 기존 모델을 유지한다`() = runTest {
        val files = tmp.newFolder()
        val cache = tmp.newFolder()

        val currentDir = File(files, "models/${Tier.DEMUCS_6.id}").apply { mkdirs() }
        File(currentDir, Tier.DEMUCS_6.fileName).writeText("new-copy")
        File(currentDir, ModelManager.SHA_MARKER).writeText(Tier.DEMUCS_6.sha256)

        val legacyDir = File(files, "models/old-6s").apply { mkdirs() }
        File(legacyDir, Tier.DEMUCS_6.fileName).writeText("old-copy")
        File(legacyDir, ModelManager.SHA_MARKER).writeText(Tier.DEMUCS_6.sha256)

        val migrated = mutableListOf<Pair<String, String>>()
        val manager = ModelManager(files, cache, backgroundScope, StandardTestDispatcher(testScheduler)) { oldId, newId ->
            migrated += oldId to newId
        }
        runCurrent()

        assertFalse(legacyDir.exists())
        assertTrue(manager.isDownloaded(Tier.DEMUCS_6))
        assertEquals("new-copy", manager.modelFile(Tier.DEMUCS_6).readText())
        assertEquals(listOf("old-6s" to Tier.DEMUCS_6.id), migrated)
    }

    @Test
    fun `새 경로의 기존 파일이 손상되어 있으면 정상 구 모델로 교체해 살린다`() = runTest {
        val files = tmp.newFolder()
        val cache = tmp.newFolder()

        val currentDir = File(files, "models/${Tier.DEMUCS_4.id}").apply { mkdirs() }
        File(currentDir, Tier.DEMUCS_4.fileName).writeText("corrupt-dest")

        val legacyDir = File(files, "models/old-4s").apply { mkdirs() }
        File(legacyDir, Tier.DEMUCS_4.fileName).writeText("valid-legacy")
        File(legacyDir, ModelManager.SHA_MARKER).writeText(Tier.DEMUCS_4.sha256)

        val migrated = mutableListOf<Pair<String, String>>()
        val manager = ModelManager(files, cache, backgroundScope, StandardTestDispatcher(testScheduler)) { oldId, newId ->
            migrated += oldId to newId
        }
        runCurrent()

        assertFalse(legacyDir.exists())
        assertTrue(manager.isDownloaded(Tier.DEMUCS_4))
        assertEquals("valid-legacy", manager.modelFile(Tier.DEMUCS_4).readText())
        assertEquals(listOf("old-4s" to Tier.DEMUCS_4.id), migrated)
    }

    @Test
    fun `새 경로 검증 중 I-O 오류가 나면 구 디렉터리를 지우지 않고 남긴다`() = runTest {
        val files = tmp.newFolder()
        val cache = tmp.newFolder()

        // 대상 모델 파일 경로가 비어 있지 않은 디렉터리라 retainPinnedModel 읽기가 실패하는 상황
        val blockingDestDir = File(files, "models/${Tier.DEMUCS_4.id}/${Tier.DEMUCS_4.fileName}").apply { mkdirs() }
        File(blockingDestDir, "child").writeText("occupied")

        val legacyDir = File(files, "models/old-4s").apply { mkdirs() }
        val legacyModel = File(legacyDir, Tier.DEMUCS_4.fileName).apply { writeText("keep-me") }
        File(legacyDir, ModelManager.SHA_MARKER).writeText(Tier.DEMUCS_4.sha256)

        val migrated = mutableListOf<Pair<String, String>>()
        val manager = ModelManager(files, cache, backgroundScope, StandardTestDispatcher(testScheduler)) { oldId, newId ->
            migrated += oldId to newId
        }
        runCurrent()

        assertTrue(legacyDir.exists())
        assertEquals("keep-me", legacyModel.readText())
        assertTrue(migrated.isEmpty())
        assertFalse(manager.isDownloaded(Tier.DEMUCS_4))
    }

    @Test
    fun `구 모델 파일 이전에 실패하면 구 디렉터리를 지우지 않고 남긴다`() = runTest {
        val files = tmp.newFolder()
        val cache = tmp.newFolder()

        val legacyDir = File(files, "models/old-4s").apply { mkdirs() }
        val legacyModel = File(legacyDir, Tier.DEMUCS_4.fileName).apply { writeText("keep-me") }
        File(legacyDir, ModelManager.SHA_MARKER).writeText(Tier.DEMUCS_4.sha256)
        // 새 모델 ID 경로를 일반 파일로 막아 FilePromote 실패를 유도한다.
        File(files, "models/${Tier.DEMUCS_4.id}").writeText("blocking-file")

        val migrated = mutableListOf<Pair<String, String>>()
        val manager = ModelManager(files, cache, backgroundScope, StandardTestDispatcher(testScheduler)) { oldId, newId ->
            migrated += oldId to newId
        }
        runCurrent()

        assertTrue(legacyDir.exists())
        assertEquals("keep-me", legacyModel.readText())
        assertTrue(migrated.isEmpty())
        assertFalse(manager.isDownloaded(Tier.DEMUCS_4))
    }

    @Test
    fun `같은 모델의 동시 다운로드 요청은 진행 중 직렬화되고 완료 뒤에는 다시 내려받지 않는다`() = runTest {
        val files = tmp.newFolder()
        val cache = tmp.newFolder()
        val tier = Tier.DEMUCS_6
        var downloadCalls = 0
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val manager = ModelManager(
            files,
            cache,
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, _, _, onProgress ->
                downloadCalls++
                onProgress(0.5f)
                started.complete(Unit)
                release.await()
                partial.writeText("downloaded-payload")
            },
        )
        runCurrent() // 시작 검증 완료

        val first = async { manager.download(tier) }
        val second = async { manager.download(tier) }
        runCurrent()
        started.await()

        // 첫 다운로드가 진행 중일 때 두 번째 요청은 락에서 대기하며 중복 다운로드를 시작하지 않는다.
        assertEquals(1, downloadCalls)
        assertFalse(first.isCompleted)
        assertFalse(second.isCompleted)

        release.complete(Unit)
        runCurrent()
        first.await()
        second.await()

        assertEquals(1, downloadCalls)
        assertTrue(manager.isDownloaded(tier))
        assertEquals(ModelState.Ready, manager.states.value[tier])
        assertEquals("downloaded-payload", manager.modelFile(tier).readText())
    }

    @Test
    fun `삭제는 시작 검증이 끝날 때까지 대기한 뒤 IO에서 모델 파일과 마커를 지운다`() = runTest {
        val files = tmp.newFolder()
        val tier = Tier.DEMUCS_6
        val file = File(files, "models/${tier.id}/${tier.fileName}").apply {
            parentFile!!.mkdirs()
            writeText("verified")
        }
        val marker = File(file.parentFile, ModelManager.SHA_MARKER).apply { writeText(tier.sha256) }
        // 구 모델 마이그레이션 콜백에서 시작 검증을 잠시 멈춰, delete 진입 시 initialization.await() 대기를 검증한다.
        val legacyDir = File(files, "models/old-4s").apply { mkdirs() }
        File(legacyDir, Tier.DEMUCS_4.fileName).writeText("legacy-4s")
        File(legacyDir, ModelManager.SHA_MARKER).writeText(Tier.DEMUCS_4.sha256)
        val initEntered = CompletableDeferred<Unit>()
        val releaseInit = CompletableDeferred<Unit>()
        val manager = ModelManager(files, tmp.newFolder(), backgroundScope, StandardTestDispatcher(testScheduler)) { _, _ ->
            initEntered.complete(Unit)
            releaseInit.await()
        }
        runCurrent()
        initEntered.await()

        val deletion = async { manager.delete(tier) }
        runCurrent() // delete가 실제로 진입해 initialization.await()에서 대기한다.
        assertTrue("시작 검증 전에는 삭제가 실행되지 않아야 한다", file.exists())
        assertTrue(marker.exists())
        assertFalse(deletion.isCompleted)

        releaseInit.complete(Unit)
        runCurrent()
        deletion.await()

        assertFalse(file.exists())
        assertFalse(marker.exists())
        assertFalse(manager.isDownloaded(tier))
        assertEquals(ModelState.NotDownloaded, manager.states.value[tier])
    }

    @Test
    fun `다른 모델 다운로드 중에도 이미 받은 모델은 막히지 않고 바로 삭제된다`() = runTest {
        val files = tmp.newFolder()
        val cache = tmp.newFolder()
        val readyTier = Tier.DEMUCS_4
        val downloadingTier = Tier.DEMUCS_6
        val readyFile = File(files, "models/${readyTier.id}/${readyTier.fileName}").apply {
            parentFile!!.mkdirs()
            writeText("ready-4s")
        }
        File(readyFile.parentFile, ModelManager.SHA_MARKER).writeText(readyTier.sha256)

        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val manager = ModelManager(
            files,
            cache,
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, _, _, _ ->
                started.complete(Unit)
                release.await()
                partial.writeText("downloaded-6s")
            },
        )
        runCurrent()
        assertTrue(manager.isDownloaded(readyTier))

        val download = async { manager.download(downloadingTier) }
        runCurrent()
        started.await()

        manager.delete(readyTier)
        assertFalse(readyFile.exists())
        assertEquals(ModelState.NotDownloaded, manager.states.value[readyTier])
        assertFalse(download.isCompleted)

        release.complete(Unit)
        runCurrent()
        download.await()
        assertTrue(manager.isDownloaded(downloadingTier))
    }

    @Test
    fun `cancelDownload는 진행 중인 모델 다운로드를 취소하고 NotDownloaded로 되돌린다`() = runTest {
        val files = tmp.newFolder()
        val cache = tmp.newFolder()
        val tier = Tier.DEMUCS_6
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val manager = ModelManager(
            files,
            cache,
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, _, _, _ ->
                partial.writeText("partial-bytes")
                started.complete(Unit)
                gate.await()
            },
        )
        runCurrent()

        val job = async { manager.download(tier) }
        runCurrent()
        started.await()
        assertTrue(manager.states.value[tier] is ModelState.Downloading)

        manager.cancelDownload(tier)
        runCurrent()
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(ModelState.NotDownloaded, manager.states.value[tier])
        assertTrue(File(cache, "model_${tier.id}.tmp").exists())
    }

    @Test
    fun `모델 다운로드 완료 시에만 해당 티어의 미다운로드 분리 오류를 SepBus에서 비운다`() = runTest {
        val files = tmp.newFolder()
        val cache = tmp.newFolder()
        val tier = Tier.DEMUCS_6
        val other = Tier.DEMUCS_4
        var failNext = true
        val manager = ModelManager(
            files,
            cache,
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, _, _, _ ->
                if (failNext) error("network error")
                partial.writeText("verified")
            },
            onModelReady = SepBus::clearMissingModelError,
        )
        runCurrent()

        try {
            val missingErr = SepState.Error(1L, "모델 다운로드 필요", missingModelTier = tier)
            SepBus.state.value = missingErr
            try {
                manager.download(tier)
            } catch (_: IllegalStateException) {
            }
            assertEquals(missingErr, SepBus.state.value)

            failNext = false
            manager.download(tier)
            assertEquals(SepState.Idle, SepBus.state.value)

            // 이후 모델을 삭제해도 과거 미다운로드 오류가 되살아나지 않아야 한다.
            manager.delete(tier)
            assertEquals(SepState.Idle, SepBus.state.value)

            // 다른 모델의 미다운로드 오류나 일반 실행 오류는 지우지 않는다.
            val otherMissing = SepState.Error(1L, "다른 모델 필요", missingModelTier = other)
            SepBus.state.value = otherMissing
            manager.download(tier)
            assertEquals(otherMissing, SepBus.state.value)

            manager.delete(tier)
            val runtimeErr = SepState.Error(1L, "GPU 실패")
            SepBus.state.value = runtimeErr
            manager.download(tier)
            assertEquals(runtimeErr, SepBus.state.value)
        } finally {
            SepBus.state.value = SepState.Idle
        }
    }

    @Test
    fun `requireModel은 미다운로드 시 티어를 담은 전용 예외를 던지고 delete는 잔여 tmp도 지운다`() = runTest {
        val files = tmp.newFolder()
        val cache = tmp.newFolder()
        val tier = Tier.DEMUCS_6
        val partial = File(cache, "model_${tier.id}.tmp").apply { writeText("leftover") }
        val manager = ModelManager(files, cache, backgroundScope, StandardTestDispatcher(testScheduler))
        runCurrent()

        try {
            manager.requireModel(tier)
            fail("미다운로드 모델은 SeparationModelUnavailable을 던져야 한다")
        } catch (expected: SeparationModelUnavailable) {
            assertEquals(tier, expected.tier)
        }

        manager.delete(tier)
        assertFalse(partial.exists())
    }

    @Test
    fun `다운로드 진행률은 0에서 1 범위로 고정한다`() = runTest {
        val files = tmp.newFolder()
        val cache = tmp.newFolder()
        val tier = Tier.DEMUCS_6
        val seen = mutableListOf<Float>()
        lateinit var manager: ModelManager
        manager = ModelManager(
            files,
            cache,
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            downloader = { partial, _, _, onProgress ->
                onProgress(-0.25f)
                seen += (manager.states.value[tier] as ModelState.Downloading).progress
                onProgress(1.5f)
                seen += (manager.states.value[tier] as ModelState.Downloading).progress
                partial.writeText("clamped")
            },
        )
        runCurrent()

        manager.download(tier)
        assertEquals(listOf(0f, 1f), seen)
    }
}
