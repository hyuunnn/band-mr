package com.bandmr.app.transfer

import com.bandmr.app.chords.ChordModel
import com.bandmr.app.rhythm.BeatModel
import com.bandmr.app.separation.ModelState
import com.bandmr.app.separation.Tier
import com.bandmr.app.youtube.ImportState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * 앱 밖으로 나가도 끝까지 마쳐야 하는 작업(유튜브 임포트·모델 다운로드·내보내기)의 실행 수.
 * 작업 자체는 appScope에서 돌고, 실행 중에는 [TransferService]가 dataSync FGS로 프로세스를
 * 살려 둔다. 백그라운드 캐시 프로세스는 동결되어 네트워크 읽기나 긴 파일 처리가 멈추기 때문이다.
 */
object BackgroundTransfers {
    private val count = MutableStateFlow(0)
    val active: StateFlow<Int> = count

    /** 작업 수가 늘 때마다 호출된다. 앱 시작 때 [TransferService.start]를 설치한다. */
    @Volatile
    var onTaskStarted: (() -> Unit)? = null

    suspend fun <T> keepAlive(block: suspend () -> T): T {
        count.update { it + 1 }
        try {
            // FGS는 보조 장치다. 시작 요청이 거부돼도 작업 자체는 진행한다.
            runCatching { onTaskStarted?.invoke() }
            return block()
        } finally {
            count.update { it - 1 }
        }
    }
}

internal data class TransferNotice(val title: String, val text: String, val percent: Int?)

private const val YOUTUBE_TITLE = "유튜브 곡 추가"

/** 진행 중인 작업들의 상태를 알림 한 개로 요약한다. */
internal fun transferNotice(
    importState: ImportState,
    models: Map<Tier, ModelState>,
    beatModels: Map<BeatModel, ModelState> = emptyMap(),
    chordModels: Map<ChordModel, ModelState> = emptyMap(),
    exporting: Boolean = false,
): TransferNotice {
    val items = buildList {
        when (importState) {
            ImportState.Resolving -> add(TransferNotice(YOUTUBE_TITLE, "영상 정보를 가져오는 중…", null))
            is ImportState.Downloading -> {
                val pct = importState.progress?.let { (it * 100).toInt().coerceIn(0, 100) }
                val mb = importState.receivedBytes / (1024 * 1024)
                val detail = when {
                    pct != null -> " · $pct%"
                    mb > 0 -> " · $mb MB"
                    else -> ""
                }
                add(TransferNotice(YOUTUBE_TITLE, "${importState.title}$detail", pct))
            }
            is ImportState.PreparingCache ->
                add(TransferNotice(YOUTUBE_TITLE, "'${importState.title}' 재생 캐시 준비 중…", null))
            else -> Unit
        }
        if (exporting) {
            add(TransferNotice("WAV 내보내기", "파일을 저장하는 중…", null))
        }
        Tier.entries.forEach { tier ->
            val state = models[tier] as? ModelState.Downloading ?: return@forEach
            val pct = (state.progress * 100).toInt().coerceIn(0, 100)
            add(TransferNotice("${tier.label} 모델 다운로드", "$pct%", pct))
        }
        BeatModel.entries.forEach { model ->
            val state = beatModels[model] as? ModelState.Downloading ?: return@forEach
            val pct = (state.progress * 100).toInt().coerceIn(0, 100)
            add(TransferNotice("${model.label} BPM 모델 다운로드", "$pct%", pct))
        }
        ChordModel.entries.forEach { model ->
            val state = chordModels[model] as? ModelState.Downloading ?: return@forEach
            val pct = (state.progress * 100).toInt().coerceIn(0, 100)
            add(TransferNotice("${model.label} 코드 모델 다운로드", "$pct%", pct))
        }
    }
    return when (items.size) {
        0 -> TransferNotice("작업 준비 중", "", null)
        1 -> items.single()
        else -> {
            val prefix = if (exporting) "작업" else "다운로드"
            TransferNotice("$prefix ${items.size}건 진행 중", items.joinToString(" · ") { it.title }, null)
        }
    }
}
