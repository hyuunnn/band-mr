package com.bandmr.app.ui.tuner

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.bandmr.app.Locator
import com.bandmr.app.tuner.InstrumentGroup
import com.bandmr.app.tuner.TunerConfig
import com.bandmr.app.tuner.TunerEngine
import com.bandmr.app.tuner.TunerTheory
import com.bandmr.app.tuner.TunerUiState
import com.bandmr.app.tuner.TuningPreset
import com.bandmr.app.tuner.TuningPresets
import com.bandmr.app.tuner.TuningString
import com.bandmr.app.ui.components.DesignBackdrop
import com.bandmr.app.ui.components.StatusBadge
import com.bandmr.app.ui.components.StudioPanel
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun TunerScreen() {
    val context = LocalContext.current
    val view = LocalView.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    val a4Hz by Locator.settings.tunerA4Hz.collectAsState(initial = TunerTheory.DEFAULT_A4_HZ)
    val preferFlats by Locator.settings.tunerPreferFlats.collectAsState(initial = false)
    val soundEnabled by Locator.settings.tunerSoundEnabled.collectAsState(initial = true)
    val presetId by Locator.settings.tunerPresetId.collectAsState(initial = TuningPresets.CHROMATIC.id)
    val customPresets by Locator.settings.tunerCustomPresets.collectAsState(initial = emptyList())
    val preset = remember(presetId, customPresets) { TuningPresets.byId(presetId, customPresets) }

    var manualStringNumber by remember(preset.id) { mutableStateOf<Int?>(null) }
    var showPresetDialog by remember { mutableStateOf(false) }
    var showA4Dialog by remember { mutableStateOf(false) }
    /** null이면 닫힘; existingPreset이 있으면 수정, 없으면 seedPreset 기준으로 새로 만들기 */
    var customEditorTarget by remember { mutableStateOf<CustomEditorTarget?>(null) }
    var chromaticToneOctave by rememberSaveable { mutableIntStateOf(4) }

    val engine = remember { TunerEngine() }
    val state by engine.state.collectAsState()

    var hasMicPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    var permissionRequestedOnce by rememberSaveable { mutableStateOf(false) }
    var isResumed by remember { mutableStateOf(true) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasMicPermission = granted
        if (granted && isResumed) {
            engine.start()
        }
    }

    // 튜너 진입 시 재생 중인 MR 일시정지 (블루투스 SCO 전환 및 소리 유입 방지)
    LaunchedEffect(Unit) {
        Locator.playerController.setPlaying(false)
        if (!hasMicPermission && !permissionRequestedOnce) {
            permissionRequestedOnce = true
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // 튜너 화면이 열려 있는 동안 화면 꺼짐 방지
    DisposableEffect(view) {
        val prev = view.keepScreenOn
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = prev }
    }

    // 설정 변경을 엔진에 즉시 반영
    LaunchedEffect(preset, a4Hz, preferFlats, manualStringNumber, soundEnabled) {
        engine.updateConfig(
            TunerConfig(
                preset = preset,
                a4Hz = a4Hz,
                preferFlats = preferFlats,
                manualStringNumber = manualStringNumber,
                soundEnabled = soundEnabled,
            ),
        )
    }

    // 새 줄 튜닝 완료 시 햅틱 피드백
    LaunchedEffect(state.tunedEventCount) {
        if (state.tunedEventCount > 0 && soundEnabled) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        isResumed = true
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        hasMicPermission = granted
        if (granted) {
            Locator.playerController.setPlaying(false)
            engine.start()
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        isResumed = false
        engine.stop()
    }

    DisposableEffect(engine) {
        onDispose { engine.stop() }
    }

    val palette = rememberTunerPalette()

    Box(Modifier.fillMaxSize()) {
        DesignBackdrop()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 1) 악기·튜닝 선택 헤더 & 빠른 옵션
            TunerTopControls(
                preset = preset,
                a4Hz = a4Hz,
                preferFlats = preferFlats,
                soundEnabled = soundEnabled,
                onOpenPresetPicker = { showPresetDialog = true },
                onOpenA4Dialog = { showA4Dialog = true },
                onToggleFlats = { scope.launch { Locator.settings.setTunerPreferFlats(!preferFlats) } },
                onToggleSound = { scope.launch { Locator.settings.setTunerSoundEnabled(!soundEnabled) } },
            )

            // 권한 미허용 안내 (기준음 재생은 마이크 없이도 사용 가능)
            if (!hasMicPermission) {
                PermissionCard(
                    onRequest = { permissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                    onOpenSettings = {
                        val intent = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null),
                        )
                        context.startActivity(intent)
                    },
                )
            } else if (state.errorMessage != null) {
                StudioPanel {
                    Text(
                        text = state.errorMessage.orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    OutlinedButton(onClick = { engine.start() }) {
                        Text("마이크 다시 연결")
                    }
                }
            }

            // 2) 메인 계기판 카드
            StudioPanel(highlighted = state.inTune) {
                val statusLabel = statusGuidanceText(state, hasMicPermission, preset, manualStringNumber)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusBadge(
                        text = statusLabel,
                        active = state.inTune,
                    )
                    if (!preset.isChromatic && state.activeStringNumber != null) {
                        val modeTag = if (manualStringNumber != null) "수동 고정" else "자동 감지"
                        Text(
                            text = "${state.activeStringNumber}번줄 · $modeTag",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (preset.isChromatic) {
                        Text(
                            text = "전 음역 크로매틱",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                TunerArcGauge(
                    noteName = state.noteName,
                    octave = state.octave,
                    detectedHz = state.detectedHz,
                    targetHz = state.targetHz,
                    cents = state.cents,
                    active = state.active,
                    inTune = state.inTune,
                    inputLevelFlow = engine.inputLevel,
                    listening = state.listening,
                    palette = palette,
                )
            }

            // 3) 하단 줄 선택 / 기준음 패널
            if (preset.isChromatic) {
                ChromaticReferencePanel(
                    a4Hz = a4Hz,
                    octave = chromaticToneOctave,
                    preferFlats = preferFlats,
                    playingToneKey = state.playingToneKey,
                    onOctaveChange = { chromaticToneOctave = it },
                    onPlayNote = { midi ->
                        if (state.playingToneKey == midi) {
                            engine.stopReferenceTone()
                        } else {
                            engine.playReferenceTone(TunerTheory.midiToHz(midi, a4Hz.toDouble()), toneKey = midi)
                        }
                    },
                )
            } else {
                PresetStringsPanel(
                    preset = preset,
                    a4Hz = a4Hz,
                    preferFlats = preferFlats,
                    manualStringNumber = manualStringNumber,
                    activeStringNumber = state.activeStringNumber,
                    tunedStrings = state.tunedStrings,
                    playingToneKey = state.playingToneKey,
                    palette = palette,
                    onToggleAuto = { manualStringNumber = null },
                    onResetTuned = { engine.clearTunedStrings() },
                    onSelectString = { s ->
                        manualStringNumber = s.stringNumber
                        engine.playReferenceTone(s.frequencyHz(a4Hz.toDouble()), toneKey = s.stringNumber)
                    },
                )
            }

            Spacer(Modifier.height(8.dp))
        }
    }

    if (showPresetDialog) {
        PresetPickerDialog(
            currentPreset = preset,
            customPresets = customPresets,
            onSelect = { chosen ->
                showPresetDialog = false
                manualStringNumber = null
                scope.launch {
                    Locator.settings.setTunerPresetId(chosen.id)
                    if (!chosen.isChromatic) {
                        Locator.settings.setTunerPreferFlats(chosen.defaultPreferFlats)
                    }
                }
            },
            onCreateCustom = {
                showPresetDialog = false
                val seed = if (!preset.isChromatic && preset.strings.isNotEmpty()) {
                    preset
                } else {
                    TuningPresets.byId("guitar6_standard")
                }
                customEditorTarget = CustomEditorTarget(existing = null, seed = seed)
            },
            onEditCustom = { target ->
                showPresetDialog = false
                customEditorTarget = CustomEditorTarget(existing = target, seed = target)
            },
            onDeleteCustom = { target ->
                scope.launch { Locator.settings.deleteCustomTuning(target.id) }
            },
            onDismiss = { showPresetDialog = false },
        )
    }

    customEditorTarget?.let { target ->
        CustomTuningEditorDialog(
            target = target,
            a4Hz = a4Hz,
            preferFlats = preferFlats,
            onPreviewHz = { hz, key -> engine.playReferenceTone(hz, toneKey = key) },
            onSave = { saved ->
                customEditorTarget = null
                manualStringNumber = null
                engine.stopReferenceTone()
                scope.launch {
                    Locator.settings.saveCustomTuning(saved)
                }
            },
            onDismiss = {
                customEditorTarget = null
                engine.stopReferenceTone()
            },
        )
    }

    if (showA4Dialog) {
        A4CalibrationDialog(
            currentHz = a4Hz,
            onConfirm = { hz ->
                showA4Dialog = false
                scope.launch { Locator.settings.setTunerA4Hz(hz) }
            },
            onDismiss = { showA4Dialog = false },
        )
    }
}

private fun statusGuidanceText(
    state: TunerUiState,
    hasPermission: Boolean,
    preset: TuningPreset,
    manualStringNumber: Int?,
): String {
    if (state.playingToneKey != null) return "기준음 재생 중"
    if (!hasPermission) return "마이크 권한 필요"
    if (state.errorMessage != null) return "마이크 연결 실패"
    if (!state.listening) return "마이크 준비 중"
    val hz = state.detectedHz
    if (hz == null) {
        return if (!preset.isChromatic && manualStringNumber != null) {
            "${manualStringNumber}번줄을 튕겨 주세요"
        } else {
            "줄을 튕겨 주세요"
        }
    }
    if (state.inTune) return "정확함"
    val absCents = abs(state.cents)
    return when {
        state.cents < 0f && absCents >= 50f -> "많이 낮음 · 음을 올리세요"
        state.cents < 0f -> "낮음 · 음 올리기 ♯"
        absCents >= 50f -> "많이 높음 · 음을 내리세요"
        else -> "높음 · 음 내리기 ♭"
    }
}

@Composable
private fun TunerTopControls(
    preset: TuningPreset,
    a4Hz: Int,
    preferFlats: Boolean,
    soundEnabled: Boolean,
    onOpenPresetPicker: () -> Unit,
    onOpenA4Dialog: () -> Unit,
    onToggleFlats: () -> Unit,
    onToggleSound: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // 악기·튜닝 선택 카드
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpenPresetPicker),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (preset.isChromatic) preset.name else "${preset.group.label} · ${preset.name}",
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = preset.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(10.dp))
                Text(
                    text = "변경",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }

        // A4 기준 주파수 · ♯/♭ · 완료 알림음
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterChip(
                selected = a4Hz != TunerTheory.DEFAULT_A4_HZ,
                onClick = onOpenA4Dialog,
                label = { Text("A4 = ${a4Hz}Hz") },
            )
            FilterChip(
                selected = preferFlats,
                onClick = onToggleFlats,
                label = { Text(if (preferFlats) "표기 ♭" else "표기 ♯") },
            )
            FilterChip(
                selected = soundEnabled,
                onClick = onToggleSound,
                label = { Text(if (soundEnabled) "완료 알림 켜짐" else "완료 알림 꺼짐") },
            )
        }
    }
}

@Composable
private fun PermissionCard(
    onRequest: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    StudioPanel {
        Text("마이크 권한이 필요해요", style = MaterialTheme.typography.titleMedium)
        Text(
            "악기 소리를 실시간으로 감지해 튜닝하려면 마이크 권한을 허용해 주세요. 마이크 없이도 아래에서 기준음을 들으며 귀로 맞출 수 있어요.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = onRequest) { Text("권한 허용") }
            OutlinedButton(onClick = onOpenSettings) { Text("앱 설정") }
        }
    }
}

@Composable
private fun PresetStringsPanel(
    preset: TuningPreset,
    a4Hz: Int,
    preferFlats: Boolean,
    manualStringNumber: Int?,
    activeStringNumber: Int?,
    tunedStrings: Set<Int>,
    playingToneKey: Int?,
    palette: TunerPalette,
    onToggleAuto: () -> Unit,
    onResetTuned: () -> Unit,
    onSelectString: (TuningString) -> Unit,
) {
    StudioPanel {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("줄 선택 · 기준음", style = MaterialTheme.typography.titleSmall)
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(
                    selected = manualStringNumber == null,
                    onClick = onToggleAuto,
                    label = { Text("자동 감지") },
                )
                if (tunedStrings.isNotEmpty()) {
                    TextButton(onClick = onResetTuned) {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = "완료 초기화",
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("초기화")
                    }
                }
            }
        }

        // 낮은 줄 → 높은 줄 순으로 배치
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Max),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            preset.strings.forEach { s ->
                val isSelected = manualStringNumber == s.stringNumber
                val isActive = activeStringNumber == s.stringNumber
                val isTuned = s.stringNumber in tunedStrings
                val isPlayingTone = playingToneKey == s.stringNumber

                val bg = when {
                    isTuned && !isSelected -> palette.inTune.copy(alpha = 0.14f)
                    isSelected -> MaterialTheme.colorScheme.primaryContainer
                    isActive -> MaterialTheme.colorScheme.secondaryContainer
                    else -> MaterialTheme.colorScheme.surfaceContainerLow
                }
                val borderColor = when {
                    isSelected -> MaterialTheme.colorScheme.primary
                    isTuned -> palette.inTune.copy(alpha = 0.7f)
                    isActive -> MaterialTheme.colorScheme.outline
                    else -> MaterialTheme.colorScheme.outlineVariant
                }
                val textColor = when {
                    isSelected -> MaterialTheme.colorScheme.onPrimaryContainer
                    isTuned -> palette.inTune
                    else -> MaterialTheme.colorScheme.onSurface
                }

                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable { onSelectString(s) },
                    shape = MaterialTheme.shapes.medium,
                    color = bg,
                    border = BorderStroke(if (isSelected || isActive) 1.5.dp else 1.dp, borderColor),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(vertical = 10.dp, horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = "${s.stringNumber}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Box(
                            modifier = Modifier.weight(1f),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = s.noteName(preferFlats),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = textColor,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                        Box(
                            modifier = Modifier.height(14.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            when {
                                isPlayingTone -> Text(
                                    "♪",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                isTuned -> Icon(
                                    Icons.Default.Check,
                                    contentDescription = "튜닝 완료",
                                    tint = palette.inTune,
                                    modifier = Modifier.size(14.dp),
                                )
                                else -> Text(
                                    text = "${s.octave()}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                )
                            }
                        }
                    }
                }
            }
        }

        val hint = if (manualStringNumber != null) {
            val target = preset.strings.firstOrNull { it.stringNumber == manualStringNumber }
            val hz = target?.frequencyHz(a4Hz.toDouble())
            if (target != null && hz != null) {
                "${target.stringNumber}번줄 ${target.label(preferFlats)} (${String.format(Locale.US, "%.1f Hz", hz)}) 고정 중 · 다시 누르면 기준음 재생"
            } else {
                "수동 고정 중 · '자동 감지'를 누르면 모든 줄을 자동으로 찾아요."
            }
        } else {
            "줄을 누르면 그 줄에 고정하고 기준음을 들려줘요. 정음이 유지되면 자동으로 체크돼요."
        }
        Text(
            text = hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ChromaticReferencePanel(
    a4Hz: Int,
    octave: Int,
    preferFlats: Boolean,
    playingToneKey: Int?,
    onOctaveChange: (Int) -> Unit,
    onPlayNote: (midi: Int) -> Unit,
) {
    StudioPanel {
        Text("기준음 듣기", style = MaterialTheme.typography.titleSmall)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            listOf(2, 3, 4, 5).forEach { oct ->
                FilterChip(
                    selected = octave == oct,
                    onClick = { onOctaveChange(oct) },
                    label = { Text("${oct}옥타브") },
                )
            }
        }

        val baseMidi = (octave + 1) * 12
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (row in 0..1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Max),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (col in 0..5) {
                        val midi = baseMidi + row * 6 + col
                        val playing = playingToneKey == midi
                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clickable { onPlayNote(midi) },
                            shape = MaterialTheme.shapes.small,
                            color = if (playing) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerLow
                            },
                            border = BorderStroke(
                                1.dp,
                                if (playing) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                            ),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(vertical = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = TunerTheory.noteName(midi, preferFlats),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (playing) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }
        }

        Text(
            text = "원하는 음을 누르면 기준음이 재생돼요 (A4 = ${a4Hz}Hz).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private data class CustomEditorTarget(
    val existing: TuningPreset?,
    val seed: TuningPreset,
)

@Composable
private fun PresetPickerDialog(
    currentPreset: TuningPreset,
    customPresets: List<TuningPreset>,
    onSelect: (TuningPreset) -> Unit,
    onCreateCustom: () -> Unit,
    onEditCustom: (TuningPreset) -> Unit,
    onDeleteCustom: (TuningPreset) -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedGroup by remember { mutableStateOf(currentPreset.group) }
    var deleteCandidate by remember { mutableStateOf<TuningPreset?>(null) }
    val presets = remember(selectedGroup, customPresets) {
        TuningPresets.byGroup(selectedGroup, customPresets)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("악기 · 튜닝 선택") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ScrollableChipStrip(
                    edgeColor = AlertDialogDefaults.containerColor,
                    showScrollIndicator = true,
                    spacing = 6.dp,
                ) {
                    InstrumentGroup.entries.forEach { group ->
                        FilterChip(
                            selected = selectedGroup == group,
                            onClick = { selectedGroup = group },
                            label = { Text(group.label) },
                        )
                    }
                }
                HorizontalDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 300.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (selectedGroup == InstrumentGroup.CUSTOM) {
                        OutlinedButton(
                            onClick = onCreateCustom,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                Icons.Default.Add,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("새 커스텀 튜닝 만들기")
                        }
                        if (presets.isEmpty()) {
                            Text(
                                text = "자주 쓰는 변칙 튜닝을 저장해 두면 줄별 자동 감지와 기준음 듣기를 바로 쓸 수 있어요.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 8.dp),
                            )
                        }
                    }

                    presets.forEach { item ->
                        val selected = item.id == currentPreset.id
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(item) },
                            shape = MaterialTheme.shapes.medium,
                            color = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerLow
                            },
                            border = BorderStroke(
                                1.dp,
                                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                            ),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 14.dp, end = if (item.isCustom) 4.dp else 14.dp, top = 10.dp, bottom = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                    )
                                    Text(
                                        text = item.subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                                if (item.isCustom) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        IconButton(
                                            onClick = { onEditCustom(item) },
                                            modifier = Modifier.size(40.dp),
                                        ) {
                                            Icon(
                                                Icons.Default.Edit,
                                                contentDescription = "수정",
                                                modifier = Modifier.size(18.dp),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        IconButton(
                                            onClick = { deleteCandidate = item },
                                            modifier = Modifier.size(40.dp),
                                        ) {
                                            Icon(
                                                Icons.Default.Delete,
                                                contentDescription = "삭제",
                                                modifier = Modifier.size(18.dp),
                                                tint = MaterialTheme.colorScheme.error,
                                            )
                                        }
                                    }
                                } else if (selected) {
                                    Surface(
                                        shape = CircleShape,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(22.dp),
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                Icons.Default.Check,
                                                contentDescription = "선택됨",
                                                tint = MaterialTheme.colorScheme.onPrimary,
                                                modifier = Modifier.size(14.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("닫기") }
        },
    )

    deleteCandidate?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteCandidate = null },
            title = { Text("커스텀 튜닝 삭제") },
            text = { Text("「${target.name}」 튜닝을 삭제할까요?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteCandidate = null
                        onDeleteCustom(target)
                    },
                ) { Text("삭제", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deleteCandidate = null }) { Text("취소") }
            },
        )
    }
}

@Composable
private fun CustomTuningEditorDialog(
    target: CustomEditorTarget,
    a4Hz: Int,
    preferFlats: Boolean,
    onPreviewHz: (hz: Double, key: Int) -> Unit,
    onSave: (TuningPreset) -> Unit,
    onDismiss: () -> Unit,
) {
    val isEdit = target.existing != null
    var name by remember(target) { mutableStateOf(target.existing?.name.orEmpty()) }
    var midis by remember(target) {
        mutableStateOf(
            target.seed.strings.map { it.midi }.ifEmpty { listOf(40, 45, 50, 55, 59, 64) },
        )
    }

    fun resizeStrings(targetCount: Int) {
        val current = midis.toMutableList()
        while (current.size < targetCount) {
            // 낮은 줄 쪽에 완전4도(5반음) 아래 줄 추가 (6현→7현 B1, 4현→5현 B0)
            val low = (current.firstOrNull() ?: 40) - 5
            current.add(0, low.coerceIn(TuningPresets.MIN_CUSTOM_MIDI, TuningPresets.MAX_CUSTOM_MIDI))
        }
        while (current.size > targetCount) {
            current.removeAt(0)
        }
        midis = current
    }

    fun shiftAll(semitones: Int) {
        val shifted = midis.map { it + semitones }
        if (shifted.all { it in TuningPresets.MIN_CUSTOM_MIDI..TuningPresets.MAX_CUSTOM_MIDI }) {
            midis = shifted
        }
    }

    val previewSubtitle = midis.joinToString(" ") { TunerTheory.noteLabel(it, preferFlats) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isEdit) "커스텀 튜닝 수정" else "새 커스텀 튜닝") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { if (it.length <= 30) name = it },
                    label = { Text("튜닝 이름 (비우면 음표로 저장)") },
                    placeholder = { Text(previewSubtitle) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                // 줄 수 선택 + 전체 반음 이동
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    (TuningPresets.MIN_CUSTOM_STRINGS..TuningPresets.MAX_CUSTOM_STRINGS).forEach { count ->
                        FilterChip(
                            selected = midis.size == count,
                            onClick = { resizeStrings(count) },
                            label = { Text("${count}현") },
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "전체 음정 이동",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = { shiftAll(-1) },
                            enabled = midis.all { it - 1 >= TuningPresets.MIN_CUSTOM_MIDI },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) { Text("-1반음", maxLines = 1) }
                        OutlinedButton(
                            onClick = { shiftAll(+1) },
                            enabled = midis.all { it + 1 <= TuningPresets.MAX_CUSTOM_MIDI },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) { Text("+1반음", maxLines = 1) }
                    }
                }

                HorizontalDivider()

                // 각 줄 반음 조절 (낮은 줄 → 높은 줄)
                midis.forEachIndexed { idx, midi ->
                    val stringNumber = midis.size - idx
                    val hz = TunerTheory.midiToHz(midi, a4Hz.toDouble())
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${stringNumber}번줄",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.width(46.dp),
                        )
                        OutlinedButton(
                            onClick = {
                                if (midi > TuningPresets.MIN_CUSTOM_MIDI) {
                                    midis = midis.toMutableList().also { it[idx] = midi - 1 }
                                }
                            },
                            enabled = midi > TuningPresets.MIN_CUSTOM_MIDI,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) { Text("-") }

                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 6.dp)
                                .clickable { onPreviewHz(hz, 1000 + stringNumber) },
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Column(
                                modifier = Modifier.padding(vertical = 6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text = TunerTheory.noteLabel(midi, preferFlats),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    text = String.format(Locale.US, "%.1f Hz", hz),
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        OutlinedButton(
                            onClick = {
                                if (midi < TuningPresets.MAX_CUSTOM_MIDI) {
                                    midis = midis.toMutableList().also { it[idx] = midi + 1 }
                                }
                            },
                            enabled = midi < TuningPresets.MAX_CUSTOM_MIDI,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) { Text("+") }
                    }
                }

                Text(
                    text = "음표를 누르면 기준음을 미리 들을 수 있어요.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val id = target.existing?.id ?: "${TuningPresets.CUSTOM_ID_PREFIX}${System.currentTimeMillis()}"
                    val saved = TuningPresets.createCustom(
                        id = id,
                        name = name,
                        midisLowToHigh = midis,
                        preferFlats = preferFlats,
                    )
                    onSave(saved)
                },
            ) { Text("저장") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("취소") }
        },
    )
}

@Composable
private fun A4CalibrationDialog(
    currentHz: Int,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var hz by remember { mutableIntStateOf(currentHz) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("A4 기준 주파수") },
        text = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "$hz Hz",
                    style = MaterialTheme.typography.headlineMedium.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.primary,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = { hz = (hz - 1).coerceAtLeast(TunerTheory.MIN_A4_HZ) },
                        enabled = hz > TunerTheory.MIN_A4_HZ,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) { Text("-1 Hz", maxLines = 1) }
                    OutlinedButton(
                        onClick = { hz = TunerTheory.DEFAULT_A4_HZ },
                        enabled = hz != TunerTheory.DEFAULT_A4_HZ,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) { Text("440", maxLines = 1) }
                    OutlinedButton(
                        onClick = { hz = (hz + 1).coerceAtMost(TunerTheory.MAX_A4_HZ) },
                        enabled = hz < TunerTheory.MAX_A4_HZ,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) { Text("+1 Hz", maxLines = 1) }
                }
                Slider(
                    value = hz.toFloat(),
                    onValueChange = { hz = it.roundToInt().coerceIn(TunerTheory.MIN_A4_HZ, TunerTheory.MAX_A4_HZ) },
                    valueRange = TunerTheory.MIN_A4_HZ.toFloat()..TunerTheory.MAX_A4_HZ.toFloat(),
                    steps = TunerTheory.MAX_A4_HZ - TunerTheory.MIN_A4_HZ - 1,
                )
                Text(
                    text = "일반 연주는 440Hz가 표준이며, 클래식·관악 합주에서는 442Hz를 쓰기도 해요.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(hz) }) { Text("적용") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("취소") }
        },
    )
}

/**
 * 가로 드래그가 가능한 칩 바.
 * 좌우에 더 항목이 남아 있으면 페이드 그라데이션 + 화살표(탭으로 이동 가능)와
 * 선택적 하단 스크롤 진행 바를 표시해 숨겨진 항목을 직관적으로 알린다.
 */
@Composable
private fun ScrollableChipStrip(
    edgeColor: Color,
    showScrollIndicator: Boolean,
    spacing: Dp,
    content: @Composable RowScope.() -> Unit,
) {
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    val canLeft = scrollState.canScrollBackward
    val canRight = scrollState.canScrollForward

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.CenterStart,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(scrollState),
                horizontalArrangement = Arrangement.spacedBy(spacing),
                verticalAlignment = Alignment.CenterVertically,
                content = content,
            )

            if (canLeft) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .height(40.dp)
                        .width(34.dp)
                        .background(Brush.horizontalGradient(listOf(edgeColor, edgeColor.copy(alpha = 0f))))
                        .clickable {
                            scope.launch {
                                scrollState.animateScrollTo((scrollState.value - 240).coerceAtLeast(0))
                            }
                        },
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                        contentDescription = "왼쪽으로 이동",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            if (canRight) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .height(40.dp)
                        .width(34.dp)
                        .background(Brush.horizontalGradient(listOf(edgeColor.copy(alpha = 0f), edgeColor)))
                        .clickable {
                            scope.launch {
                                scrollState.animateScrollTo((scrollState.value + 240).coerceAtMost(scrollState.maxValue))
                            }
                        },
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = "오른쪽으로 이동",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }

        if (showScrollIndicator && scrollState.maxValue > 0) {
            val trackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
            val thumbColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.72f)
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp),
            ) {
                val radius = CornerRadius(size.height / 2f, size.height / 2f)
                drawRoundRect(color = trackColor, cornerRadius = radius)
                val viewport = scrollState.viewportSize.toFloat().coerceAtLeast(1f)
                val total = viewport + scrollState.maxValue.toFloat()
                val thumbFraction = (viewport / total).coerceIn(0.22f, 0.85f)
                val thumbW = size.width * thumbFraction
                val progress = scrollState.value.toFloat() / scrollState.maxValue.toFloat()
                val thumbX = (size.width - thumbW) * progress
                drawRoundRect(
                    color = thumbColor,
                    topLeft = Offset(thumbX, 0f),
                    size = Size(thumbW, size.height),
                    cornerRadius = radius,
                )
            }
        }
    }
}
