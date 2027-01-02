package com.bandmr.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.bandmr.app.chords.ChordModel
import com.bandmr.app.rhythm.BeatModel
import com.bandmr.app.separation.Tier
import com.bandmr.app.tuner.CustomTuningCodec
import com.bandmr.app.tuner.TunerTheory
import com.bandmr.app.tuner.TuningPreset
import com.bandmr.app.tuner.TuningPresets
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicLong

private val Context.dataStore by preferencesDataStore(name = "settings")

class SettingsStore internal constructor(private val dataStore: DataStore<Preferences>) {
    constructor(context: Context) : this(context.dataStore)

    private val selectionVersion = AtomicLong()
    val modelSelectionVersion: Long get() = selectionVersion.get()
    private val beatSelectionVersion = AtomicLong()
    internal val beatModelSelectionVersion: Long get() = beatSelectionVersion.get()
    private val chordSelectionVersion = AtomicLong()
    internal val chordModelSelectionVersion: Long get() = chordSelectionVersion.get()

    private val aiKey = booleanPreferencesKey("ai_enabled")
    private val tierKey = stringPreferencesKey("model_tier")
    private val vocalStrengthKey = floatPreferencesKey("vocal_strength")
    private val designKey = stringPreferencesKey("app_design")
    private val gpuAccelerationKey = booleanPreferencesKey("gpu_acceleration")
    private val gpuMethodKey = stringPreferencesKey("gpu_method")
    private val beatModelKey = stringPreferencesKey("beat_model")
    private val chordModelKey = stringPreferencesKey("chord_model")
    private val metronomeStyleKey = stringPreferencesKey("metronome_style")
    private val librarySortKey = stringPreferencesKey("library_sort")
    private val tunerA4HzKey = intPreferencesKey("tuner_a4_hz")
    private val tunerPreferFlatsKey = booleanPreferencesKey("tuner_prefer_flats")
    private val tunerSoundEnabledKey = booleanPreferencesKey("tuner_sound_enabled")
    private val tunerPresetIdKey = stringPreferencesKey("tuner_preset_id")
    private val tunerCustomPresetsKey = stringPreferencesKey("tuner_custom_presets")

    val design: Flow<AppDesign> = dataStore.data.map { AppDesign.fromId(it[designKey]) }

    /** 첫 프레임 전에 읽는다. 구독 초기값을 기본 테마로 두면 그 색이 먼저 보였다가 바뀐다. */
    fun startupDesign(): AppDesign = runBlocking { design.first() }

    suspend fun setDesign(design: AppDesign) {
        dataStore.edit { it[designKey] = design.id }
    }

    val aiEnabled: Flow<Boolean> = dataStore.data.map { it[aiKey] ?: false }

    val modelTier: Flow<String> = dataStore.data.map { it[tierKey] ?: Tier.DEMUCS_6.id }

    /** AI OFF 보컬 제거 강도 0..1 (기본 1 = 강하게) */
    val vocalStrength: Flow<Float> =
        dataStore.data.map { it[vocalStrengthKey] ?: 1f }

    /** AI 분리를 GPU로 할지 여부 (기본 켜짐). 켜져 있으면 GPU로만, 꺼져 있으면 CPU로만 분리한다 */
    val gpuAcceleration: Flow<Boolean> =
        dataStore.data.map { it[gpuAccelerationKey] ?: true }

    val gpuMethod: Flow<GpuMethod> = dataStore.data.map { GpuMethod.fromId(it[gpuMethodKey]) }

    suspend fun setGpuMethod(method: GpuMethod) {
        dataStore.edit { it[gpuMethodKey] = method.id }
    }

    internal val beatModel: Flow<BeatModel> = dataStore.data.map { BeatModel.fromId(it[beatModelKey]) }
    internal val chordModel: Flow<ChordModel> = dataStore.data.map { ChordModel.fromId(it[chordModelKey]) }
    val metronomeStyle: Flow<MetronomeStyle> = dataStore.data.map { MetronomeStyle.fromId(it[metronomeStyleKey]) }

    suspend fun setMetronomeStyle(style: MetronomeStyle) {
        dataStore.edit { it[metronomeStyleKey] = style.id }
    }

    val librarySort: Flow<LibrarySort> = dataStore.data.map { LibrarySort.fromId(it[librarySortKey]) }

    suspend fun setLibrarySort(sort: LibrarySort) {
        dataStore.edit { it[librarySortKey] = sort.id }
    }

    internal suspend fun setBeatModel(model: BeatModel) {
        beatSelectionVersion.incrementAndGet()
        dataStore.edit { it[beatModelKey] = model.id }
    }

    /** 다운로드 중 사용자가 BPM 모델을 다시 골랐다면 그 선택을 보존한다. */
    internal suspend fun selectDownloadedBeatModel(model: BeatModel, expectedVersion: Long) {
        dataStore.edit {
            if (beatSelectionVersion.get() == expectedVersion) it[beatModelKey] = model.id
        }
    }

    internal suspend fun setChordModel(model: ChordModel) {
        chordSelectionVersion.incrementAndGet()
        dataStore.edit { it[chordModelKey] = model.id }
    }

    /** 다운로드 중 사용자가 코드 분석 모델을 다시 골랐다면 그 선택을 보존한다. */
    internal suspend fun selectDownloadedChordModel(model: ChordModel, expectedVersion: Long) {
        dataStore.edit {
            if (chordSelectionVersion.get() == expectedVersion) it[chordModelKey] = model.id
        }
    }

    suspend fun setAiEnabled(value: Boolean) {
        dataStore.edit { it[aiKey] = value }
    }

    suspend fun setGpuAcceleration(value: Boolean) {
        dataStore.edit { it[gpuAccelerationKey] = value }
    }

    suspend fun setModelTier(id: String) {
        selectionVersion.incrementAndGet()
        dataStore.edit { it[tierKey] = id }
    }

    /** 다운로드 중 사용자가 모델을 다시 골랐다면 그 선택을 보존한다. */
    suspend fun selectDownloadedModel(id: String, expectedVersion: Long) {
        dataStore.edit {
            if (selectionVersion.get() == expectedVersion) it[tierKey] = id
        }
    }

    /** 구 모델 파일이 새 ID 경로로 옮겨졌을 때, 저장된 선택이 그 구 ID였다면 새 ID로 맞춘다. */
    suspend fun migrateModelTier(oldId: String, newId: String) {
        dataStore.edit {
            if (it[tierKey] == oldId) it[tierKey] = newId
        }
    }

    suspend fun setVocalStrength(value: Float) {
        dataStore.edit { it[vocalStrengthKey] = value.coerceIn(0f, 1f) }
    }

    val tunerA4Hz: Flow<Int> = dataStore.data.map {
        (it[tunerA4HzKey] ?: TunerTheory.DEFAULT_A4_HZ).coerceIn(TunerTheory.MIN_A4_HZ, TunerTheory.MAX_A4_HZ)
    }

    suspend fun setTunerA4Hz(hz: Int) {
        dataStore.edit { it[tunerA4HzKey] = hz.coerceIn(TunerTheory.MIN_A4_HZ, TunerTheory.MAX_A4_HZ) }
    }

    val tunerPreferFlats: Flow<Boolean> = dataStore.data.map { it[tunerPreferFlatsKey] ?: false }

    suspend fun setTunerPreferFlats(preferFlats: Boolean) {
        dataStore.edit { it[tunerPreferFlatsKey] = preferFlats }
    }

    val tunerSoundEnabled: Flow<Boolean> = dataStore.data.map { it[tunerSoundEnabledKey] ?: true }

    suspend fun setTunerSoundEnabled(enabled: Boolean) {
        dataStore.edit { it[tunerSoundEnabledKey] = enabled }
    }

    val tunerPresetId: Flow<String> = dataStore.data.map { it[tunerPresetIdKey] ?: TuningPresets.CHROMATIC.id }

    suspend fun setTunerPresetId(presetId: String) {
        dataStore.edit { prefs ->
            val custom = CustomTuningCodec.decode(prefs[tunerCustomPresetsKey])
            prefs[tunerPresetIdKey] = TuningPresets.byId(presetId, custom).id
        }
    }

    val tunerCustomPresets: Flow<List<TuningPreset>> = dataStore.data.map {
        CustomTuningCodec.decode(it[tunerCustomPresetsKey])
    }

    suspend fun saveCustomTuning(preset: TuningPreset) {
        if (!preset.isCustom || preset.id.isBlank() ||
            preset.strings.size !in TuningPresets.MIN_CUSTOM_STRINGS..TuningPresets.MAX_CUSTOM_STRINGS
        ) {
            return
        }
        dataStore.edit { prefs ->
            val current = CustomTuningCodec.decode(prefs[tunerCustomPresetsKey]).toMutableList()
            val idx = current.indexOfFirst { it.id == preset.id }
            if (idx >= 0) current[idx] = preset else current.add(0, preset)
            prefs[tunerCustomPresetsKey] = CustomTuningCodec.encode(current)
            prefs[tunerPresetIdKey] = preset.id
        }
    }

    suspend fun deleteCustomTuning(id: String) {
        dataStore.edit { prefs ->
            val remaining = CustomTuningCodec.decode(prefs[tunerCustomPresetsKey]).filterNot { it.id == id }
            prefs[tunerCustomPresetsKey] = CustomTuningCodec.encode(remaining)
            if (prefs[tunerPresetIdKey] == id) {
                prefs[tunerPresetIdKey] = TuningPresets.CHROMATIC.id
            }
        }
    }
}
