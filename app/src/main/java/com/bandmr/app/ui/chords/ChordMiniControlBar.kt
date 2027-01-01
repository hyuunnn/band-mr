package com.bandmr.app.ui.chords

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bandmr.app.R
import com.bandmr.app.audio.PlaybackSpeed

@Composable
internal fun ChordMiniControlBar(
    speed: Float,
    playing: Boolean,
    capo: Int,
    hasChords: Boolean,
    onBack: (() -> Unit)? = null,
    onPlayPause: () -> Unit,
    onStepSpeed: (Int) -> Unit,
    onResetSpeed: () -> Unit,
    onStepCapo: (Int) -> Unit,
    onResetCapo: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 2.dp,
    ) {
        Column(Modifier.fillMaxWidth()) {
            HorizontalDivider()
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val stepWidth = chordControlStepWidthDp(maxWidth.value, hasBack = onBack != null).dp
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (onBack != null) {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "뒤로",
                            )
                        }
                    }
                    // 재생 / 일시정지
                    FilledIconButton(
                        onClick = onPlayPause,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            painter = painterResource(
                                if (playing) R.drawable.ic_pause else R.drawable.ic_play,
                            ),
                            contentDescription = if (playing) "일시정지" else "재생",
                        )
                    }

                    // 배속 조절
                    val speedLabel = PlaybackSpeed.formatMultiplier(speed)
                    MiniStepperPill(
                        label = speedLabel,
                        enabled = true,
                        minusEnabled = PlaybackSpeed.step(speed, -1) != speed,
                        plusEnabled = PlaybackSpeed.step(speed, 1) != speed,
                        centerEnabled = !PlaybackSpeed.isDefault(speed),
                        minusDescription = "배속 느리게",
                        centerDescription = if (PlaybackSpeed.isDefault(speed)) {
                            "배속 $speedLabel"
                        } else {
                            "배속 $speedLabel, 원곡 속도로 초기화"
                        },
                        plusDescription = "배속 빠르게",
                        onMinus = { onStepSpeed(-1) },
                        onCenterClick = onResetSpeed,
                        onPlus = { onStepSpeed(1) },
                        stepWidth = stepWidth,
                        modifier = Modifier.weight(1f),
                    )

                    // 카포 조절
                    MiniStepperPill(
                        label = "카포 $capo",
                        enabled = hasChords,
                        minusEnabled = hasChords && capo > 0,
                        plusEnabled = hasChords && capo < 11,
                        centerEnabled = hasChords && capo > 0,
                        minusDescription = "카포 한 프렛 내리기",
                        centerDescription = if (capo > 0) "카포 $capo, 0으로 초기화" else "카포 $capo",
                        plusDescription = "카포 한 프렛 올리기",
                        onMinus = { onStepCapo(-1) },
                        onCenterClick = onResetCapo,
                        onPlus = { onStepCapo(1) },
                        stepWidth = stepWidth,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun MiniStepperPill(
    label: String,
    enabled: Boolean,
    minusEnabled: Boolean = enabled,
    plusEnabled: Boolean = enabled,
    centerEnabled: Boolean = enabled,
    minusDescription: String,
    centerDescription: String,
    plusDescription: String,
    onMinus: () -> Unit,
    onCenterClick: () -> Unit,
    onPlus: () -> Unit,
    stepWidth: Dp,
    modifier: Modifier = Modifier,
) {
    val activeColor = MaterialTheme.colorScheme.onSurface
    val disabledColor = activeColor.copy(alpha = 0.38f)
    Surface(
        modifier = modifier.height(48.dp),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = if (enabled) activeColor else disabledColor,
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .width(stepWidth)
                    .fillMaxHeight()
                    .semantics { contentDescription = minusDescription }
                    .clickable(enabled = minusEnabled, role = Role.Button, onClick = onMinus),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "−",
                    modifier = Modifier.clearAndSetSemantics {},
                    style = MaterialTheme.typography.titleMedium,
                    color = if (minusEnabled) activeColor else disabledColor,
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .semantics { contentDescription = centerDescription }
                    .clickable(enabled = centerEnabled, role = Role.Button, onClick = onCenterClick),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    modifier = Modifier.clearAndSetSemantics {},
                    style = MaterialTheme.typography.labelMedium,
                    autoSize = TextAutoSize.StepBased(
                        minFontSize = 9.sp,
                        maxFontSize = MaterialTheme.typography.labelMedium.fontSize,
                        stepSize = 0.5.sp,
                    ),
                    color = if (enabled) activeColor else disabledColor,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                modifier = Modifier
                    .width(stepWidth)
                    .fillMaxHeight()
                    .semantics { contentDescription = plusDescription }
                    .clickable(enabled = plusEnabled, role = Role.Button, onClick = onPlus),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "+",
                    modifier = Modifier.clearAndSetSemantics {},
                    style = MaterialTheme.typography.titleMedium,
                    color = if (plusEnabled) activeColor else disabledColor,
                )
            }
        }
    }
}
