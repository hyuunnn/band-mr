package com.bandmr.app.ui.chords

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bandmr.app.chords.ChordMeasure
import com.bandmr.app.chords.ChordSymbol

@Composable
internal fun MeasureGridSection(
    measures: List<ChordMeasure>,
    gridState: LazyGridState,
    columns: Int,
    activeMeasureIndex: Int,
    activeSlotIndex: Int,
    semitones: Int,
    capo: Int,
    preferFlats: Boolean,
    onSeekToFrame: (Long) -> Unit,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
    modifier: Modifier = Modifier,
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        state = gridState,
        modifier = modifier,
        contentPadding = contentPadding,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(measures, key = { it.index }) { measure ->
            val isActiveMeasure = measure.index == activeMeasureIndex
            val activeSlotIdx = if (isActiveMeasure) activeSlotIndex else -1
            MeasureCell(
                measure = measure,
                active = isActiveMeasure,
                activeSlotIndex = activeSlotIdx,
                semitones = semitones,
                capo = capo,
                preferFlats = preferFlats,
                onSeekToFrame = onSeekToFrame,
            )
        }
    }
}

@Composable
private fun MeasureCell(
    measure: ChordMeasure,
    active: Boolean,
    activeSlotIndex: Int,
    semitones: Int,
    capo: Int,
    preferFlats: Boolean,
    onSeekToFrame: (Long) -> Unit,
) {
    val bg = if (active) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val border = if (active) {
        BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
    } else {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    }

    val runs = remember(measure, semitones, capo, preferFlats) {
        buildMeasureChordRuns(measure, semitones, capo, preferFlats)
    }
    val currentSeek by rememberUpdatedState(onSeekToFrame)
    val multiRun = runs.size > 1
    val hasNarrowBeat = measure.slots.size >= 4 && runs.any { it.span == 1 }
    val denseMeasure = runs.size >= 3 || hasNarrowBeat
    val cardTapModifier = if (multiRun) {
        // 다중 코드 마디는 안쪽 코드 블럭만 TalkBack 버튼으로 노출해 중복 낭독을 막고,
        // 마디 번호·여백 터치 시에는 시맨틱 없는 제스처로 마디 시작으로 시크한다.
        Modifier.pointerInput(measure.startFrame) {
            detectTapGestures { currentSeek(measure.startFrame) }
        }
    } else {
        val singleLabel = runs.firstOrNull()?.label ?: "코드 없음"
        Modifier
            .semantics {
                contentDescription = "${measure.index + 1}마디, $singleLabel"
                if (active) stateDescription = "현재 마디"
            }
            .clickable(onClickLabel = "이동", role = Role.Button) { onSeekToFrame(measure.startFrame) }
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = bg,
        border = border,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(cardTapModifier)
                .padding(horizontal = if (denseMeasure) 6.dp else 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "${measure.index + 1}",
                style = MaterialTheme.typography.labelSmall,
                color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.clearAndSetSemantics {},
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(if (denseMeasure) 2.dp else 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (run in runs) {
                    val startIdx = run.startIdx
                    val span = run.span
                    val label = run.label ?: "—"
                    val isRunActive = activeSlotIndex in startIdx until (startIdx + span)
                    val runTapModifier = if (multiRun) {
                        val beatDesc = if (run.firstBeat == run.lastBeat) {
                            "${run.firstBeat}박"
                        } else {
                            "${run.firstBeat}~${run.lastBeat}박"
                        }
                        Modifier
                            .semantics {
                                contentDescription = "${measure.index + 1}마디 $beatDesc, ${run.label ?: "코드 없음"}"
                                if (isRunActive) stateDescription = "현재 코드"
                            }
                            .clickable(onClickLabel = "이동", role = Role.Button) { onSeekToFrame(run.startFrame) }
                    } else {
                        Modifier
                    }

                    if (span == 1) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 32.dp)
                                .clip(MaterialTheme.shapes.extraSmall)
                                .background(
                                    if (isRunActive) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.surface.copy(alpha = 0.45f)
                                    },
                                )
                                .then(runTapModifier)
                                .padding(horizontal = if (denseMeasure) 1.dp else 2.dp, vertical = 4.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                autoSize = TextAutoSize.StepBased(
                                    minFontSize = if (measure.slots.size >= 4 || runs.size >= 4) 7.sp else 8.sp,
                                    maxFontSize = MaterialTheme.typography.labelMedium.fontSize,
                                    stepSize = 0.5.sp,
                                ),
                                color = if (isRunActive) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.clearAndSetSemantics {},
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .weight(span.toFloat())
                                .heightIn(min = 32.dp)
                                .clip(MaterialTheme.shapes.extraSmall)
                                .background(
                                    if (isRunActive) {
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                                    } else {
                                        MaterialTheme.colorScheme.surface.copy(alpha = 0.45f)
                                    },
                                )
                                .then(runTapModifier)
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                autoSize = TextAutoSize.StepBased(
                                    minFontSize = 8.sp,
                                    maxFontSize = MaterialTheme.typography.labelMedium.fontSize,
                                    stepSize = 0.5.sp,
                                ),
                                color = if (isRunActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.clearAndSetSemantics {},
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                for (offset in 0 until span) {
                                    val isBeatActive = startIdx + offset == activeSlotIndex
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(3.dp)
                                            .clip(MaterialTheme.shapes.extraSmall)
                                            .background(
                                                if (isBeatActive) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                                                },
                                            ),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

internal data class MeasureChordRun(
    val startIdx: Int,
    val span: Int,
    val startFrame: Long,
    val firstBeat: Int,
    val lastBeat: Int,
    val label: String?,
)

internal fun buildMeasureChordRuns(
    measure: ChordMeasure,
    semitones: Int,
    capo: Int,
    preferFlats: Boolean,
): List<MeasureChordRun> = buildList {
    var idx = 0
    while (idx < measure.slots.size) {
        val startIdx = idx
        val slot = measure.slots[startIdx]
        idx++
        while (idx < measure.slots.size && measure.slots[idx].continuation) {
            idx++
        }
        val symbol = ChordSymbol.fromBtcId(slot.chordId)
            ?.transpose(semitones)
            ?.capoShape(capo)
        add(
            MeasureChordRun(
                startIdx = startIdx,
                span = idx - startIdx,
                startFrame = slot.startFrame,
                firstBeat = slot.beatInBar + 1,
                lastBeat = measure.slots[idx - 1].beatInBar + 1,
                label = symbol?.format(preferFlats),
            ),
        )
    }
}
