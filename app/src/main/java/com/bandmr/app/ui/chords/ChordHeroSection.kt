package com.bandmr.app.ui.chords

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
    onCapoChange: (Int) -> Unit,
    fretboardHeight: Dp = 160.dp,
    compact: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val soundingCurrent = beatState?.currentChordId
        ?.let { ChordSymbol.fromBtcId(it)?.transpose(semitones) }
    val shapeCurrent = soundingCurrent?.capoShape(capo)
    val soundingNext = beatState?.nextChordId
        ?.let { ChordSymbol.fromBtcId(it)?.transpose(semitones) }
    val shapeNext = soundingNext?.capoShape(capo)

    val voicings = remember(shapeCurrent?.btcId) {
        shapeCurrent?.let { GuitarVoicings.forChord(it) }.orEmpty()
    }
    val selectedIdx = shapeCurrent?.let {
        val raw = voicingSelections[it.btcId] ?: 0
        if (voicings.isNotEmpty()) raw % voicings.size else 0
    } ?: 0
    val activeVoicing = voicings.getOrNull(selectedIdx)

    val displayCurrentName = shapeCurrent?.format(preferFlatsShape) ?: "N.C."
    val displayNextName = shapeNext?.format(preferFlatsShape) ?: if (beatState?.nextChordId != null) "N.C." else null
    val activeMeasure = beatState?.measureIndex?.let { measures.getOrNull(it) }
    val beatsInBar = activeMeasure?.slots?.size ?: 4
    val showCapoRec = capoRecommendation.capo != capo &&
        capoRecommendation.openRatio > capoRecommendation.openRatioAtZero + 0.12f

    HorizontalFretboardCard(
        chordName = displayCurrentName,
        keyLabel = keyLabel,
        soundingChordName = soundingCurrent?.format(preferFlatsSounding),
        nextChordName = displayNextName,
        beatsUntilNext = beatState?.beatsUntilNext,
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
                voicingSelections[chord.btcId] = (selectedIdx + 1) % voicings.size
            }
        },
        recommendedCapoChip = if (showCapoRec) {
            {
                Box(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .widthIn(min = 48.dp)
                        .clip(MaterialTheme.shapes.extraSmall)
                        .clickable(role = Role.Button) { onCapoChange(capoRecommendation.capo) },
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Text(
                            text = "추천 카포 ${capoRecommendation.capo}",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        } else {
            null
        },
        fretboardHeight = fretboardHeight,
        compact = compact,
        modifier = modifier,
    )
}
