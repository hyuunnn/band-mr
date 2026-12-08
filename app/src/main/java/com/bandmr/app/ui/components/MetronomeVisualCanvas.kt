package com.bandmr.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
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
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** 설정·선택 다이얼로그 미리보기용 대표 스냅샷. */
internal fun previewVisualFor(style: MetronomeStyle): MetronomeVisual = when (style) {
    MetronomeStyle.PENDULUM -> MetronomeVisual(swing = 0.55f, beatInBar = 0, beatProgress = 0.3f, count = null)
    MetronomeStyle.TIMELINE -> MetronomeVisual(swing = 0f, beatInBar = 0, beatProgress = 0.88f, count = null)
    MetronomeStyle.LAMP -> MetronomeVisual(swing = 0f, beatInBar = 0, beatProgress = 0.25f, count = null)
    MetronomeStyle.BOUNCE -> MetronomeVisual(swing = 0f, beatInBar = 0, beatProgress = 0.48f, count = null)
}

/** [MetronomeStyle]에 따라 메트로놈 비주얼을 그린다. [visual]이 null이면 정지 상태를 표시한다. */
@Composable
internal fun MetronomeVisualCanvas(
    style: MetronomeStyle,
    visual: MetronomeVisual?,
    modifier: Modifier = Modifier,
) {
    val accent = MaterialTheme.colorScheme.primary
    val guide = MaterialTheme.colorScheme.outlineVariant
    val muted = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f)
    val glow = MaterialTheme.colorScheme.primaryContainer
    Canvas(modifier) {
        when (style) {
            MetronomeStyle.PENDULUM -> drawPendulum(visual, accent, guide, glow)
            MetronomeStyle.TIMELINE -> drawTimelineBar(visual, accent, guide, muted, glow)
            MetronomeStyle.LAMP -> drawBeatLamp(visual, accent, guide, muted, glow)
            MetronomeStyle.BOUNCE -> drawBounceBall(visual, accent, guide, muted, glow)
        }
    }
}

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
    val scale = (size.height / 94.dp.toPx()).coerceIn(0.55f, 1.2f)
    val pivot = Offset(center.x, 11.dp.toPx() * scale)
    val arm = (size.height - 30.dp.toPx() * scale).coerceAtLeast(12.dp.toPx())
    val phase = (visual?.swing ?: 0f) * 0.88f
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
    val scale = (size.height / 94.dp.toPx()).coerceIn(0.55f, 1.2f)
    val beats = BeatGrid.BAR_BEATS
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

    // 위쪽 4박 원형 인디케이터 (각 구간의 중앙)
    val baseRadius = 10.dp.toPx() * scale
    val activeRadius = (13.5f + 2.5f * impact).dp.toPx() * scale
    for (i in 0 until beats) {
        val cx = left + (i + 0.5f) * segW
        val isCurrent = i == activeBeat
        if (isCurrent) {
            if (impact > 0.02f) {
                drawCircle(glow.copy(alpha = 0.7f * impact), activeRadius + 6.dp.toPx() * scale, Offset(cx, dotsY))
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
    val scale = (size.height / 94.dp.toPx()).coerceIn(0.55f, 1.2f)
    val beats = BeatGrid.BAR_BEATS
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
    val scale = (size.height / 94.dp.toPx()).coerceIn(0.55f, 1.2f)
    val beats = BeatGrid.BAR_BEATS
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
