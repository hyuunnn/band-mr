package com.bandmr.app.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.bandmr.app.chords.ChordModel
import com.bandmr.app.rhythm.BeatModel
import com.bandmr.app.tuner.InstrumentGroup
import com.bandmr.app.tuner.TunerTheory
import com.bandmr.app.tuner.TuningPreset
import com.bandmr.app.tuner.TuningPresets
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `다운로드 중 선택을 바꾸지 않았으면 받은 모델을 선택한다`() = runTest {
        val settings = settings()
        val version = settings.modelSelectionVersion
        settings.selectDownloadedModel("downloaded", version)
        assertEquals("downloaded", settings.modelTier.first())
    }

    @Test
    fun `다운로드 중 나중에 고른 모델을 완료 콜백이 덮지 않는다`() = runTest {
        val settings = settings()
        val version = settings.modelSelectionVersion
        settings.setModelTier("manual")
        settings.selectDownloadedModel("downloaded", version)
        assertEquals("manual", settings.modelTier.first())
    }

    @Test
    fun `이전 모델을 다시 골라도 수동 선택을 보존한다`() = runTest {
        val settings = settings()
        val original = settings.modelTier.first()
        val version = settings.modelSelectionVersion
        settings.setModelTier("other")
        settings.setModelTier(original)
        settings.selectDownloadedModel("downloaded", version)
        assertEquals(original, settings.modelTier.first())
    }

    @Test
    fun `완료 쓰기가 대기 중일 때 수동 선택해도 수동 선택이 남는다`() = runTest {
        val settings = settings()
        val version = settings.modelSelectionVersion
        val completion = launch { settings.selectDownloadedModel("downloaded", version) }
        settings.setModelTier("manual")
        completion.join()
        assertEquals("manual", settings.modelTier.first())
    }

    @Test
    fun `수동 선택 뒤 새로 시작한 다운로드는 자동 선택할 수 있다`() = runTest {
        val settings = settings()
        settings.setModelTier("manual")
        settings.selectDownloadedModel("new-download", settings.modelSelectionVersion)
        assertEquals("new-download", settings.modelTier.first())
    }

    @Test
    fun `구 모델이 새 ID로 이전되면 선택값이 일치할 때만 새 ID로 바꾼다`() = runTest {
        val settings = settings()
        settings.setModelTier("old-4s")
        settings.migrateModelTier("old-4s", "demucs-4s")
        assertEquals("demucs-4s", settings.modelTier.first())

        settings.setModelTier("scnet-roformer")
        settings.migrateModelTier("old-4s", "demucs-4s")
        assertEquals("scnet-roformer", settings.modelTier.first())
    }

    @Test
    fun `GPU 가속은 기본 켜짐이고 토글 값을 저장한다`() = runTest {
        val settings = settings()
        assertTrue(settings.gpuAcceleration.first())
        settings.setGpuAcceleration(false)
        assertFalse(settings.gpuAcceleration.first())
        settings.setGpuAcceleration(true)
        assertTrue(settings.gpuAcceleration.first())
    }

    @Test
    fun `GPU 방식은 기본 Vulkan이고 고른 방식을 저장한다`() = runTest {
        val settings = settings()
        assertEquals(GpuMethod.VULKAN, settings.gpuMethod.first())
        settings.setGpuMethod(GpuMethod.OPENCL)
        assertEquals(GpuMethod.OPENCL, settings.gpuMethod.first())
        settings.setGpuMethod(GpuMethod.HEXAGON)
        assertEquals(GpuMethod.HEXAGON, settings.gpuMethod.first())
        settings.setGpuMethod(GpuMethod.VULKAN)
        assertEquals(GpuMethod.VULKAN, settings.gpuMethod.first())

        assertEquals(GpuMethod.VULKAN, GpuMethod.fromId(null))
        assertEquals(GpuMethod.VULKAN, GpuMethod.fromId("webgpu"))
    }

    @Test
    fun `BPM 모델은 기본 소형이고 다운로드 완료 시 수동 선택을 덮지 않는다`() = runTest {
        val settings = settings()
        assertEquals(BeatModel.SMALL, settings.beatModel.first())

        val v1 = settings.beatModelSelectionVersion
        settings.selectDownloadedBeatModel(BeatModel.FINAL, v1)
        assertEquals(BeatModel.FINAL, settings.beatModel.first())

        val v2 = settings.beatModelSelectionVersion
        settings.setBeatModel(BeatModel.SMALL)
        settings.selectDownloadedBeatModel(BeatModel.FINAL, v2)
        assertEquals(BeatModel.SMALL, settings.beatModel.first())
    }

    @Test
    fun `코드 모델은 기본 BTC 단독이고 다운로드 완료 시 수동 선택을 덮지 않는다`() = runTest {
        val settings = settings()
        assertEquals(ChordModel.BTC_LARGE, settings.chordModel.first())

        val v1 = settings.chordModelSelectionVersion
        settings.selectDownloadedChordModel(ChordModel.ENSEMBLE, v1)
        assertEquals(ChordModel.ENSEMBLE, settings.chordModel.first())

        val v2 = settings.chordModelSelectionVersion
        settings.setChordModel(ChordModel.BTC_LARGE)
        settings.selectDownloadedChordModel(ChordModel.ENSEMBLE, v2)
        assertEquals(ChordModel.BTC_LARGE, settings.chordModel.first())

        assertEquals(ChordModel.BTC_LARGE, ChordModel.fromId(null))
        assertEquals(ChordModel.BTC_LARGE, ChordModel.fromId("unknown_chord_model"))
        assertEquals(ChordModel.ENSEMBLE, ChordModel.fromId(ChordModel.ENSEMBLE.id))
    }

    @Test
    fun `메트로놈 스타일은 기본 진자이고 선택한 스타일을 저장한다`() = runTest {
        val settings = settings()
        assertEquals(MetronomeStyle.PENDULUM, settings.metronomeStyle.first())
        for (style in MetronomeStyle.entries) {
            settings.setMetronomeStyle(style)
            assertEquals(style, settings.metronomeStyle.first())
        }
    }

    @Test
    fun `라이브러리 정렬은 기본 최신순이고 선택한 정렬을 저장한다`() = runTest {
        val settings = settings()
        assertEquals(LibrarySort.RECENT, settings.librarySort.first())
        for (sort in LibrarySort.entries) {
            settings.setLibrarySort(sort)
            assertEquals(sort, settings.librarySort.first())
        }
    }

    @Test
    fun `튜너 설정은 기본값과 범위 제한을 유지하고 저장한다`() = runTest {
        val settings = settings()
        assertEquals(TunerTheory.DEFAULT_A4_HZ, settings.tunerA4Hz.first())
        assertFalse(settings.tunerPreferFlats.first())
        assertTrue(settings.tunerSoundEnabled.first())
        assertEquals(TuningPresets.CHROMATIC.id, settings.tunerPresetId.first())

        settings.setTunerA4Hz(460)
        assertEquals(TunerTheory.MAX_A4_HZ, settings.tunerA4Hz.first())
        settings.setTunerA4Hz(410)
        assertEquals(TunerTheory.MIN_A4_HZ, settings.tunerA4Hz.first())
        settings.setTunerA4Hz(442)
        assertEquals(442, settings.tunerA4Hz.first())

        settings.setTunerPreferFlats(true)
        assertTrue(settings.tunerPreferFlats.first())
        settings.setTunerSoundEnabled(false)
        assertFalse(settings.tunerSoundEnabled.first())

        settings.setTunerPresetId("guitar6_drop_d")
        assertEquals("guitar6_drop_d", settings.tunerPresetId.first())
        settings.setTunerPresetId("nonexistent_preset")
        assertEquals(TuningPresets.CHROMATIC.id, settings.tunerPresetId.first())
    }

    @Test
    fun `커스텀 튜닝 저장과 삭제 시 선택 상태가 일관되게 갱신되고 무효 입력은 무시된다`() = runTest {
        val settings = settings()
        val facgce = TuningPresets.createCustom(
            id = "custom_1",
            name = "FACGCE",
            midisLowToHigh = listOf(41, 45, 48, 55, 60, 64),
        )
        settings.saveCustomTuning(facgce)
        assertEquals("custom_1", settings.tunerPresetId.first())
        assertEquals(listOf(41, 45, 48, 55, 60, 64), settings.tunerCustomPresets.first().single().strings.map { it.midi })

        // 무효 커스텀(줄 수 부족)은 저장·선택을 오염시키지 않는다
        val invalid = TuningPreset(
            id = "custom_invalid",
            group = InstrumentGroup.CUSTOM,
            name = "Invalid",
            subtitle = "E2",
            strings = facgce.strings.take(2),
            isCustom = true,
        )
        settings.saveCustomTuning(invalid)
        assertEquals("custom_1", settings.tunerPresetId.first())
        assertEquals(1, settings.tunerCustomPresets.first().size)

        // 현재 선택된 커스텀 튜닝 삭제 시 크로매틱으로 되돌린다
        settings.deleteCustomTuning("custom_1")
        assertTrue(settings.tunerCustomPresets.first().isEmpty())
        assertEquals(TuningPresets.CHROMATIC.id, settings.tunerPresetId.first())
    }

    private fun TestScope.settings() = SettingsStore(
        PreferenceDataStoreFactory.create(scope = backgroundScope) {
            File(tmp.newFolder(), "settings.preferences_pb")
        },
    )
}
