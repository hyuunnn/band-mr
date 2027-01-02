package com.bandmr.app.ui.chords

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.bandmr.app.chords.CapoRecommendation
import com.bandmr.app.chords.ChordMeasure
import com.bandmr.app.chords.ChordSymbol
import com.bandmr.app.chords.GuitarVoicings
import com.bandmr.app.chords.LiveChordSnapshot

@Composable
internal fun LiveChordHeroSection(
    measures: List<ChordMeasure>,
    beatState: LiveChordSnapshot?,
    slotProgress: () -> Float,
    keyLabel: String?,
    semitones: Int,
    capo: Int,
    preferFlatsShape: Boolean,
    preferFlatsSounding: Boolean,
    capoRecommendation: CapoRecommendation,
    voicingSelections: MutableMap<Int, Int>,
    fretboardHeight: Dp = 160.dp,
    compact: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val soundingCurrent = beatState?.currentChordId
        ?.let { ChordSymbol.fromBtcId(it)?.transpose(semitones) }
    val shapeCurrent = soundingCurrent?.capoShape(capo)

    val voicings = remember(shapeCurrent?.id) {
        shapeCurrent?.let { GuitarVoicings.forChord(it) }.orEmpty()
    }
    val selectedIdx = shapeCurrent?.let {
        val raw = voicingSelections[it.id] ?: 0
        if (voicings.isNotEmpty()) raw % voicings.size else 0
    } ?: 0
    val activeVoicing = voicings.getOrNull(selectedIdx)

    val displayCurrentName = shapeCurrent?.format(preferFlatsShape) ?: "N.C."
    val fallbackBaseName = if (activeVoicing?.baseFallback == true && shapeCurrent != null) {
        shapeCurrent.withoutBass().format(preferFlatsShape)
    } else {
        null
    }
    val activeMeasure = beatState?.measureIndex?.let { measures.getOrNull(it) }
    val beatsInBar = activeMeasure?.slots?.size ?: 4
    val recommendedCapo = capoRecommendation.capo.takeIf {
        capoRecommendation.capo != capo &&
            capoRecommendation.openRatio > capoRecommendation.openRatioAtZero + 0.12f
    }

    HorizontalFretboardCard(
        chordName = displayCurrentName,
        keyLabel = keyLabel,
        soundingChordName = soundingCurrent?.format(preferFlatsSounding),
        beatInBar = beatState?.slotIndex ?: 0,
        beatsInBar = beatsInBar,
        slotProgress = slotProgress,
        capo = capo,
        voicing = activeVoicing,
        voicingIndex = selectedIdx,
        voicingCount = voicings.size,
        onCycleVoicing = {
            val chord = shapeCurrent ?: return@HorizontalFretboardCard
            if (voicings.size > 1) {
                voicingSelections[chord.id] = (selectedIdx + 1) % voicings.size
            }
        },
        recommendedCapo = recommendedCapo,
        fallbackBaseName = fallbackBaseName,
        fretboardHeight = fretboardHeight,
        compact = compact,
        modifier = modifier,
    )
}
