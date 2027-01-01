package com.bandmr.app.ui.chords

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bandmr.app.chords.GuitarVoicing

private const val NUM_STRINGS = 6
private const val VISIBLE_FRETS = 7
private val STRING_LABELS = arrayOf("e", "B", "G", "D", "A", "E") // 상단 1현(고음 e) → 하단 6현(저음 E)
private val SINGLE_INLAY_FRETS = setOf(3, 5, 7, 9, 15, 17, 19, 21)
private val DOUBLE_INLAY_FRETS = setOf(12, 24)

/**
 * 가로 기타 지판(Fretboard) 스튜디오 패널.
 *
 * 실제 기타 넥(가로 7프렛 창) 위에 손가락 운지, 바레, 개방/뮤트 현과 카포 클램프를 직접 시각화한다.
 * 패널을 탭하면 대체 보이싱으로 순환 전환한다.
 */
@Composable
internal fun HorizontalFretboardCard(
    chordName: String,
    keyLabel: String?,
    soundingChordName: String?,
    nextChordName: String?,
    beatsUntilNext: Int?,
    beatInBar: Int,
    beatsInBar: Int,
    slotProgress: () -> Float,
    capo: Int,
    voicing: GuitarVoicing?,
    voicingIndex: Int,
    voicingCount: Int,
    onCycleVoicing: () -> Unit,
    recommendedCapoChip: (@Composable () -> Unit)? = null,
    fretboardHeight: Dp = 160.dp,
    compact: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val textColor = MaterialTheme.colorScheme.onSurface
    val mutedColor = MaterialTheme.colorScheme.onSurfaceVariant
    val primaryColor = MaterialTheme.colorScheme.primary
    val onPrimaryColor = MaterialTheme.colorScheme.onPrimary
    val lineColor = MaterialTheme.colorScheme.outlineVariant
    val boardBg = MaterialTheme.colorScheme.surfaceContainerLow
    val textMeasurer = rememberTextMeasurer(cacheSize = 64)

    val hasRecommendedCapo = recommendedCapoChip != null
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = 14.dp,
                    end = 14.dp,
                    top = if (hasRecommendedCapo) 0.dp else 10.dp,
                    bottom = 10.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(if (hasRecommendedCapo) 0.dp else 5.dp),
        ) {
            // 상단 메타: 곡 키(좌) + 실음 코드·추천 카포 칩(우, '다음 ~박' 바로 위).
            // 현재 카포 값은 하단 스테퍼와 지판의 CAPO 표시로 충분하므로 여기서 반복하지 않는다.
            val soundingLabel = soundingChordLabel(capo, soundingChordName)
            if (keyLabel != null || soundingLabel != null || recommendedCapoChip != null) {
                val hasRightMeta = soundingLabel != null || recommendedCapoChip != null
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = if (keyLabel != null) Arrangement.SpaceBetween else Arrangement.End,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    if (keyLabel != null) {
                        Text(
                            text = "키 $keyLabel",
                            style = MaterialTheme.typography.labelMedium,
                            color = primaryColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = if (hasRightMeta) Modifier.padding(end = 6.dp) else Modifier,
                        )
                    }
                    if (hasRightMeta) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (soundingLabel != null) {
                                Text(
                                    text = soundingLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = mutedColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                            }
                            recommendedCapoChip?.invoke()
                        }
                    }
                }
            }

            // 박마다 바뀌는 남은 박 수 카운트다운은 시맨틱 설명에서 빼 TalkBack이 매 박마다 노드를 재독하지 않게 한다.
            val fretboardDescription = buildString {
                append(
                    when {
                        voicing == null -> "코드 없음"
                        voicingCount > 1 -> "$chordName 가로 기타 지판, 보이싱 ${voicingIndex + 1} / $voicingCount, 탭하여 대체 보이싱 전환"
                        else -> "$chordName 가로 기타 지판"
                    },
                )
                if (nextChordName != null) {
                    append(", 다음 $nextChordName")
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (voicingCount > 1) {
                            Modifier.clickable(role = Role.Button, onClick = onCycleVoicing)
                        } else {
                            Modifier
                        },
                    )
                    .clearAndSetSemantics { contentDescription = fretboardDescription },
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // 현재 코드(대형) + 다음 코드 예고 칩 (좁은 폭·큰 글씨에서는 자연스럽게 다음 줄로 래핑)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = chordName,
                        style = MaterialTheme.typography.headlineMedium.copy(
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = if (compact) 23.sp else 28.sp,
                            lineHeight = if (compact) 27.sp else 32.sp,
                        ),
                        color = textColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = if (nextChordName != null) Modifier.padding(end = 8.dp) else Modifier,
                    )

                    if (nextChordName != null) {
                        val urgent = beatsUntilNext != null && beatsUntilNext <= 2
                        Surface(
                            shape = MaterialTheme.shapes.extraSmall,
                            color = if (urgent) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Text(
                                text = if (beatsUntilNext != null) "다음 $nextChordName · ${beatsUntilNext}박"
                                else "다음 $nextChordName",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = if (urgent) MaterialTheme.colorScheme.onPrimaryContainer else mutedColor,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                // 중앙: 가로 6현 기타 지판 Canvas
                if (voicing == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(fretboardHeight)
                            .clip(MaterialTheme.shapes.small)
                            .background(boardBg),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "코드 없음 (N.C.)",
                            style = MaterialTheme.typography.bodyMedium,
                            color = mutedColor,
                        )
                    }
                } else {
                    val startFret = computeStartFret(voicing, capo)
                    val showCapoInWindow = capo > 0 && (capo - startFret) in 1..VISIBLE_FRETS
                    Canvas(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(fretboardHeight),
                    ) {
                        // 큰 시스템 글꼴 배율(1.5x~2.0x)에서도 지판 넥과 운지 점이 겹치지 않도록 물리 크기를 제한한다.
                        val stringLabelStyle = TextStyle(
                            color = mutedColor,
                            fontSize = minOf(10.5.sp.toPx(), 13.dp.toPx()).toSp(),
                            fontWeight = FontWeight.SemiBold,
                        )
                        val fretLabelStyle = TextStyle(
                            color = mutedColor,
                            fontSize = minOf(10.5.sp.toPx(), 13.dp.toPx()).toSp(),
                            fontWeight = FontWeight.Medium,
                        )
                        val capoLabelStyle = TextStyle(
                            color = primaryColor,
                            fontSize = minOf(9.sp.toPx(), 11.dp.toPx()).toSp(),
                            fontWeight = FontWeight.Bold,
                        )
                        val stringLabels = STRING_LABELS.map { textMeasurer.measure(it, style = stringLabelStyle) }
                        val maxStringLabelW = stringLabels.maxOf { it.size.width }.toFloat()
                        val maxStringLabelH = stringLabels.maxOf { it.size.height }.toFloat()
                        val fretSampleH = textMeasurer.measure("12", style = fretLabelStyle).size.height.toFloat()
                        val capoLabel = if (showCapoInWindow) {
                            textMeasurer.measure("CAPO $capo", style = capoLabelStyle)
                        } else {
                            null
                        }

                        val markerR = 4.dp.toPx()
                        val markerGap = 4.dp.toPx()
                        val capoOverhang = 4.dp.toPx()
                        val capoLabelTop = 0f
                        val capoLabelBottom = capoLabel?.let { capoLabelTop + it.size.height } ?: 0f
                        val fretLabelGap = 10.5.dp.toPx()
                        val leftPad = maxOf(
                            29.dp.toPx(),
                            3.dp.toPx() + maxStringLabelW + markerGap + (markerR + 1.5.dp.toPx()) * 2f + 4.dp.toPx(),
                        )
                        val rightPad = 6.dp.toPx()
                        val topPad = if (capoLabel != null) {
                            maxOf(22.dp.toPx(), capoLabelBottom + 10.dp.toPx())
                        } else {
                            maxOf(10.dp.toPx(), maxStringLabelH / 2f + 1.dp.toPx())
                        }
                        val bottomPad = maxOf(22.dp.toPx(), fretSampleH + fretLabelGap + 1.dp.toPx())

                        val neckW = (size.width - leftPad - rightPad).coerceAtLeast(1f)
                        val neckH = (size.height - topPad - bottomPad).coerceAtLeast(1f)
                        val fretStep = neckW / VISIBLE_FRETS
                        val stringStep = neckH / (NUM_STRINGS - 1)

                        // 지판 바탕
                        drawRoundRect(
                            color = boardBg,
                            topLeft = Offset(leftPad, topPad),
                            size = Size(neckW, neckH),
                            cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
                        )

                        // 포지션 인레이 도트 (3, 5, 7, 9, 12, 15, 17, 19, 21, 24프렛)
                        for (i in 1..VISIBLE_FRETS) {
                            val absFret = startFret + i
                            val cx = leftPad + (i - 0.5f) * fretStep
                            if (absFret in DOUBLE_INLAY_FRETS) {
                                drawCircle(
                                    color = lineColor.copy(alpha = 0.6f),
                                    radius = 3.6.dp.toPx(),
                                    center = Offset(cx, topPad + neckH * 0.30f),
                                )
                                drawCircle(
                                    color = lineColor.copy(alpha = 0.6f),
                                    radius = 3.6.dp.toPx(),
                                    center = Offset(cx, topPad + neckH * 0.70f),
                                )
                            } else if (absFret in SINGLE_INLAY_FRETS) {
                                drawCircle(
                                    color = lineColor.copy(alpha = 0.55f),
                                    radius = 3.8.dp.toPx(),
                                    center = Offset(cx, topPad + neckH * 0.5f),
                                )
                            }
                        }

                        // 세로 프렛 선 및 하단 프렛 번호
                        for (i in 0..VISIBLE_FRETS) {
                            val x = leftPad + i * fretStep
                            val absFret = startFret + i
                            val isNut = absFret == 0
                            drawLine(
                                color = if (isNut) textColor else lineColor,
                                start = Offset(x, topPad),
                                end = Offset(x, topPad + neckH),
                                strokeWidth = if (isNut) 3.4.dp.toPx() else 1.1.dp.toPx(),
                            )
                            if (i > 0) {
                                val label = textMeasurer.measure(absFret.toString(), style = fretLabelStyle)
                                drawText(
                                    textLayoutResult = label,
                                    topLeft = Offset(
                                        x = x - fretStep * 0.5f - label.size.width / 2f,
                                        y = topPad + neckH + fretLabelGap,
                                    ),
                                )
                            }
                        }

                        // 카포 클램프 바 (카포 프렛이 현재 창에 보일 때)
                        if (capoLabel != null) {
                            val relCapo = capo - startFret
                            val cx = leftPad + (relCapo - 0.5f) * fretStep
                            val barW = 9.dp.toPx()
                            drawRoundRect(
                                color = primaryColor.copy(alpha = 0.28f),
                                topLeft = Offset(cx - barW / 2f, topPad - capoOverhang),
                                size = Size(barW, neckH + capoOverhang * 2f),
                                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                            )
                            drawText(
                                textLayoutResult = capoLabel,
                                topLeft = Offset(
                                    x = (cx - capoLabel.size.width / 2f).coerceIn(
                                        leftPad,
                                        (size.width - capoLabel.size.width).coerceAtLeast(leftPad),
                                    ),
                                    y = capoLabelTop,
                                ),
                            )
                        }

                        // 가로 6현 및 왼쪽 줄 이름 (상단 1현 e → 하단 6현 E)
                        for (vis in 0 until NUM_STRINGS) {
                            val y = topPad + vis * stringStep
                            val thickness = (0.9f + vis * 0.24f).dp.toPx()
                            drawLine(
                                color = mutedColor.copy(alpha = 0.65f),
                                start = Offset(leftPad, y),
                                end = Offset(leftPad + neckW, y),
                                strokeWidth = thickness,
                            )
                            val sLabel = stringLabels[vis]
                            drawText(
                                textLayoutResult = sLabel,
                                topLeft = Offset(
                                    x = 3.dp.toPx(),
                                    y = y - sLabel.size.height / 2f,
                                ),
                            )
                        }

                        // 인접 현·카포 라벨·상단 경계·하단 프렛 번호와 겹치지 않도록 점 반지름을 동적으로 제한한다.
                        val topDotLimit = if (capoLabel != null) {
                            topPad - capoLabelBottom - 1.5.dp.toPx()
                        } else {
                            topPad - 0.5.dp.toPx()
                        }
                        val maxDotR = minOf(
                            fretStep * 0.34f,
                            stringStep * 0.44f,
                            topDotLimit,
                            fretLabelGap - 1.5.dp.toPx(),
                            8.5.dp.toPx(),
                        )
                        val hardMaxDotR = minOf(fretStep * 0.34f, stringStep * 0.44f)
                            .coerceAtLeast(2.dp.toPx())
                        val dotRadius = minOf(maxDotR.coerceAtLeast(4.5.dp.toPx()), hardMaxDotR)

                        // 바레 바 (세로 pill — 가로 지판이므로 프렛에 맞춰 세로로 연결)
                        val barreAbs = voicing.barreFret?.let { it + capo }
                        if (barreAbs != null) {
                            val rel = barreAbs - startFret
                            if (rel in 1..VISIBLE_FRETS) {
                                val cx = leftPad + (rel - 0.5f) * fretStep
                                val topVis = 5 - voicing.barreToString.coerceIn(0, 5)
                                val botVis = 5 - voicing.barreFromString.coerceIn(0, 5)
                                val y0 = topPad + minOf(topVis, botVis) * stringStep
                                val y1 = topPad + maxOf(topVis, botVis) * stringStep
                                drawRoundRect(
                                    color = primaryColor,
                                    topLeft = Offset(cx - dotRadius * 0.85f, y0 - dotRadius),
                                    size = Size(dotRadius * 1.7f, (y1 - y0) + dotRadius * 2f),
                                    cornerRadius = CornerRadius(dotRadius, dotRadius),
                                )
                            }
                        }

                        // 각 현의 X(뮤트) / O(개방·카포 개방) / 손가락 점(1..4)
                        val markerX = leftPad - (markerR + 4.dp.toPx())
                        for (sIdx in 0 until NUM_STRINGS) {
                            val vis = 5 - sIdx // sIdx 0(6현 E) -> 하단 vis 5, sIdx 5(1현 e) -> 상단 vis 0
                            val y = topPad + vis * stringStep
                            val fret = voicing.frets[sIdx]
                            when {
                                fret < 0 -> {
                                    drawLine(
                                        color = mutedColor,
                                        start = Offset(markerX - markerR, y - markerR),
                                        end = Offset(markerX + markerR, y + markerR),
                                        strokeWidth = 1.4.dp.toPx(),
                                        cap = StrokeCap.Round,
                                    )
                                    drawLine(
                                        color = mutedColor,
                                        start = Offset(markerX + markerR, y - markerR),
                                        end = Offset(markerX - markerR, y + markerR),
                                        strokeWidth = 1.4.dp.toPx(),
                                        cap = StrokeCap.Round,
                                    )
                                }
                                fret == 0 -> {
                                    val ox = if (showCapoInWindow) {
                                        leftPad + (capo - startFret - 0.5f) * fretStep
                                    } else {
                                        markerX
                                    }
                                    drawCircle(
                                        color = if (capo > 0) primaryColor else textColor,
                                        radius = markerR + 0.6.dp.toPx(),
                                        center = Offset(ox, y),
                                        style = Stroke(width = 1.6.dp.toPx()),
                                    )
                                }
                                else -> {
                                    val absFret = fret + capo
                                    val rel = absFret - startFret
                                    if (rel in 1..VISIBLE_FRETS) {
                                        val cx = leftPad + (rel - 0.5f) * fretStep
                                        val coveredByBarre = barreAbs != null &&
                                            absFret == barreAbs &&
                                            sIdx in voicing.barreFromString..voicing.barreToString
                                        if (!coveredByBarre) {
                                            drawCircle(
                                                color = primaryColor,
                                                radius = dotRadius,
                                                center = Offset(cx, y),
                                            )
                                        }
                                        val finger = voicing.fingers[sIdx]
                                        if (finger in 1..4 && (!coveredByBarre || sIdx == voicing.barreFromString)) {
                                            val fText = textMeasurer.measure(
                                                finger.toString(),
                                                style = TextStyle(
                                                    color = onPrimaryColor,
                                                    fontSize = minOf(10.sp.toPx(), dotRadius * 1.35f).toSp(),
                                                    fontWeight = FontWeight.Bold,
                                                ),
                                            )
                                            drawText(
                                                textLayoutResult = fText,
                                                topLeft = Offset(
                                                    x = cx - fText.size.width / 2f,
                                                    y = y - fText.size.height / 2f,
                                                ),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 하단: 보이싱 전환 힌트 + 마디 박자 LED + 현재 박 진행바
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = if (voicingCount > 1) "지판 탭 · 보이싱 ${voicingIndex + 1}/$voicingCount" else "기타 운지",
                        style = MaterialTheme.typography.labelSmall,
                        color = mutedColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    val count = beatsInBar.coerceIn(1, 12)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (count > 8) 3.dp else 5.dp),
                    ) {
                        for (b in 0 until count) {
                            val active = b == beatInBar
                            Box(
                                modifier = Modifier
                                    .size(if (active) 8.dp else 6.dp)
                                    .clip(CircleShape)
                                    .background(if (active) primaryColor else lineColor),
                            )
                        }
                    }
                }
            }

            // 60fps 박 진행바는 클릭 지판 시맨틱 바깥에 두어 TalkBack 노드를 매 프레임 무효화하지 않는다.
            LinearProgressIndicator(
                progress = slotProgress,
                modifier = Modifier
                    .padding(top = if (hasRecommendedCapo) 5.dp else 0.dp)
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(CircleShape)
                    .clearAndSetSemantics {},
            )
        }
    }
}

/**
 * 카포 적용 중 모양 코드와 구분되는 실음 코드 표기.
 * 카포 0이면 모양 코드가 곧 실음 코드이므로 표기하지 않고, 카포 값 자체도 하단·지판에 이미 보이므로 반복하지 않는다.
 */
internal fun soundingChordLabel(capo: Int, soundingChordName: String?): String? =
    if (capo > 0 && soundingChordName != null) "실음 $soundingChordName" else null

/**
 * 카포가 걸려 있으면 카포 프렛부터(카포 앞 불필요한 프렛 제외) [VISIBLE_FRETS] 창에 일관되게 표시하고,
 * 하이 포지션 운지가 창을 넘을 때만 손가락 운지가 잘리지 않도록 시작 프렛을 올린다.
 */
internal fun computeStartFret(voicing: GuitarVoicing, capo: Int): Int {
    val absFrets = voicing.frets.filter { it > 0 }.map { it + capo }
    val minPos = absFrets.minOrNull() ?: (capo + 1)
    val maxPos = absFrets.maxOrNull() ?: (capo + 1)
    if (capo <= 0) {
        return if (maxPos <= VISIBLE_FRETS) 0 else (minPos - 1).coerceAtLeast(0)
    }
    val capoStart = capo - 1
    return if (maxPos <= capoStart + VISIBLE_FRETS) {
        capoStart
    } else {
        (minPos - 1).coerceAtLeast(capoStart)
    }
}
