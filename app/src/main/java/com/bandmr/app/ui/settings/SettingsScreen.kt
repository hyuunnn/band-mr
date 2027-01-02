package com.bandmr.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.bandmr.app.Locator
import com.bandmr.app.R
import com.bandmr.app.audio.MixCache
import com.bandmr.app.chords.ChordModel
import com.bandmr.app.data.GpuMethod
import com.bandmr.app.io.CacheStorage
import com.bandmr.app.rhythm.BeatModel
import com.bandmr.app.separation.GgufNativeLibrary
import com.bandmr.app.separation.ModelState
import com.bandmr.app.separation.SepBus
import com.bandmr.app.separation.SepState
import com.bandmr.app.separation.SepTask
import com.bandmr.app.separation.SeparationService
import com.bandmr.app.separation.StemFiles
import com.bandmr.app.separation.Tier
import com.bandmr.app.separation.withStemMutation
import com.bandmr.app.ui.components.DesignBackdrop
import com.bandmr.app.ui.components.SectionHeading
import com.bandmr.app.ui.components.StatusBadge
import com.bandmr.app.ui.components.StudioPanel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun SettingsScreen(onOpenLicenses: () -> Unit) {
    val currentTierId by Locator.settings.modelTier.collectAsState(initial = Tier.DEMUCS_6.id)
    val currentTier = Tier.fromId(currentTierId)
    val gpuAcceleration by Locator.settings.gpuAcceleration.collectAsState(initial = true)
    val gpuMethod by Locator.settings.gpuMethod.collectAsState(initial = GpuMethod.VULKAN)
    val currentBeatModel by Locator.settings.beatModel.collectAsState(initial = BeatModel.SMALL)
    val currentChordModel by Locator.settings.chordModel.collectAsState(initial = ChordModel.BTC_LARGE)
    val modelStates by Locator.modelManager.states.collectAsState()
    val beatStates by Locator.beatModels.states.collectAsState()
    val chordStates by Locator.chordModels.states.collectAsState()
    val ensembleDownloadIncremental by Locator.chordModels.ensembleDownloadIncremental.collectAsState()
    val runningTask by remember {
        SepBus.state.map { (it as? SepState.Running)?.task }.distinctUntilChanged()
    }.collectAsState(initial = (SepBus.state.value as? SepState.Running)?.task)
    val sepRunning = runningTask == SepTask.SEPARATION
    val bpmRunning = runningTask == SepTask.TEMPO
    val chordRunning = runningTask == SepTask.CHORDS
    var busyTier by remember { mutableStateOf<String?>(null) }
    var busyBeatModel by remember { mutableStateOf<BeatModel?>(null) }
    var busyChordModel by remember { mutableStateOf<ChordModel?>(null) }
    var pendingDelete by remember { mutableStateOf<Tier?>(null) }
    var pendingDeleteBeat by remember { mutableStateOf<BeatModel?>(null) }
    var pendingDeleteChord by remember { mutableStateOf<ChordModel?>(null) }

    Box(Modifier.fillMaxSize()) {
        DesignBackdrop()
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
        Text("나에게 맞는 사운드", style = MaterialTheme.typography.headlineMedium)
        Text(
            "분리·BPM·코드 모델을 선택하고 저장공간을 관리하세요.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        StudioPanel {
            StatusBadge("기기에서 처리하는 AI", active = true)
            SectionHeading("한 번 받으면, 오프라인에서도", "원하는 모델을 다운로드한 뒤 선택해 주세요. 다음에 분리할 곡부터 적용돼요.")
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.selectableGroup()) {
            Tier.entries.forEach { tier ->
                ModelOptionCard(
                    label = tier.label,
                    sizeLabel = "약 ${tier.approxSizeMb} MB",
                    description = tier.description,
                    state = modelStates[tier],
                    selected = currentTier == tier,
                    busy = busyTier != null || modelStates.values.any { it is ModelState.Downloading },
                    onSelect = { Locator.appScope.launch { Locator.settings.setModelTier(tier.id) } },
                    onDownload = {
                        busyTier = tier.id
                        val selectionVersion = Locator.settings.modelSelectionVersion
                        // 화면을 벗어나도 다운로드가 중단되지 않도록 앱 스코프에서 실행
                        Locator.appScope.launch {
                            runCatching {
                                Locator.modelManager.download(tier)
                                Locator.settings.selectDownloadedModel(tier.id, selectionVersion)
                            }
                            busyTier = null
                        }
                    },
                    onCancelDownload = { Locator.modelManager.cancelDownload(tier) },
                    onDelete = { pendingDelete = tier },
                    deleteBlockedLabel = if (sepRunning) "스템 분리 중" else null,
                )
            }
        }

        StudioPanel {
            Row(
                Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = gpuAcceleration,
                        role = Role.Switch,
                        onValueChange = { enabled ->
                            Locator.appScope.launch { Locator.settings.setGpuAcceleration(enabled) }
                        },
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("하드웨어 가속", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "지원 기기에서 GPU 또는 NPU로 스템을 더 빠르게 분리해요. GPU 분리 중에는 화면 반응이 다소 느려질 수 있어요. 가속으로 분리하지 못하면 분리를 멈추고 알려 드리고, 이 설정을 끄면 CPU로 분리해요. 분리하던 중 앱이 꺼지면 다시 열 때 이 설정이 자동으로 꺼져요.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = gpuAcceleration, onCheckedChange = null)
            }
            HorizontalDivider()
            GpuMethodSelector(selected = gpuMethod, enabled = gpuAcceleration)
        }

        SectionHeading(
            "BPM 측정 모델",
            "원하는 모델을 다운로드한 뒤 선택해 주세요. 한 번 받으면 오프라인에서도 박자와 BPM을 분석할 수 있어요.",
            Modifier.padding(top = 8.dp),
        )

        Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.selectableGroup()) {
            BeatModel.entries.forEach { model ->
                ModelOptionCard(
                    label = model.label,
                    sizeLabel = "약 ${model.approxSizeMb} MB",
                    description = model.description,
                    state = beatStates[model],
                    selected = currentBeatModel == model,
                    busy = busyBeatModel != null || beatStates.values.any { it is ModelState.Downloading },
                    onSelect = { Locator.appScope.launch { Locator.settings.setBeatModel(model) } },
                    onDownload = {
                        busyBeatModel = model
                        val selectionVersion = Locator.settings.beatModelSelectionVersion
                        // 화면을 벗어나도 다운로드가 중단되지 않도록 앱 스코프에서 실행
                        Locator.appScope.launch {
                            runCatching {
                                Locator.beatModels.download(model)
                                Locator.settings.selectDownloadedBeatModel(model, selectionVersion)
                            }
                            busyBeatModel = null
                        }
                    },
                    onCancelDownload = { Locator.beatModels.cancelDownload(model) },
                    onDelete = { pendingDeleteBeat = model },
                    deleteBlockedLabel = if (bpmRunning) "BPM 측정 중" else null,
                )
            }
        }

        SectionHeading(
            "코드 분석 모델",
            "원하는 방식을 다운로드한 뒤 선택해 주세요. 한 번 받으면 오프라인에서도 코드 진행과 원곡 키를 분석할 수 있어요.",
            Modifier.padding(top = 8.dp),
        )

        Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.selectableGroup()) {
            ChordModel.entries.forEach { model ->
                val state = chordStates[model]
                val sizeLabel = chordModelSizeLabel(
                    model = model,
                    state = state,
                    btcState = chordStates[ChordModel.BTC_LARGE],
                    ensembleDownloadIncremental = ensembleDownloadIncremental,
                )
                ModelOptionCard(
                    label = model.label,
                    sizeLabel = sizeLabel,
                    description = model.description,
                    state = state,
                    selected = currentChordModel == model,
                    busy = busyChordModel != null || chordStates.values.any { it is ModelState.Downloading },
                    onSelect = { Locator.appScope.launch { Locator.settings.setChordModel(model) } },
                    onDownload = {
                        busyChordModel = model
                        val selectionVersion = Locator.settings.chordModelSelectionVersion
                        Locator.appScope.launch {
                            runCatching {
                                Locator.chordModels.download(model)
                                Locator.settings.selectDownloadedChordModel(model, selectionVersion)
                            }
                            busyChordModel = null
                        }
                    },
                    onCancelDownload = { Locator.chordModels.cancelDownload(model) },
                    onDelete = { pendingDeleteChord = model },
                    deleteBlockedLabel = if (chordRunning) "코드 분석 중" else null,
                )
            }
        }

        StorageSection()

        SectionHeading("오픈소스 라이선스", "앱과 분리·BPM·코드 모델에 쓰인 오픈소스와 이용 조건을 확인하세요.", Modifier.padding(top = 20.dp))
        OutlinedButton(
            onClick = onOpenLicenses,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            shape = MaterialTheme.shapes.small,
        ) { Text("라이선스 보기") }
        }
    }

    pendingDelete?.let { tier ->
        val keptNotice = if (tier == currentTier) {
            "현재 사용 중인 모델입니다. 삭제하면 다른 모델을 선택하거나 약 ${tier.approxSizeMb} MB를 다시 다운로드해야 합니다. " +
                "원본 음원과 이미 분리한 결과는 유지됩니다."
        } else {
            "이 모델로 다시 분리하려면 약 ${tier.approxSizeMb} MB를 다시 다운로드해야 합니다. " +
                "원본 음원과 이미 분리한 결과는 유지됩니다."
        }
        ConfirmModelDeleteDialog(
            label = tier.label,
            keptNotice = keptNotice,
            onDismiss = { pendingDelete = null },
            onConfirm = {
                pendingDelete = null
                if (!sepRunning) {
                    Locator.appScope.launch { Locator.modelManager.delete(tier) }
                }
            },
        )
    }

    pendingDeleteBeat?.let { model ->
        val keptNotice = if (model == currentBeatModel) {
            "현재 사용 중인 모델입니다. 삭제하면 다른 모델을 선택하거나 약 ${model.approxSizeMb} MB를 다시 다운로드해야 합니다. " +
                "이미 측정한 BPM과 박 위치는 유지됩니다."
        } else {
            "이 모델로 다시 측정하려면 약 ${model.approxSizeMb} MB를 다시 다운로드해야 합니다. " +
                "이미 측정한 BPM과 박 위치는 유지됩니다."
        }
        ConfirmModelDeleteDialog(
            label = model.label,
            keptNotice = keptNotice,
            onDismiss = { pendingDeleteBeat = null },
            onConfirm = {
                pendingDeleteBeat = null
                if (!bpmRunning) {
                    Locator.appScope.launch { Locator.beatModels.delete(model) }
                }
            },
        )
    }

    pendingDeleteChord?.let { model ->
        val inUse = model == currentChordModel ||
            (model == ChordModel.BTC_LARGE && currentChordModel == ChordModel.ENSEMBLE)
        val inUsePrefix = if (inUse) "현재 사용 중인 모델입니다. " else ""
        val keptNotice = when {
            model == ChordModel.ENSEMBLE -> if (inUse) {
                "${inUsePrefix}삭제하면 다른 모델을 선택하거나 약 10 MB를 다시 다운로드해야 합니다. " +
                    "BTC 단독 모델과 이미 분석해 저장한 곡별 코드 악보는 유지됩니다."
            } else {
                "앙상블용 보조 모델(약 10 MB)만 삭제되며, BTC 단독 모델과 이미 분석해 저장한 곡별 코드 악보는 유지됩니다."
            }
            chordStates[ChordModel.ENSEMBLE] == ModelState.Ready ->
                "${inUsePrefix}이 모델은 앙상블에서도 함께 사용합니다. 삭제하면 앙상블 보조 모델도 함께 정리되며, " +
                    "다시 쓰려면 단독 약 ${model.approxSizeMb} MB 또는 앙상블 약 ${ChordModel.ENSEMBLE.approxSizeMb} MB를 다운로드해야 합니다. " +
                    "이미 분석해 저장한 곡별 코드 악보는 유지됩니다."
            else ->
                "${inUsePrefix}이 모델로 다시 코드를 분석하려면 약 ${model.approxSizeMb} MB를 다시 다운로드해야 합니다. " +
                    "이미 분석해 저장한 곡별 코드 악보는 유지됩니다."
        }
        ConfirmModelDeleteDialog(
            label = model.label,
            keptNotice = keptNotice,
            onDismiss = { pendingDeleteChord = null },
            onConfirm = {
                pendingDeleteChord = null
                if (!chordRunning) {
                    Locator.appScope.launch { Locator.chordModels.delete(model) }
                }
            },
        )
    }
}

/** OpenCL·Hexagon NPU는 고르기 전에 이 기기에서 쓸 수 있는지 확인하고, 쓸 수 없으면 선택을 바꾸지 않는다. */
@Composable
private fun GpuMethodSelector(selected: GpuMethod, enabled: Boolean) {
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var unavailableMessage by remember { mutableStateOf<String?>(null) }
    val selectable = enabled && !checking
    LaunchedEffect(enabled) { unavailableMessage = null }

    Text("가속 방식", style = MaterialTheme.typography.titleSmall)
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        GpuMethod.entries.forEach { method ->
            Row(
                Modifier.fillMaxWidth().selectable(
                    selected = selected == method,
                    enabled = selectable,
                    role = Role.RadioButton,
                    onClick = {
                        if (checking) return@selectable
                        if (method == selected) {
                            unavailableMessage = null
                            return@selectable
                        }
                        val probe: () -> Boolean
                        val errorMessage: String
                        when (method) {
                            GpuMethod.VULKAN -> {
                                unavailableMessage = null
                                Locator.appScope.launch { Locator.settings.setGpuMethod(method) }
                                return@selectable
                            }
                            GpuMethod.OPENCL -> {
                                probe = { GgufNativeLibrary.openClAvailable() }
                                errorMessage = "이 기기에서는 OpenCL을 사용할 수 없어요."
                            }
                            GpuMethod.HEXAGON -> {
                                probe = { GgufNativeLibrary.hexagonAvailable(Locator.context) }
                                errorMessage = "이 기기에서는 Hexagon NPU를 사용할 수 없어요."
                            }
                        }
                        checking = true
                        scope.launch {
                            try {
                                val available = withContext(Dispatchers.IO) { probe() }
                                unavailableMessage = if (available) null else errorMessage
                                if (available) {
                                    Locator.appScope.launch { Locator.settings.setGpuMethod(method) }.join()
                                }
                            } finally {
                                checking = false
                            }
                        }
                    },
                ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RadioButton(selected = selected == method, onClick = null, enabled = selectable)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(method.label, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        method.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
    val message = unavailableMessage
    if (enabled && message != null) {
        Text(
            message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun ConfirmModelDeleteDialog(
    label: String,
    keptNotice: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("모델을 삭제할까요?") },
        text = { Text("'$label' 모델을 삭제합니다.\n\n$keptNotice") },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text("삭제") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("취소") } },
    )
}

@Composable
private fun ModelOptionCard(
    label: String,
    sizeLabel: String,
    description: String,
    state: ModelState?,
    selected: Boolean,
    busy: Boolean,
    onSelect: () -> Unit,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onDelete: () -> Unit,
    deleteBlockedLabel: String? = null,
) {
    val ready = state is ModelState.Ready
    StudioPanel(highlighted = selected) {
        Row(
            Modifier.fillMaxWidth().selectable(selected = selected, enabled = ready, role = Role.RadioButton, onClick = onSelect),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RadioButton(selected = selected, onClick = null, enabled = ready)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(label, style = MaterialTheme.typography.titleMedium)
                Text(sizeLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (selected) StatusBadge(if (ready) "사용 중" else "선택됨", active = true)
        }
        Text(
            description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        when (state) {
            ModelState.Checking -> {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text("모델 파일 확인 중…", style = MaterialTheme.typography.labelMedium)
            }
            is ModelState.Downloading -> {
                LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "다운로드 중 · ${(state.progress * 100).toInt()}%",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    TextButton(onClick = onCancelDownload) { Text("취소") }
                }
            }
            ModelState.Ready -> {
                val canDelete = !busy && deleteBlockedLabel == null
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (deleteBlockedLabel != null) "다운로드 완료 · $deleteBlockedLabel" else "다운로드 완료",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    IconButton(enabled = canDelete, onClick = onDelete) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = "$label 모델 삭제",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (canDelete) 1f else 0.38f),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
            else -> {
                if (state is ModelState.Failed) Text("다운로드 실패: ${state.message}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(
                    enabled = !busy,
                    onClick = onDownload,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = MaterialTheme.shapes.small,
                ) {
                    Icon(painterResource(R.drawable.ic_download), contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(if (state is ModelState.Failed) "다시 다운로드" else "모델 다운로드", Modifier.padding(start = 8.dp))
                }
            }
        }
    }
}

/**
 * 저장공간 사용량과 비우기.
 *
 * 파이프라인이 44.1kHz 스테레오 PCM16 고정이라 4분 곡 하나가 원본 캐시 약 40MB,
 * 스템 4~6개 약 161~242MB를 쓴다. 곡을 지우지 않으면 아무도 정리하지 않으므로
 * (`cleanUpOrphans`는 DB에서 사라진 곡만 본다) 사용자가 직접 비울 수단이 필요하다.
 */
@Composable
private fun StorageSection() {
    var usage by remember { mutableStateOf<StorageUsage?>(null) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var confirmStems by remember { mutableStateOf(false) }
    var lastFreed by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(refreshKey) { usage = withContext(Dispatchers.IO) { readUsage() } }

    /** 정리 실행 → 회수량 표시 → 사용량 재조회. 두 버튼이 같은 절차를 쓴다 */
    fun runCleanup(clear: suspend () -> Long) {
        busy = true
        Locator.appScope.launch {
            try {
                lastFreed = CacheStorage.formatBytes(clear())
                refreshKey++
            } finally {
                busy = false
            }
        }
    }

    SectionHeading("저장공간", "연습할 곡은 남겨 두고, 재생 캐시나 AI 분리 파일을 정리하세요.", Modifier.padding(top = 20.dp))

    StudioPanel {
        Text("정리할 수 있는 공간", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(usage?.total?.let { CacheStorage.formatBytes(it) } ?: "계산 중…", style = MaterialTheme.typography.headlineLarge)
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        StorageRow("재생 캐시", usage?.mixCache)
        StorageRow("AI 분리 파일", usage?.stems)
        lastFreed?.let {
            StatusBadge("${it}를 비웠어요", active = true)
        }
        OutlinedButton(
            enabled = !busy && (usage?.mixCache ?: 0L) > 0L,
            onClick = { runCleanup { clearMixCache() } },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            shape = MaterialTheme.shapes.small,
        ) { Text("재생 캐시 비우기") }
        TextButton(
            enabled = !busy && (usage?.stems ?: 0L) > 0L,
            onClick = { confirmStems = true },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("AI 분리 파일 삭제") }
        Text(
            "재생 캐시를 비우면 재생이 멈추며, 다음 재생 때 캐시를 다시 만드는 데 시간이 걸릴 수 있어요. " +
                "AI 분리 파일을 지우면 곡을 다시 분리해야 해요.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    if (confirmStems) {
        ConfirmStemDeleteDialog(
            onDismiss = { confirmStems = false },
            onConfirm = {
                confirmStems = false
                runCleanup { deleteAllStems() }
            },
        )
    }
}

/** 분리 결과 삭제 확인. 곡당 수 분이 드는 작업을 되돌리므로 되묻는다 */
@Composable
private fun ConfirmStemDeleteDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("분리 결과 삭제") },
        text = {
            Text(
                "모든 곡의 AI 분리 스템을 삭제합니다. " +
                    "다시 쓰려면 곡마다 분리를 처음부터 해야 합니다. 계속할까요?",
            )
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text("삭제") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("취소") } },
    )
}

/** 원본 캐시 WAV·파형을 버린다. @return 회수한 바이트 */
internal suspend fun clearMixCache(
    cacheDir: File = MixCache.dir(Locator.context),
    releasePlayback: suspend () -> Unit = { Locator.playerController.releaseForCacheClear() },
): Long {
    // 재생 중인 엔진이 이 WAV를 열고 있다. 지우고 계속 재생하면 화면에는 캐시가 없는데
    // 소리는 나는 상태가 되므로 종료 경로(release)를 지난다.
    // 재생 준비의 .part 정리와 마지막 승격까지 끝난 뒤 삭제한다.
    releasePlayback()
    return withContext(Dispatchers.IO) {
        CacheStorage.clearFiles(cacheDir)
    }
}

/** 모든 곡의 스템을 버리고 DB의 분리 표시도 내린다. @return 회수한 바이트 */
private suspend fun deleteAllStems(): Long {
    // 진행 중인 분리를 취소하고 .part까지 지운다. 블로킹 추론이 아직 끝나지 않은
    // 경우에도 쓰던 디렉터리를 버려 고아 산출물을 남기지 않는다.
    if ((SepBus.state.value as? SepState.Running)?.task == SepTask.SEPARATION) {
        SeparationService.cancel(Locator.context)
    }
    Locator.playerController.release()
    return withContext(Dispatchers.IO) {
        // 확정 중인 분리는 파일·DB 기록까지 마친 뒤 지운다. 화면 이탈로 이 정리가
        // 취소되더라도 파일 삭제와 DB 표시 해제가 갈라지지 않도록 같은 확정 락을 쓴다.
        withStemMutation {
            val freed = CacheStorage.clearSubdirectories(StemFiles.dir(Locator.context), includeInFlight = true)
            Locator.songDao.clearAllSeparation()
            freed
        }
    }
}

/**
 * 화면에 보이는 용량. **실제로 비울 수 있는 양**만 센다 — 쓰는 중인 `.part`/`.tmp`를 포함하면
 * "용량은 남았는데 버튼을 눌러도 0B"가 된다(정리가 그것들을 건너뛰므로).
 */
private data class StorageUsage(val mixCache: Long, val stems: Long) {
    val total: Long get() = mixCache + stems
}

private fun readUsage(): StorageUsage = StorageUsage(
    mixCache = CacheStorage.clearableFileSize(MixCache.dir(Locator.context)),
    stems = CacheStorage.clearableSubdirectorySize(
        StemFiles.dir(Locator.context),
        includeInFlight = true,
    ),
)

@Composable
private fun StorageRow(label: String, bytes: Long?) {
    val style = MaterialTheme.typography.bodyMedium
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f), style = style)
        Text(bytes?.let { CacheStorage.formatBytes(it) } ?: "계산 중…", style = style)
    }
}

internal fun chordModelSizeLabel(
    model: ChordModel,
    state: ModelState?,
    btcState: ModelState?,
    ensembleDownloadIncremental: Boolean,
): String {
    val showIncremental = model == ChordModel.ENSEMBLE && when (state) {
        ModelState.Ready -> false
        is ModelState.Downloading -> ensembleDownloadIncremental
        else -> btcState == ModelState.Ready
    }
    return if (showIncremental) {
        "추가 약 10 MB (총 ${model.approxSizeMb} MB)"
    } else {
        "약 ${model.approxSizeMb} MB"
    }
}
