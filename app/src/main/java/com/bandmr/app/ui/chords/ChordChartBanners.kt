package com.bandmr.app.ui.chords

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.bandmr.app.ui.components.StatusBadge
import com.bandmr.app.ui.components.StudioPanel

@Composable
internal fun ChordStatusBanners(
    preparingAudio: Boolean,
    prepareAudioFailed: Boolean,
    bpmNotice: ChordBpmNotice,
) {
    if (preparingAudio || prepareAudioFailed) {
        AudioPrepareBanner(failed = prepareAudioFailed && !preparingAudio)
    }
    // BPM 측정은 플레이어에서 시작하고, 이 화면에서는 진행/미분석 상태만 읽기 전용으로 안내한다.
    when (bpmNotice) {
        ChordBpmNotice.Measuring -> BpmMeasuringNotice()
        ChordBpmNotice.Missing -> BpmMissingNotice()
        ChordBpmNotice.None -> Unit
    }
}

@Composable
private fun AudioPrepareBanner(failed: Boolean) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = if (failed) MaterialTheme.colorScheme.errorContainer
        else MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = if (failed) MaterialTheme.colorScheme.onErrorContainer
        else MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = if (failed) {
                    "오디오 캐시 준비에 실패했어요. 재생 버튼을 눌러 다시 시도해 주세요."
                } else {
                    "재생할 오디오 캐시를 준비하고 있어요…"
                },
                style = MaterialTheme.typography.bodySmall,
            )
            if (!failed) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun BpmMissingNotice() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Text(
            "BPM이 분석되지 않은 곡이에요. 플레이어의 메트로놈에서 BPM을 측정하면 마디·박에 맞춰 정확히 표시돼요.",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun BpmMeasuringNotice() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                "BPM과 박자를 측정하고 있어요. 끝나면 마디·박에 맞춰 자동으로 표시돼요.",
                style = MaterialTheme.typography.bodySmall,
            )
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
internal fun EmptyChordsPanel(onBack: () -> Unit) {
    StudioPanel {
        StatusBadge("코드 악보 없음", active = false)
        Text("이 곡의 코드 악보가 아직 없어요", style = MaterialTheme.typography.titleMedium)
        Text(
            "플레이어 화면에서 코드를 먼저 분석한 뒤 다시 열어 주세요.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(
            onClick = onBack,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text("플레이어로 돌아가기")
        }
    }
}
