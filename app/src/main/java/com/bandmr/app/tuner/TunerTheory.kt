package com.bandmr.app.tuner

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 튜너의 음정 수학(MIDI ↔ Hz ↔ 센트)과 범용 악기/튜닝 프리셋 정의.
 */
object TunerTheory {
    const val DEFAULT_A4_HZ = 440
    const val MIN_A4_HZ = 430
    const val MAX_A4_HZ = 450

    /** 정음 판정 허용 오차(센트). 상용 튜너 평균(±3~5센트)에 맞춘다. */
    const val IN_TUNE_CENTS = 4.0f

    private val SHARP_NAMES = arrayOf("C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B")
    private val FLAT_NAMES = arrayOf("C", "D♭", "D", "E♭", "E", "F", "G♭", "G", "A♭", "A", "B♭", "B")

    fun midiToHz(midi: Int, a4Hz: Double = DEFAULT_A4_HZ.toDouble()): Double =
        a4Hz * 2.0.pow((midi - 69) / 12.0)

    fun hzToMidiFloat(hz: Double, a4Hz: Double = DEFAULT_A4_HZ.toDouble()): Double =
        69.0 + 12.0 * (ln(hz / a4Hz) / ln(2.0))

    fun centsBetween(detectedHz: Double, targetHz: Double): Float {
        if (detectedHz <= 0.0 || targetHz <= 0.0) return 0f
        return (1200.0 * (ln(detectedHz / targetHz) / ln(2.0))).toFloat()
    }

    fun noteName(midi: Int, preferFlats: Boolean): String {
        val pc = ((midi % 12) + 12) % 12
        return if (preferFlats) FLAT_NAMES[pc] else SHARP_NAMES[pc]
    }

    fun octave(midi: Int): Int = Math.floorDiv(midi, 12) - 1

    fun noteLabel(midi: Int, preferFlats: Boolean): String = "${noteName(midi, preferFlats)}${octave(midi)}"

    /**
     * 크로매틱 기준 가장 가까운 반음과 센트 오차(-50..+50)를 구한다.
     */
    fun toChromaticPitch(
        hz: Double,
        a4Hz: Double = DEFAULT_A4_HZ.toDouble(),
        preferFlats: Boolean = false,
    ): PitchNote {
        val midiFloat = hzToMidiFloat(hz, a4Hz)
        val nearestMidi = midiFloat.roundToInt()
        val targetHz = midiToHz(nearestMidi, a4Hz)
        val cents = centsBetween(hz, targetHz)
        return PitchNote(
            midi = nearestMidi,
            noteName = noteName(nearestMidi, preferFlats),
            octave = octave(nearestMidi),
            targetHz = targetHz,
            cents = cents,
        )
    }

    /**
     * 프리셋의 줄 목록 중 감지 주파수에 로그 거리(반음 거리)가 가장 가까운 줄을 고른다.
     */
    fun nearestString(
        hz: Double,
        preset: TuningPreset,
        a4Hz: Double = DEFAULT_A4_HZ.toDouble(),
    ): TuningString? {
        if (preset.strings.isEmpty() || hz <= 0.0) return null
        val midiFloat = hzToMidiFloat(hz, a4Hz)
        return preset.strings.minByOrNull { abs(midiFloat - it.midi) }
    }
}

data class PitchNote(
    val midi: Int,
    val noteName: String,
    val octave: Int,
    val targetHz: Double,
    val cents: Float,
)

data class TuningString(
    /** 낮은 음 줄부터 높은 음 줄 순서로 표기할 때의 줄 번호(기타 6현 기준 6..1) */
    val stringNumber: Int,
    val midi: Int,
) {
    fun noteName(preferFlats: Boolean): String = TunerTheory.noteName(midi, preferFlats)
    fun octave(): Int = TunerTheory.octave(midi)
    fun label(preferFlats: Boolean): String = TunerTheory.noteLabel(midi, preferFlats)
    fun frequencyHz(a4Hz: Double = TunerTheory.DEFAULT_A4_HZ.toDouble()): Double = TunerTheory.midiToHz(midi, a4Hz)
}

enum class InstrumentGroup(val label: String) {
    CHROMATIC("크로매틱"),
    GUITAR_6("기타 6현"),
    GUITAR_7("기타 7현"),
    BASS_4("베이스 4현"),
    BASS_5("베이스 5현"),
    UKULELE("우쿨렐레"),
    CUSTOM("커스텀"),
}

data class TuningPreset(
    val id: String,
    val group: InstrumentGroup,
    val name: String,
    val subtitle: String,
    val strings: List<TuningString>,
    val defaultPreferFlats: Boolean = false,
    val isCustom: Boolean = false,
) {
    val isChromatic: Boolean get() = group == InstrumentGroup.CHROMATIC
}

object TuningPresets {
    val CHROMATIC = TuningPreset(
        id = "chromatic",
        group = InstrumentGroup.CHROMATIC,
        name = "크로매틱",
        subtitle = "모든 악기 · 전 음역 자동 감지",
        strings = emptyList(),
    )

    private fun stringsFromLowToHigh(vararg midis: Int): List<TuningString> {
        val count = midis.size
        return midis.mapIndexed { idx, midi ->
            TuningString(stringNumber = count - idx, midi = midi)
        }
    }

    val ALL: List<TuningPreset> = listOf(
        CHROMATIC,
        // 기타 6현
        TuningPreset(
            id = "guitar6_standard",
            group = InstrumentGroup.GUITAR_6,
            name = "Standard",
            subtitle = "E A D G B E",
            strings = stringsFromLowToHigh(40, 45, 50, 55, 59, 64),
        ),
        TuningPreset(
            id = "guitar6_eb",
            group = InstrumentGroup.GUITAR_6,
            name = "Half-Step Down (E♭)",
            subtitle = "E♭ A♭ D♭ G♭ B♭ E♭",
            strings = stringsFromLowToHigh(39, 44, 49, 54, 58, 63),
            defaultPreferFlats = true,
        ),
        TuningPreset(
            id = "guitar6_d_standard",
            group = InstrumentGroup.GUITAR_6,
            name = "Whole-Step Down (D)",
            subtitle = "D G C F A D",
            strings = stringsFromLowToHigh(38, 43, 48, 53, 57, 62),
        ),
        TuningPreset(
            id = "guitar6_drop_d",
            group = InstrumentGroup.GUITAR_6,
            name = "Drop D",
            subtitle = "D A D G B E",
            strings = stringsFromLowToHigh(38, 45, 50, 55, 59, 64),
        ),
        TuningPreset(
            id = "guitar6_drop_cs",
            group = InstrumentGroup.GUITAR_6,
            name = "Drop C♯ / D♭",
            subtitle = "D♭ A♭ D♭ G♭ B♭ E♭",
            strings = stringsFromLowToHigh(37, 44, 49, 54, 58, 63),
            defaultPreferFlats = true,
        ),
        TuningPreset(
            id = "guitar6_drop_c",
            group = InstrumentGroup.GUITAR_6,
            name = "Drop C",
            subtitle = "C G C F A D",
            strings = stringsFromLowToHigh(36, 43, 48, 53, 57, 62),
        ),
        TuningPreset(
            id = "guitar6_open_g",
            group = InstrumentGroup.GUITAR_6,
            name = "Open G",
            subtitle = "D G D G B D",
            strings = stringsFromLowToHigh(38, 43, 50, 55, 59, 62),
        ),
        TuningPreset(
            id = "guitar6_open_d",
            group = InstrumentGroup.GUITAR_6,
            name = "Open D",
            subtitle = "D A D F♯ A D",
            strings = stringsFromLowToHigh(38, 45, 50, 54, 57, 62),
        ),
        TuningPreset(
            id = "guitar6_dadgad",
            group = InstrumentGroup.GUITAR_6,
            name = "DADGAD",
            subtitle = "D A D G A D",
            strings = stringsFromLowToHigh(38, 45, 50, 55, 57, 62),
        ),
        // 기타 7현
        TuningPreset(
            id = "guitar7_standard",
            group = InstrumentGroup.GUITAR_7,
            name = "Standard (7현)",
            subtitle = "B E A D G B E",
            strings = stringsFromLowToHigh(35, 40, 45, 50, 55, 59, 64),
        ),
        TuningPreset(
            id = "guitar7_drop_a",
            group = InstrumentGroup.GUITAR_7,
            name = "Drop A (7현)",
            subtitle = "A E A D G B E",
            strings = stringsFromLowToHigh(33, 40, 45, 50, 55, 59, 64),
        ),
        // 베이스 4현
        TuningPreset(
            id = "bass4_standard",
            group = InstrumentGroup.BASS_4,
            name = "Standard (4현)",
            subtitle = "E A D G",
            strings = stringsFromLowToHigh(28, 33, 38, 43),
        ),
        TuningPreset(
            id = "bass4_eb",
            group = InstrumentGroup.BASS_4,
            name = "Half-Step Down (E♭)",
            subtitle = "E♭ A♭ D♭ G♭",
            strings = stringsFromLowToHigh(27, 32, 37, 42),
            defaultPreferFlats = true,
        ),
        TuningPreset(
            id = "bass4_d_standard",
            group = InstrumentGroup.BASS_4,
            name = "Whole-Step Down (D)",
            subtitle = "D G C F",
            strings = stringsFromLowToHigh(26, 31, 36, 41),
        ),
        TuningPreset(
            id = "bass4_drop_d",
            group = InstrumentGroup.BASS_4,
            name = "Drop D (4현)",
            subtitle = "D A D G",
            strings = stringsFromLowToHigh(26, 33, 38, 43),
        ),
        // 베이스 5현
        TuningPreset(
            id = "bass5_standard",
            group = InstrumentGroup.BASS_5,
            name = "Standard (5현)",
            subtitle = "B E A D G",
            strings = stringsFromLowToHigh(23, 28, 33, 38, 43),
        ),
        TuningPreset(
            id = "bass5_eb",
            group = InstrumentGroup.BASS_5,
            name = "Half-Step Down (5현)",
            subtitle = "B♭ E♭ A♭ D♭ G♭",
            strings = stringsFromLowToHigh(22, 27, 32, 37, 42),
            defaultPreferFlats = true,
        ),
        // 우쿨렐레
        TuningPreset(
            id = "ukulele_standard",
            group = InstrumentGroup.UKULELE,
            name = "Standard (High G)",
            subtitle = "G4 C4 E4 A4",
            strings = stringsFromLowToHigh(67, 60, 64, 69),
        ),
        TuningPreset(
            id = "ukulele_low_g",
            group = InstrumentGroup.UKULELE,
            name = "Low G",
            subtitle = "G3 C4 E4 A4",
            strings = stringsFromLowToHigh(55, 60, 64, 69),
        ),
    )

    fun byId(id: String?, customPresets: List<TuningPreset> = emptyList()): TuningPreset {
        if (id == null) return CHROMATIC
        return customPresets.firstOrNull { it.id == id }
            ?: ALL.firstOrNull { it.id == id }
            ?: CHROMATIC
    }

    fun byGroup(group: InstrumentGroup, customPresets: List<TuningPreset> = emptyList()): List<TuningPreset> =
        if (group == InstrumentGroup.CUSTOM) customPresets else ALL.filter { it.group == group }

    fun customSubtitle(strings: List<TuningString>, preferFlats: Boolean): String =
        strings.joinToString(" ") { it.label(preferFlats) }

    fun createCustom(
        id: String,
        name: String,
        midisLowToHigh: List<Int>,
        preferFlats: Boolean = false,
    ): TuningPreset {
        val clamped = midisLowToHigh
            .take(MAX_CUSTOM_STRINGS)
            .map { it.coerceIn(MIN_CUSTOM_MIDI, MAX_CUSTOM_MIDI) }
        val strings = clamped.mapIndexed { idx, midi ->
            TuningString(stringNumber = clamped.size - idx, midi = midi)
        }
        val subtitle = customSubtitle(strings, preferFlats)
        val resolvedName = name.trim().ifEmpty { subtitle }
        return TuningPreset(
            id = id,
            group = InstrumentGroup.CUSTOM,
            name = resolvedName,
            subtitle = subtitle,
            strings = strings,
            defaultPreferFlats = preferFlats,
            isCustom = true,
        )
    }

    const val CUSTOM_ID_PREFIX = "custom_"
    const val MIN_CUSTOM_STRINGS = 4
    const val MAX_CUSTOM_STRINGS = 7
    /** A0 (27.5 Hz) ~ E6 (1318.5 Hz): PitchDetector 감지 범위 내 */
    const val MIN_CUSTOM_MIDI = 21
    const val MAX_CUSTOM_MIDI = 88
}

/**
 * 커스텀 튜닝 프리셋 목록을 외부 직렬화 라이브러리 없이 DataStore 문자열로 왕복 저장한다.
 * 한 줄에 하나씩 `id\tescapedName\tpreferFlats(0|1)\tmidi1,midi2,...` 형식을 사용한다.
 */
object CustomTuningCodec {
    fun encode(presets: List<TuningPreset>): String = presets
        .filter { it.isCustom && it.strings.size in TuningPresets.MIN_CUSTOM_STRINGS..TuningPresets.MAX_CUSTOM_STRINGS }
        .joinToString("\n") { p ->
            val midis = p.strings.joinToString(",") { it.midi.toString() }
            val flats = if (p.defaultPreferFlats) "1" else "0"
            "${escape(p.id)}\t${escape(p.name)}\t$flats\t$midis"
        }

    fun decode(raw: String?): List<TuningPreset> {
        if (raw.isNullOrBlank()) return emptyList()
        val out = ArrayList<TuningPreset>()
        val seenIds = HashSet<String>()
        for (line in raw.lineSequence()) {
            if (line.isBlank()) continue
            val parts = line.split('\t')
            if (parts.size != 4) continue
            val id = unescape(parts[0]).trim()
            if (id.isEmpty() || !seenIds.add(id)) continue
            val name = unescape(parts[1])
            val preferFlats = parts[2] == "1"
            val midis = parts[3].split(',').mapNotNull { it.trim().toIntOrNull() }
            if (midis.size !in TuningPresets.MIN_CUSTOM_STRINGS..TuningPresets.MAX_CUSTOM_STRINGS) continue
            out += TuningPresets.createCustom(
                id = id,
                name = name,
                midisLowToHigh = midis,
                preferFlats = preferFlats,
            )
        }
        return out
    }

    private fun escape(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '\t' -> append("\\t")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                else -> append(ch)
            }
        }
    }

    private fun unescape(value: String): String = buildString(value.length) {
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\' && i + 1 < value.length) {
                when (value[i + 1]) {
                    '\\' -> append('\\')
                    't' -> append('\t')
                    'n' -> append('\n')
                    'r' -> append('\r')
                    else -> append(value[i + 1])
                }
                i += 2
            } else {
                append(ch)
                i++
            }
        }
    }
}
