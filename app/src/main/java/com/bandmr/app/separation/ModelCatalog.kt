package com.bandmr.app.separation

import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import com.bandmr.app.data.Stem

/**
 * 온디바이스 분리 모델의 스템 구성.
 *
 * [stemOrder]는 Demucs와 SCNet-Roformer의 기본 순서다.
 * BS-Roformer는 베이스가 드럼보다 먼저 나오므로 모델 출력은 [Tier.stemOrder]로 읽는다.
 */
enum class StemLayout(
    val label: String,
    val stemOrder: List<String>,
) {
    FOUR(
        "4스템",
        listOf("drums", "bass", "other", "vocals"),
    ),
    SIX(
        "6스템",
        listOf("drums", "bass", "other", "vocals", "guitar", "piano"),
    );

    /**
     * 플레이어 목록. [Stem.entries]와 같이 보컬→드럼→베이스→기타→피아노→그 외.
     * 레이아웃에 없는 스템은 뺀다. AI OFF 체크 순서와 맞춘다.
     */
    val displayStems: List<Stem> = stemOrder.toSet().let { have ->
        Stem.entries.filter { it.fileName in have }
    }
}

/**
 * 분리 모델 실행 런타임.
 *
 * ONNX Runtime은 WebGPU/CPU, GGUF는 ggml Vulkan/OpenCL/Hexagon NPU/CPU를 쓴다.
 * [openCl]·[hexagon]은 해당 가속 방식을 골랐을 때 실행할 수 있는지다. ONNX Runtime에는 OpenCL/Hexagon 경로가 없고,
 * Demucs GGUF는 SM-S931N 실측에서 OpenCL이 Vulkan보다 느리고 `ggml_cl_pad` 스택 UB·종료 후 메모리 잔류 부담이 있으며,
 * Hexagon NPU는 Conv1d/복소 STFT 위주 구조라 1차 대상에서 제외한다.
 */
enum class ModelRuntime(
    val openCl: Boolean = false,
    val hexagon: Boolean = false,
) {
    ONNX,
    GGML_BS_ROFORMER(openCl = true, hexagon = true),
    GGML_DEMUCS,
}

private const val MODEL_V4_URL = "https://github.com/hyuunnn/band-mr/releases/download/model-v4/"

/**
 * 다운로드 가능한 온디바이스 분리 모델.
 *
 * [id]는 모델 파일 경로와 곡의 분리 기록에 쓰인다.
 * 모델을 다시 올리면 SHA-256을 반드시 갱신할 것 (export 스크립트·배포본 해시).
 */
enum class Tier(
    val id: String,
    val label: String,
    val description: String,
    val layout: StemLayout,
    val url: String,
    /**
     * 모델 파일 SHA-256 해시(64자 hex). 다운로드 후 무결성 검증에 사용.
     * 모델을 다시 업로드하면 반드시 갱신할 것.
     */
    val sha256: String,
    val fileName: String,
    val approxSizeMb: Int,
    val segmentSamples: Int = 262_144,
    val runtime: ModelRuntime = ModelRuntime.ONNX,
    val stemOrder: List<String> = layout.stemOrder,
) {
    DEMUCS_4(
        id = "demucs-4s",
        label = "Demucs 4스템 · ONNX",
        description = "보컬 · 드럼 · 베이스 · 그 외 반주. GGUF보다 빠르게 분리하지만 용량과 메모리를 더 써요",
        layout = StemLayout.FOUR,
        url = MODEL_V4_URL + "htdemucs4s-fp32.onnx",
        sha256 = "46da05af0844769ff1f095a5ed473ed9987cf09ddaf425a1944af296911720a5",
        fileName = "model-4s.onnx",
        approxSizeMb = 236,
    ),
    DEMUCS_6(
        id = "demucs-6s",
        label = "Demucs 6스템 · ONNX",
        description = "기타 · 피아노 추가(품질은 4스템보다 조금 낮아요). GGUF보다 빠르게 분리하지만 용량과 메모리를 더 써요",
        layout = StemLayout.SIX,
        url = MODEL_V4_URL + "htdemucs6s-fp32.onnx",
        sha256 = "d2d04ceaeaa865dd6ab35c41526baecfd7d4353e532b87fe134dc0873a66c597",
        fileName = "model-6s.onnx",
        approxSizeMb = 178,
    ),
    DEMUCS_4_GGUF(
        id = "demucs-4s-gguf",
        label = "Demucs 4스템 · GGUF",
        description = "보컬 · 드럼 · 베이스 · 그 외 반주. 용량과 메모리를 훨씬 적게 쓰지만 ONNX보다 시간이 더 걸려요",
        layout = StemLayout.FOUR,
        url = MODEL_V4_URL + "htdemucs-42M-v1.0-F16.gguf",
        sha256 = "0531c009533f69d292f71263815d447ce23224062fbf6335db19d3577efb87c7",
        fileName = "model-4s.gguf",
        approxSizeMb = 105,
        runtime = ModelRuntime.GGML_DEMUCS,
    ),
    DEMUCS_6_GGUF(
        id = "demucs-6s-gguf",
        label = "Demucs 6스템 · GGUF",
        description = "기타 · 피아노 추가(품질은 4스템보다 조금 낮아요). 용량과 메모리를 훨씬 적게 쓰지만 ONNX보다 시간이 더 걸려요",
        layout = StemLayout.SIX,
        url = MODEL_V4_URL + "htdemucs_6s-27M-v1.0-F16.gguf",
        sha256 = "37f766646feb272ab022d83f054f0d395f7326915b3edd72535adb7c432aba13",
        fileName = "model-6s.gguf",
        approxSizeMb = 74,
        runtime = ModelRuntime.GGML_DEMUCS,
    ),
    /**
     * ZFTurbo SCNet-Roformer (MUSDB18HQ + MoisesDB). 학습은 8초지만 온디바이스는 6초(262144).
     * 모델 출력(vocals, bass, drums, other)은 export에서 [StemLayout.FOUR] 순서로 바꾼다.
     * SHA는 `tools/export_scnet_roformer_onnx.py`가 출력한 값을 핀한다.
     */
    SCNET_ROFORMER(
        id = "scnet-roformer",
        label = "SCNet-Roformer 4스템 · ONNX",
        description = "보컬 · 드럼 · 베이스 · 그 외 반주. Demucs 4스템보다 더 깔끔하게 분리하지만 시간과 메모리를 더 써요",
        layout = StemLayout.FOUR,
        url = MODEL_V4_URL + "scnet-roformer-fp32.onnx",
        sha256 = "7777822fe7728fda31ef71202004ada28997a056997b48c7b31542e258c4d620",
        fileName = "model-scnet-roformer.onnx",
        approxSizeMb = 152,
    ),
    /**
     * BS-Roformer SW 6스템 (FP16 GGUF). ggml OpenCL/Vulkan/CPU 엔진으로 4초(176400) 청크를 분리한다.
     * 시간축·주파수축 어텐션은 ggml Flash Attention으로 처리해 큰 점수 텐서 생성을 줄인다.
     * GGUF 출력 순서는 bass, drums, other, vocals, guitar, piano다.
     */
    BS_ROFORMER_6(
        id = "bs-roformer-6s",
        label = "BS-Roformer 6스템 · GGUF",
        description = "보컬 · 드럼 · 베이스 · 기타 · 피아노 · 그 외 반주. 가장 깔끔하게 분리하지만 다른 모델보다 무거워 발열과 배터리 소모가 커요. 3분 곡 기준 Vulkan은 20분 가까이 걸릴 수 있지만, 퀄컴 기기에서 OpenCL은 5분대, 지원 기기에서 Hexagon NPU는 2~3분대로 훨씬 빠르고 발열도 적어요. 기타 · 피아노가 꼭 필요하지 않다면 SCNet-Roformer, 빠른 6스템 분리는 Demucs 6스템을 권장해요",
        layout = StemLayout.SIX,
        url = MODEL_V4_URL + "BS-RoFormer-SW-6stem-fp16.gguf",
        sha256 = "f4bb0d024db4cbb1d38c043652f7277d830e25babafcf013403ee7344641a82a",
        fileName = "model-bs-roformer-6s.gguf",
        approxSizeMb = 350,
        segmentSamples = 176_400,
        runtime = ModelRuntime.GGML_BS_ROFORMER,
        stemOrder = listOf("bass", "drums", "other", "vocals", "guitar", "piano"),
    );

    /** 라이브러리·플레이어 칩에 분리 결과를 만든 모델을 표시한다. */
    val chipLabel: String get() = when (this) {
        DEMUCS_4, DEMUCS_6 -> layout.label
        DEMUCS_4_GGUF, DEMUCS_6_GGUF -> "${layout.label} GGUF"
        SCNET_ROFORMER -> "SCNet-Roformer"
        BS_ROFORMER_6 -> "BS-Roformer"
    }

    companion object {
        const val LEGACY_LABEL = "이전 모델"

        /** 등록된 모델 ID면 해당 [Tier], 아니면 null. 곡의 과거 분리 기록 판별에 쓴다. */
        fun findById(id: String?): Tier? = entries.firstOrNull { it.id == id }

        /** 등록되지 않은 모델 ID의 기본값은 Demucs 6스템 ONNX다. */
        fun fromId(id: String?): Tier = findById(id) ?: DEMUCS_6
    }
}

/** 모델 입출력 규격. [stemOrder]는 선택한 [Tier]에서 가져온다. */
data class ModelConfig(
    val sampleRate: Int = PIPELINE_SAMPLE_RATE,
    val stemOrder: List<String>,
)
