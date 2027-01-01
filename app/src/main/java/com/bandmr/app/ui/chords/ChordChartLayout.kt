package com.bandmr.app.ui.chords

import android.content.res.Configuration

internal fun isChordLandscapeSplit(config: Configuration): Boolean =
    config.screenWidthDp > config.screenHeightDp && config.screenWidthDp >= 520

/**
 * 하단 한 줄 컨트롤에서 ± 스텝의 폭. 가운데 리셋 영역은 48dp 이상을 지키고,
 * 좁은 화면(320dp 등)에서만 스텝 폭을 줄인다(360dp 이상은 ±·리셋 모두 48dp).
 */
internal fun chordControlStepWidthDp(barWidthDp: Float, hasBack: Boolean): Float {
    val horizontalPadding = 16f // 8dp × 2
    val gaps = if (hasBack) 12f else 8f // 4dp × (items - 1)
    val fixed = horizontalPadding + gaps + 48f + if (hasBack) 48f else 0f // 재생(+뒤로)
    val pillWidth = ((barWidthDp - fixed) / 2f).coerceAtLeast(0f)
    return ((pillWidth - 48f) / 2f).coerceIn(24f, 48f)
}

internal enum class ChordBpmNotice { None, Measuring, Missing }

internal fun chordBpmNotice(
    hasBpmAnalysis: Boolean,
    rhythmLoaded: Boolean,
    measuring: Boolean,
): ChordBpmNotice = when {
    measuring -> ChordBpmNotice.Measuring
    rhythmLoaded && !hasBpmAnalysis -> ChordBpmNotice.Missing
    else -> ChordBpmNotice.None
}

/** 그리드 가용 폭과 시스템 글꼴 배율에 맞춰 4코드 마디가 겹치지 않도록 1열/2열을 결정한다. */
internal fun chordGridColumns(gridWidthDp: Float, fontScale: Float): Int {
    val minTwoColWidth = 280f * fontScale.coerceAtLeast(1f)
    return if (gridWidthDp >= minTwoColWidth) 2 else 1
}

internal fun effectiveScrollBottomMarginPx(
    viewportEndPx: Int,
    rowHeightPx: Int,
    desiredMarginPx: Int,
): Int {
    if (viewportEndPx <= 0 || rowHeightPx <= 0) return desiredMarginPx
    return minOf(desiredMarginPx, (viewportEndPx - rowHeightPx).coerceAtLeast(0))
}

internal fun isMeasureComfortablyVisible(
    itemTopPx: Int,
    itemHeightPx: Int,
    viewportEndPx: Int,
    bottomMarginPx: Int,
): Boolean {
    if (itemTopPx < 0) return false
    if (viewportEndPx <= itemHeightPx) return itemTopPx == 0
    val effectiveMargin = effectiveScrollBottomMarginPx(viewportEndPx, itemHeightPx, bottomMarginPx)
    return itemTopPx + itemHeightPx <= viewportEndPx - effectiveMargin
}

/**
 * 뷰포트에 2행 + 여백이 여유 있게 들어가면 1행 위(문맥 행)부터 보여 주고,
 * 분할화면·작은 창·큰 글꼴 등으로 2행이 안 들어가면 현재 마디 행을 최상단에 맞춰 잘림·반복 스크롤을 막는다.
 */
internal fun chordAutoScrollTarget(
    activeMeasureIndex: Int,
    columns: Int,
    viewportEndPx: Int,
    rowHeightPx: Int,
    rowSpacingPx: Int,
    bottomMarginPx: Int,
): Int {
    if (activeMeasureIndex <= 0) return 0
    val cols = columns.coerceAtLeast(1)
    val activeRowStart = (activeMeasureIndex / cols) * cols
    val prevRowStart = (activeRowStart - cols).coerceAtLeast(0)
    if (viewportEndPx <= 0 || rowHeightPx <= 0) return prevRowStart
    val twoRowsNeed = rowHeightPx * 2 + rowSpacingPx + bottomMarginPx
    return if (viewportEndPx >= twoRowsNeed) prevRowStart else activeRowStart
}
