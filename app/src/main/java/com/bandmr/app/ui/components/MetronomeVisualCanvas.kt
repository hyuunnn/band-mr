package com.bandmr.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.bandmr.app.audio.BeatGrid
import com.bandmr.app.audio.MetronomeVisual
import com.bandmr.app.data.MetronomeStyle
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * [MetronomeStyle]에 따라 메트로놈 비주얼을 그린다. [visual]이 null을 주면 정지 상태를 표시한다.
 * [visual]은 그리기 단계에서 읽어, 프레임마다 바뀌어도 다시 그리기만 한다.
 */
@Composable
internal fun MetronomeVisualCanvas(
    style: MetronomeStyle,
    visual: () -> MetronomeVisual?,
    modifier: Modifier = Modifier,
) {
    val accent = MaterialTheme.colorScheme.primary
    val guide = MaterialTheme.colorScheme.outlineVariant
    val muted = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f)
    val glow = MaterialTheme.colorScheme.primaryContainer
    Canvas(modifier) {
        val current = visual()
        when (style) {
            MetronomeStyle.PENDULUM -> drawPendulum(current, accent, guide, glow)
            MetronomeStyle.TIMELINE -> drawTimelineBar(current, accent, guide, muted, glow)
            MetronomeStyle.LAMP -> drawBeatLamp(current, accent, guide, muted, glow)
            MetronomeStyle.BOUNCE -> drawBounceBall(current, accent, guide, muted, glow)
            MetronomeStyle.RHYTHM_SCROLL -> drawRhythmScroll(current, accent, guide, muted, glow)
            MetronomeStyle.CIRCULAR_DIAL -> drawCircularDial(current, accent, guide, muted, glow)
        }
    }
}

private fun DrawScope.heightScale(): Float = (size.height / 94.dp.toPx()).coerceIn(0.55f, 1.2f)

private fun strikeImpact(progress: Float): Float {
    val decay = (1f - progress * 3.5f).coerceIn(0f, 1f)
    return decay * decay
}

private fun DrawScope.drawPendulum(
    visual: MetronomeVisual?,
    accent: Color,
    guide: Color,
    glow: Color,
) {
    val scale = heightScale()
    val pivot = Offset(center.x, 11.dp.toPx() * scale)
    val arm = (size.height - 30.dp.toPx() * scale).coerceAtLeast(12.dp.toPx())
    val swing = visual?.let { (if (it.oddBeat) 1f else -1f) * cos(PI * it.beatProgress).toFloat() } ?: 0f
    val phase = swing * 0.88f
    val bob = pivot + Offset(arm * sin(phase), arm * cos(phase))
    for (mark in -2..2) {
        val angle = mark * 0.44f
        val dot = pivot + Offset(arm * sin(angle), arm * cos(angle))
        drawCircle(guide, 3.dp.toPx() * scale, dot)
    }
    drawLine(guide, pivot, bob, 3.dp.toPx() * scale, StrokeCap.Round)
    drawCircle(accent, 4.dp.toPx() * scale, pivot)
    drawCircle(glow, 13.dp.toPx() * scale, bob)
    drawCircle(accent, 9.dp.toPx() * scale, bob, style = Stroke(3.dp.toPx() * scale))
}

private fun DrawScope.drawTimelineBar(
    visual: MetronomeVisual?,
    accent: Color,
    guide: Color,
    muted: Color,
    glow: Color,
) {
    val scale = heightScale()
    val beats = visual?.barBeats ?: BeatGrid.BAR_BEATS
    val padX = 14.dp.toPx()
    val left = padX
    val right = (size.width - padX).coerceAtLeast(left + 1f)
    val trackW = right - left
    val segW = trackW / beats
    val dotsY = size.height * 0.30f
    val trackY = size.height * 0.72f
    val tickHalf = 9.dp.toPx() * scale
    val activeBeat = visual?.beatInBar ?: -1
    val progress = visual?.beatProgress ?: 0f
    val impact = if (visual != null) strikeImpact(progress) else 0f

    // 위쪽 박마다의 원형 인디케이터 (각 구간의 중앙). 박이 많은 마디는 겹치지 않게 줄인다.
    val dotScale = scale * (segW / 36.dp.toPx()).coerceAtMost(1f)
    val baseRadius = 10.dp.toPx() * dotScale
    val activeRadius = (13.5f + 2.5f * impact).dp.toPx() * dotScale
    for (i in 0 until beats) {
        val cx = left + (i + 0.5f) * segW
        val isCurrent = i == activeBeat
        if (isCurrent) {
            if (impact > 0.02f) {
                drawCircle(glow.copy(alpha = 0.7f * impact), activeRadius + 6.dp.toPx() * dotScale, Offset(cx, dotsY))
            }
            drawCircle(accent, activeRadius, Offset(cx, dotsY))
        } else {
            drawCircle(muted, baseRadius, Offset(cx, dotsY))
        }
    }

    // 아래쪽 4등분 타임라인 트랙 + 5개 눈금
    drawLine(guide, Offset(left, trackY), Offset(right, trackY), 2.dp.toPx() * scale, StrokeCap.Round)
    for (i in 0..beats) {
        val tx = left + i * segW
        val tickHit = visual != null && i == activeBeat && impact > 0.05f
        val color = if (tickHit) accent else muted
        val strokeW = (if (tickHit) 2.5f else 1.8f).dp.toPx() * scale
        drawLine(color, Offset(tx, trackY - tickHalf), Offset(tx, trackY + tickHalf), strokeW, StrokeCap.Round)
    }

    // 왼쪽→오른쪽 이동 타격 커서
    val cursorFraction = if (visual == null) 0f else ((activeBeat + progress) / beats).coerceIn(0f, 1f)
    val cursorX = left + cursorFraction * trackW
    val cursorHalf = 13.dp.toPx() * scale
    val cursorColor = if (visual != null) accent else muted
    drawLine(
        cursorColor,
        Offset(cursorX, trackY - cursorHalf),
        Offset(cursorX, trackY + cursorHalf),
        3.dp.toPx() * scale,
        StrokeCap.Round,
    )
    drawCircle(cursorColor, 4.5.dp.toPx() * scale, Offset(cursorX, trackY))
}

private fun DrawScope.drawBeatLamp(
    visual: MetronomeVisual?,
    accent: Color,
    guide: Color,
    muted: Color,
    glow: Color,
) {
    val scale = heightScale()
    val beats = visual?.barBeats ?: BeatGrid.BAR_BEATS
    val padX = 28.dp.toPx()
    val span = (size.width - padX * 2).coerceAtLeast(1f)
    val cy = size.height * 0.50f
    val activeBeat = visual?.beatInBar ?: -1
    val progress = visual?.beatProgress ?: 0f
    val impact = if (visual != null) strikeImpact(progress) else 0f
    val baseRadius = min(14.dp.toPx() * scale, span / (beats * 2.8f))

    for (i in 0 until beats) {
        val cx = padX + span * (i + 0.5f) / beats
        val centerPt = Offset(cx, cy)
        val isCurrent = i == activeBeat
        val isFirst = i == 0
        if (isCurrent) {
            val rippleR = baseRadius + (14.dp.toPx() * scale) * progress
            val rippleAlpha = (1f - progress).coerceIn(0f, 1f) * 0.55f
            drawCircle(accent.copy(alpha = rippleAlpha), rippleR, centerPt, style = Stroke(2.dp.toPx() * scale))
            drawCircle(glow.copy(alpha = 0.55f + 0.35f * impact), baseRadius + 5.dp.toPx() * scale, centerPt)
            drawCircle(accent, baseRadius * (1.08f + 0.16f * impact), centerPt)
        } else {
            drawCircle(muted.copy(alpha = if (isFirst) 0.5f else 0.32f), baseRadius, centerPt)
            drawCircle(
                guide,
                baseRadius,
                centerPt,
                style = Stroke((if (isFirst) 2.2f else 1.4f).dp.toPx() * scale),
            )
        }
    }
}

private fun DrawScope.drawBounceBall(
    visual: MetronomeVisual?,
    accent: Color,
    guide: Color,
    muted: Color,
    glow: Color,
) {
    val scale = heightScale()
    val beats = visual?.barBeats ?: BeatGrid.BAR_BEATS
    val padX = 28.dp.toPx()
    val left = padX
    val right = (size.width - padX).coerceAtLeast(left + 1f)
    val step = (right - left) / (beats - 1)
    val groundY = size.height * 0.78f
    val bounceH = size.height * 0.52f
    val ballR = 8.5.dp.toPx() * scale

    // 바닥 기준선
    drawLine(guide, Offset(left - 10.dp.toPx(), groundY), Offset(right + 10.dp.toPx(), groundY), 2.dp.toPx() * scale, StrokeCap.Round)

    // 가이드 포물선 점선 (1→2→3→4)
    val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx() * scale, 5.dp.toPx() * scale))
    for (i in 0 until beats - 1) {
        val x0 = left + i * step
        val x1 = left + (i + 1) * step
        val path = Path().apply {
            moveTo(x0, groundY)
            quadraticTo((x0 + x1) / 2f, groundY - bounceH * 2f, x1, groundY)
        }
        drawPath(path, guide.copy(alpha = 0.65f), style = Stroke(1.5.dp.toPx() * scale, pathEffect = dash))
    }

    val activeBeat = visual?.beatInBar ?: 0
    val progress = visual?.beatProgress ?: 0f
    val impact = if (visual != null) strikeImpact(progress) else 0f

    // 4개 착지 지점 마커
    for (i in 0 until beats) {
        val mx = left + i * step
        val hit = visual != null && i == activeBeat && impact > 0.02f
        if (hit) {
            drawCircle(
                accent.copy(alpha = 0.5f * impact),
                (5.dp.toPx() + 10.dp.toPx() * (1f - impact)) * scale,
                Offset(mx, groundY),
                style = Stroke(2.dp.toPx() * scale),
            )
        }
        drawCircle(if (hit) accent else muted, (if (i == 0) 4.5f else 3.5f).dp.toPx() * scale, Offset(mx, groundY))
    }

    // 바운스 공 위치: 현재 박(activeBeat)에서 다음 박으로 포물선 이동 (4박→1박은 더 높게 복귀)
    val startX = left + activeBeat * step
    val nextBeat = (activeBeat + 1) % beats
    val endX = left + nextBeat * step
    val isWrap = activeBeat == beats - 1
    val ballX = if (visual == null) left else startX + (endX - startX) * progress
    val arc = if (visual == null) 0f else 4f * progress * (1f - progress)
    val heightScale = if (isWrap) 1.12f else 1f
    val ballY = groundY - ballR - arc * (bounceH - ballR) * heightScale
    val ballCenter = Offset(ballX, ballY)

    drawCircle(glow, ballR + 4.dp.toPx() * scale, ballCenter)
    drawCircle(if (visual != null) accent else muted, ballR, ballCenter)
}

private fun DrawScope.drawRhythmScroll(
    visual: MetronomeVisual?,
    accent: Color,
    guide: Color,
    muted: Color,
    glow: Color,
) {
    val unit = min(size.height / 94f, size.width / 180f)
    if (unit <= 0f) return
    val laneStart = 12f * unit
    val laneEnd = size.width - laneStart
    val hitX = size.width * 0.20f
    val hit = Offset(hitX, center.y)
    val laneHalfHeight = 15f * unit
    val currentBeat = visual?.beatInBar ?: 0
    val progress = visual?.beatProgress ?: 0f
    val scrollBeats = visual?.scrollBeats
    val strikeProgress = if (scrollBeats == null) {
        visual?.beatProgress ?: 1f
    } else {
        scrollBeats.lastOrNull { it.distance <= 0f }?.let { -it.distance } ?: 1f
    }
    val impact = strikeImpact(strikeProgress)
    val visibleBeats = BeatGrid.SCROLL_BEATS_AHEAD
    val beatSpacing = (laneEnd - hitX - 8f * unit) / visibleBeats

    val laneTopLeft = Offset(laneStart, center.y - laneHalfHeight)
    val laneSize = Size(laneEnd - laneStart, laneHalfHeight * 2f)
    val laneCorners = CornerRadius(9f * unit)
    drawRoundRect(guide.copy(alpha = 0.22f), laneTopLeft, laneSize, laneCorners)
    drawRoundRect(guide, laneTopLeft, laneSize, laneCorners, style = Stroke(unit))
    drawLine(guide, Offset(laneStart, center.y), Offset(laneEnd, center.y), unit)

    if (impact > 0f) {
        drawCircle(glow.copy(alpha = impact), (13f + 11f * strikeProgress) * unit, hit)
        drawCircle(accent.copy(alpha = impact), (10f + 11f * strikeProgress) * unit, hit, style = Stroke(2f * unit))
    }

    val color = if (visual == null) muted else accent
    for (index in 0 until (scrollBeats?.size ?: BeatGrid.BAR_BEATS + 1)) {
        // 수동 BPM과 카운트인에서는 박 경계에서 다음 노트가 현재 노트로 이어진다.
        val beat = scrollBeats?.get(index)
        val distance = beat?.distance ?: index - progress
        val enter = ((visibleBeats - distance) / 0.5f).coerceIn(0f, 1f)
        val exit = (1f + distance / BeatGrid.SCROLL_BEATS_BEHIND).coerceIn(0f, 1f)
        val opacity = enter * exit
        if (opacity <= 0f) continue
        val firstBeat = beat?.firstInBar ?: ((currentBeat + index) % (visual?.barBeats ?: BeatGrid.BAR_BEATS) == 0)
        val note = Offset(hitX + distance * beatSpacing, center.y)
        val radius = (if (firstBeat) 8.5f else 6f) * unit
        if (firstBeat) {
            drawCircle(color.copy(alpha = color.alpha * opacity), radius, note)
        } else {
            drawCircle(color.copy(alpha = color.alpha * opacity * 0.22f), radius, note)
            drawCircle(color.copy(alpha = color.alpha * opacity), radius, note, style = Stroke(1.5f * unit))
        }
    }

    val gateHalfHeight = 24f * unit
    val gateTop = Offset(hitX, hit.y - gateHalfHeight)
    val gateBottom = Offset(hitX, hit.y + gateHalfHeight)
    drawLine(accent.copy(alpha = 0.65f + 0.35f * impact), gateTop, gateBottom, (2f + 2f * impact) * unit, StrokeCap.Round)
}

private fun DrawScope.drawCircularDial(
    visual: MetronomeVisual?,
    accent: Color,
    guide: Color,
    muted: Color,
    glow: Color,
) {
    val unit = size.minDimension / 94f
    if (unit <= 0f) return
    val radius = 33f * unit
    val beat = visual?.beatInBar ?: 0
    val progress = visual?.beatProgress ?: 0f
    val impact = if (visual == null) 0f else strikeImpact(progress)
    val beats = visual?.barBeats ?: BeatGrid.BAR_BEATS
    val radiansPerBeat = 2.0 * PI / beats
    val angle = (beat + progress) * radiansPerBeat

    drawCircle(guide.copy(alpha = 0.22f), radius, center)
    drawCircle(guide, radius, center, style = Stroke(1.5f * unit))
    for (i in 0 until beats) {
        val tickAngle = i * radiansPerBeat
        val marker = center + Offset(sin(tickAngle).toFloat(), -cos(tickAngle).toFloat()) * radius
        val dotRadius = (if (i == 0) 4.5f else 3f) * unit
        val pulse = if (i == beat) impact else 0f
        drawCircle(if (i == 0) accent else muted, dotRadius, marker)
        if (pulse > 0f) {
            drawCircle(glow.copy(alpha = pulse), dotRadius + 7f * unit, marker)
            drawCircle(accent.copy(alpha = pulse), dotRadius + 4f * unit, marker, style = Stroke(1.5f * unit))
            drawCircle(accent.copy(alpha = pulse), dotRadius + 1.5f * unit * pulse, marker)
        }
    }

    val tip = center + Offset(sin(angle).toFloat(), -cos(angle).toFloat()) * radius
    val handColor = if (visual == null) muted else accent
    drawLine(handColor, center, tip, 2.5f * unit, StrokeCap.Round)
    drawCircle(handColor, 3.5f * unit, center)
}
