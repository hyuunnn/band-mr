package com.bandmr.app.ui.tuner

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import com.bandmr.app.tuner.TunerTheory
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

internal data class TunerPalette(
    val inTune: Color,
    val flat: Color,
    val sharp: Color,
    val neutral: Color,
)

@Composable
internal fun rememberTunerPalette(): TunerPalette {
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val neutral = MaterialTheme.colorScheme.onSurfaceVariant
    return remember(isDark, neutral) {
        if (isDark) {
            TunerPalette(
                inTune = Color(0xFF4ADE80),
                flat = Color(0xFFFBBF24),
                sharp = Color(0xFFF87171),
                neutral = neutral,
            )
        } else {
            TunerPalette(
                inTune = Color(0xFF15803D),
                flat = Color(0xFFD97706),
                sharp = Color(0xFFDC2626),
                neutral = neutral,
            )
        }
    }
}

/**
 * 반원(-50¢ ~ +50¢) 정밀 아날로그 바늘 게이지와 대형 음이름·주파수 표시부.
 */
@Composable
internal fun TunerArcGauge(
    noteName: String?,
    octave: Int?,
    detectedHz: Double?,
    targetHz: Double?,
    cents: Float,
    active: Boolean,
    inTune: Boolean,
    inputLevelFlow: StateFlow<Float>,
    listening: Boolean,
    palette: TunerPalette,
    modifier: Modifier = Modifier,
) {
    val hasReading = detectedHz != null
    val clampedCents = if (hasReading) cents.coerceIn(-50f, 50f) else 0f
    val animatedCents by animateFloatAsState(
        targetValue = clampedCents,
        animationSpec = spring(
            dampingRatio = 0.78f,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "tunerNeedleCents",
    )

    val accentTarget = when {
        !hasReading -> palette.neutral
        inTune -> palette.inTune
        cents < 0f -> palette.flat
        else -> palette.sharp
    }
    val accentColor by animateColorAsState(
        targetValue = if (active || !hasReading) accentTarget else accentTarget.copy(alpha = 0.55f),
        label = "tunerAccentColor",
    )

    val trackColor = MaterialTheme.colorScheme.outlineVariant
    val tickColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.48f)
    val pivotColor = MaterialTheme.colorScheme.onSurface

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(216.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val center = Offset(w / 2f, h * 0.86f)
                val radius = minOf(w * 0.44f, center.y - 24.dp.toPx())
                val sweepTotal = 152f
                val startAngle = 270f - sweepTotal / 2f
                val topLeft = Offset(center.x - radius, center.y - radius)
                val arcSize = Size(radius * 2f, radius * 2f)

                // 배경 아크
                drawArc(
                    color = trackColor,
                    startAngle = startAngle,
                    sweepAngle = sweepTotal,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = 10.dp.toPx(), cap = StrokeCap.Round),
                )

                // 중앙 정음 구간(±IN_TUNE_CENTS) 강조 아크
                val inTuneSweep = (TunerTheory.IN_TUNE_CENTS / 50f) * sweepTotal
                drawArc(
                    color = palette.inTune.copy(alpha = if (inTune) 0.92f else 0.30f),
                    startAngle = 270f - inTuneSweep / 2f,
                    sweepAngle = inTuneSweep,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = 10.dp.toPx(), cap = StrokeCap.Round),
                )

                // 현재 오차 진행 아크
                if (hasReading && abs(animatedCents) > 0.5f) {
                    val needleSweep = (animatedCents / 50f) * (sweepTotal / 2f)
                    drawArc(
                        color = accentColor.copy(alpha = if (active) 0.85f else 0.42f),
                        startAngle = 270f,
                        sweepAngle = needleSweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = 10.dp.toPx(), cap = StrokeCap.Round),
                    )
                }

                // 눈금 (-50¢ .. +50¢, 5센트 간격)
                val outerTickR = radius + 12.dp.toPx()
                for (c in -50..50 step 5) {
                    val deg = 270.0 + (c / 50.0) * (sweepTotal / 2.0)
                    val rad = deg * PI / 180.0
                    val isCenter = c == 0
                    val isMajor = c % 10 == 0
                    val len = when {
                        isCenter -> 16.dp.toPx()
                        isMajor -> 11.dp.toPx()
                        else -> 6.dp.toPx()
                    }
                    val startR = outerTickR - len
                    val p0 = Offset(
                        center.x + (cos(rad) * startR).toFloat(),
                        center.y + (sin(rad) * startR).toFloat(),
                    )
                    val p1 = Offset(
                        center.x + (cos(rad) * outerTickR).toFloat(),
                        center.y + (sin(rad) * outerTickR).toFloat(),
                    )
                    drawLine(
                        color = if (isCenter) palette.inTune else tickColor,
                        start = p0,
                        end = p1,
                        strokeWidth = if (isCenter) 3.dp.toPx() else if (isMajor) 2.dp.toPx() else 1.2.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }

                // 상단 중앙 삼각형 기준 포인터
                val triTipY = center.y - outerTickR - 3.dp.toPx()
                val triH = 7.dp.toPx()
                val triHalfW = 5.5.dp.toPx()
                val pointer = Path().apply {
                    moveTo(center.x, triTipY)
                    lineTo(center.x - triHalfW, triTipY - triH)
                    lineTo(center.x + triHalfW, triTipY - triH)
                    close()
                }
                drawPath(pointer, color = if (inTune) palette.inTune else palette.neutral.copy(alpha = 0.65f))

                // 바늘 (신호가 있을 때만 선명하게, 대기 시 0¢ 위치에 흐리게)
                val needleDeg = 270.0 + (animatedCents / 50.0) * (sweepTotal / 2.0)
                val needleRad = needleDeg * PI / 180.0
                val needleInnerR = radius * 0.56f
                val needleOuterR = radius - 10.dp.toPx()
                val nStart = Offset(
                    center.x + (cos(needleRad) * needleInnerR).toFloat(),
                    center.y + (sin(needleRad) * needleInnerR).toFloat(),
                )
                val nEnd = Offset(
                    center.x + (cos(needleRad) * needleOuterR).toFloat(),
                    center.y + (sin(needleRad) * needleOuterR).toFloat(),
                )
                val needleColor = if (hasReading) accentColor else pivotColor.copy(alpha = 0.18f)
                drawLine(
                    color = needleColor,
                    start = nStart,
                    end = nEnd,
                    strokeWidth = 4.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                drawCircle(
                    color = needleColor,
                    radius = 5.dp.toPx(),
                    center = nEnd,
                )
            }

            // 게이지 좌/우 ♭ / ♯ 라벨
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "♭",
                    style = MaterialTheme.typography.titleLarge,
                    color = if (hasReading && cents < -TunerTheory.IN_TUNE_CENTS) palette.flat else palette.neutral.copy(alpha = 0.55f),
                )
                Text(
                    "♯",
                    style = MaterialTheme.typography.titleLarge,
                    color = if (hasReading && cents > TunerTheory.IN_TUNE_CENTS) palette.sharp else palette.neutral.copy(alpha = 0.55f),
                )
            }

            // 중앙 대형 음이름 + 옥타브
            NoteNameText(
                noteName = noteName ?: "—",
                style = MaterialTheme.typography.displaySmall.copy(fontSize = 62.sp),
                fontWeight = FontWeight.Bold,
                accidentalScale = 0.56f,
                color = if (noteName != null) {
                    if (hasReading) accentColor else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f)
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                },
                octave = octave,
                octaveSize = 24.sp,
                octaveColor = if (hasReading) accentColor.copy(alpha = 0.85f) else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 14.dp),
            )
        }

        // 센트 & 주파수 정밀 수치
        val roundedCents = cents.roundToInt()
        val centsText = when {
            !hasReading -> "0¢"
            roundedCents > 0 -> "+${roundedCents}¢"
            else -> "${roundedCents}¢"
        }
        val detectedText = detectedHz?.let { String.format(Locale.US, "%.1f Hz", it) } ?: "— Hz"
        val targetText = targetHz?.let { String.format(Locale.US, "목표 %.1f Hz", it) } ?: "자동 감지"

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MetricCell(
                label = "센트",
                value = centsText,
                valueColor = if (hasReading) accentColor else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            MetricCell(
                label = "감지",
                value = detectedText,
                valueColor = MaterialTheme.colorScheme.onSurface,
            )
            MetricCell(
                label = "기준",
                value = targetText,
                valueColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // 얇은 마이크 입력 레벨 바
        InputLevelBar(
            inputLevelFlow = inputLevelFlow,
            listening = listening,
            accent = if (inTune) palette.inTune else MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
        )
    }
}

@Composable
internal fun NoteNameText(
    noteName: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    fontWeight: FontWeight? = style.fontWeight,
    accidentalScale: Float = 0.68f,
    octave: Int? = null,
    octaveSize: TextUnit = TextUnit.Unspecified,
    octaveColor: Color = color,
) {
    val accidental = noteName.lastOrNull()?.takeIf { it == '♯' || it == '♭' }
    val base = if (accidental != null) noteName.dropLast(1) else noteName
    val baseSize = if (style.fontSize.isSpecified) style.fontSize else 16.sp
    val tightStyle = style.copy(
        fontSize = baseSize,
        lineHeight = TextUnit.Unspecified,
        fontWeight = fontWeight,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
    )
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = base,
            style = tightStyle,
            color = color,
            maxLines = 1,
            softWrap = false,
            modifier = if (octave != null) Modifier.alignByBaseline() else Modifier,
        )
        if (accidental != null) {
            Text(
                text = accidental.toString(),
                style = tightStyle.copy(
                    fontSize = baseSize * accidentalScale,
                    lineHeight = TextUnit.Unspecified,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = color,
                maxLines = 1,
                softWrap = false,
            )
        }
        if (octave != null) {
            Text(
                text = octave.toString(),
                style = tightStyle.copy(
                    fontSize = if (octaveSize.isSpecified) octaveSize else baseSize * 0.4f,
                    lineHeight = TextUnit.Unspecified,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = octaveColor,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier
                    .padding(start = 2.dp)
                    .alignByBaseline(),
            )
        }
    }
}

@Composable
private fun MetricCell(label: String, value: String, valueColor: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
            color = valueColor,
        )
    }
}

@Composable
private fun InputLevelBar(
    inputLevelFlow: StateFlow<Float>,
    listening: Boolean,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val rawLevel by inputLevelFlow.collectAsState()
    val animatedLevel by animateFloatAsState(
        targetValue = if (listening) rawLevel.coerceIn(0f, 1f) else 0f,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "tunerInputLevel",
    )
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
    Canvas(modifier = modifier.height(5.dp)) {
        val radius = CornerRadius(size.height / 2f, size.height / 2f)
        drawRoundRect(color = trackColor, cornerRadius = radius)
        if (animatedLevel > 0.01f) {
            drawRoundRect(
                color = accent.copy(alpha = 0.72f),
                size = Size(size.width * animatedLevel, size.height),
                cornerRadius = radius,
            )
        }
    }
}
