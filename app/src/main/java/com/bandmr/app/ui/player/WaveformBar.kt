package com.bandmr.app.ui.player

import android.util.Log
import androidx.core.net.toUri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.dp
import com.bandmr.app.Locator
import com.bandmr.app.audio.MixCache
import com.bandmr.app.audio.PlaybackLoop
import com.bandmr.app.audio.WaveformPeaks
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * MixCache 개요 파형. 탭/드래그로 시크하고, A-B 구간과 재생 위치를 표시한다.
 */
@Composable
fun WaveformBar(
    peaks: FloatArray,
    durationMs: Long,
    posMs: Long,
    dragging: Boolean,
    dragPosMs: Float,
    loopStartMs: Long?,
    loopEndMs: Long?,
    onDraggingChange: (Boolean) -> Unit,
    onDrag: (Float) -> Unit,
    onDragEnd: () -> Unit,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val played = MaterialTheme.colorScheme.primary
    val idle = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f)
    val loopFill = MaterialTheme.colorScheme.primary.copy(alpha = 0.09f)
    val playhead = MaterialTheme.colorScheme.primary
    val duration = durationMs.coerceAtLeast(1L)
    val playMs = if (dragging) dragPosMs else posMs.toFloat()
    val armed = PlaybackLoop.isArmed(loopStartMs, loopEndMs)
    val latestDraggingChange by rememberUpdatedState(onDraggingChange)
    val latestDrag by rememberUpdatedState(onDrag)
    val latestDragEnd by rememberUpdatedState(onDragEnd)

    Canvas(
        modifier
            .fillMaxWidth()
            .height(112.dp)
            .semantics {
                contentDescription = "재생 위치"
                progressBarRangeInfo = ProgressBarRangeInfo(playMs.coerceIn(0f, duration.toFloat()), 0f..duration.toFloat())
                setProgress { target ->
                    onSeek(target.toLong().coerceIn(0L, duration))
                    true
                }
            }
            .pointerInput(duration) {
                detectTapGestures { offset ->
                    latestDraggingChange(true)
                    latestDrag(xToMs(offset.x, size.width, duration))
                    latestDragEnd()
                }
            }
            .pointerInput(duration) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        latestDraggingChange(true)
                        latestDrag(xToMs(offset.x, size.width, duration))
                    },
                    onDragEnd = { latestDragEnd() },
                    onDragCancel = { latestDragEnd() },
                ) { change, _ ->
                    change.consume()
                    latestDrag(xToMs(change.position.x, size.width, duration))
                }
            },
    ) {
        val w = size.width
        val h = size.height
        val mid = h / 2f
        if (peaks.isEmpty()) return@Canvas
        if (armed && loopStartMs != null && loopEndMs != null) {
            val x0 = (loopStartMs.toFloat() / duration) * w
            val x1 = (loopEndMs.toFloat() / duration) * w
            drawRect(
                color = loopFill,
                topLeft = Offset(x0, 0f),
                size = Size((x1 - x0).coerceAtLeast(1f), h),
            )
        }
        // Group the display peaks so bars stay legible at different screen densities.
        val barCount = (w / 4.dp.toPx()).toInt().coerceIn(1, peaks.size)
        val barW = w / barCount
        val stroke = 2.dp.toPx()
        val playX = ((playMs / duration) * w).coerceIn(0f, w)
        repeat(barCount) { i ->
            var p = 0f
            for (index in (i * peaks.size / barCount) until ((i + 1) * peaks.size / barCount)) {
                p = maxOf(p, peaks[index])
            }
            val x = (i + 0.5f) * barW
            val amp = (p.coerceIn(0f, 1f) * mid * 0.82f).coerceAtLeast(2.dp.toPx())
            drawLine(
                color = if (x <= playX) played else idle,
                start = Offset(x, mid - amp),
                end = Offset(x, mid + amp),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
        drawLine(
            color = playhead,
            start = Offset(playX, 4f),
            end = Offset(playX, h - 4f),
            strokeWidth = 1.5.dp.toPx(),
            cap = StrokeCap.Round,
        )
        if (loopStartMs != null) {
            drawMarker(loopStartMs.toFloat() / duration * w, h, playhead)
        }
        if (loopEndMs != null) {
            drawMarker(loopEndMs.toFloat() / duration * w, h, playhead)
        }
    }
}

private fun DrawScope.drawMarker(
    x: Float,
    h: Float,
    color: Color,
) {
    drawLine(
        color = color.copy(alpha = 0.85f),
        start = Offset(x, 0f),
        end = Offset(x, h),
        strokeWidth = 2f,
    )
}

private fun xToMs(x: Float, width: Int, durationMs: Long): Float {
    val w = width.coerceAtLeast(1)
    return (x / w * durationMs).coerceIn(0f, durationMs.toFloat())
}

@Composable
internal fun rememberPlayerWaveform(songId: Long, sourceUri: String?, prepareFailedSongId: Long?): FloatArray? {
    var waveformPeaks by remember(songId) { mutableStateOf<FloatArray?>(null) }
    LaunchedEffect(songId, sourceUri, prepareFailedSongId) {
        if (sourceUri == null) return@LaunchedEffect
        val file = MixCache.cacheFile(Locator.context, songId)
        if (!file.exists() && prepareFailedSongId == songId) return@LaunchedEffect
        try {
            waveformPeaks = withContext(Dispatchers.IO) {
                val waveformContext = currentCoroutineContext()
                prepareWaveformPeaks(
                    file, MixCache.peaksFile(Locator.context, songId),
                    prepare = {
                        MixCache.prepare(
                            Locator.context, songId, sourceUri.toUri(),
                            checkCancelled = { waveformContext.ensureActive() },
                        )
                    },
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w("Waveform", "파형 준비 실패", failure)
        }
    }
    return waveformPeaks
}

/** AI ON도 캐시를 비운 뒤에는 파형 입력을 먼저 만든다. IO 디스패처에서 호출한다. */
internal suspend fun prepareWaveformPeaks(
    file: File,
    peaksFile: File,
    prepare: suspend () -> Unit,
): FloatArray {
    if (!file.exists()) prepare()
    return WaveformPeaks.fromWavCached(file, peaksFile)
}

/** 선택한 모델의 검증 완료를 관찰해 분리 버튼을 다시 활성화한다. */
