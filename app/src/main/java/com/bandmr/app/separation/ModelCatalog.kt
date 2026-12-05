package com.bandmr.app.separation

import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import com.bandmr.app.data.Stem

/**
 * 온디바이스 분리 모델의 스템 구성.
 *
 * 4스템은 공식 `htdemucs` 또는 SCNet-Roformer·SCNet XL/XL IHF, 6스템은 `htdemucs_6s`.
 * 출력 순서는 export 로그의 `model.sources`(SCNet-Roformer는 export에서 바꾼 순서)와 일치해야 한다.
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
    val displayStems: List<Stem> get() {
        val have = stemOrder.toSet()
        return Stem.entries.filter { it.fileName in have }
    }
}

/**
 * 설정 화면의 모델 묶음. Demucs 4/6과 SCNet은 가중치 가족이 달라 같은 레이아웃
 * 아래에 섞지 않는다.
 */
enum class ModelFamily(
    val label: String,
    val description: String,
) {
    HTDEMUCS_4(
        "Demucs 4스템",
        "보컬 · 드럼 · 베이스 · 그 외 반주",
    ),
    HTDEMUCS_6(
        "Demucs 6스템",
        "기타 · 피아노 추가, 나머지 품질은 4스템보다 조금 낮아요",
    ),
    SCNET_ROFORMER(
        "SCNet-Roformer",
        "빠르게 분리하는 4파트 모델",
    ),
    SCNET_XL(
        "SCNet XL",
        "악기 분리에 집중한 4파트 모델",
    ),
    SCNET_XL_IHF(
        "SCNet XL IHF",
        "보컬과 고음역을 개선한 4파트 모델",
    );

    val isScnet: Boolean get() = this == SCNET_ROFORMER || this == SCNET_XL || this == SCNET_XL_IHF
}

/** 세그먼트 길이로만 나눈 품질 등급. Demucs 가중치는 레이아웃마다 하나다. 곡 전체 분리 시간은 비슷하고 메모리만 다르다. */
enum class Quality(
    val label: String,
    val description: String,
    val segmentSamples: Int,
) {
    BALANCED(
        "균형형",
        "약 6초씩 나눠 분리해요. 메모리를 조금 덜 써요.",
        262_144,
    ),
    QUALITY(
        "품질 우선",
        "학습과 같은 7.8초씩 분리해요. 메모리를 조금 더 써요.",
        344_064,
    ),
}

/**
 * 다운로드 가능한 온디바이스 분리 모델.
 *
 * Demucs 4스템(`htdemucs`)·6스템(`htdemucs_6s`)·SCNet-Roformer·SCNet XL/XL IHF는 모두
 * GitHub Releases `model-v3`. 6스템 균형형/품질 id는 예전 `balanced`/`quality`를
 * 그대로 써서, 이미 받은 파일과 DB `separatedTier`가 살아 있게 한다.
 *
 * 모델을 다시 올리면 SHA-256을 반드시 갱신할 것 (export 스크립트가 해시 출력).
 */
enum class Tier(
    val id: String,
    val family: ModelFamily,
    val layout: StemLayout,
    val quality: Quality,
    val url: String,
    /**
     * 모델 파일 SHA-256 해시(64자 hex). 다운로드 후 무결성 검증에 사용.
     * 모델을 다시 업로드하면 반드시 갱신할 것.
     */
    val sha256: String,
    val approxSizeMb: Int = 178,
    private val fileNameOverride: String? = null,
) {
    S4_BALANCED(
        "4s-balanced", ModelFamily.HTDEMUCS_4, StemLayout.FOUR, Quality.BALANCED,
        "https://github.com/hyuunnn/band-mr/releases/download/model-v3/htdemucs4s-balanced-fp32.onnx",
        "46da05af0844769ff1f095a5ed473ed9987cf09ddaf425a1944af296911720a5",
        approxSizeMb = 236,
    ),
    S4_QUALITY(
        "4s-quality", ModelFamily.HTDEMUCS_4, StemLayout.FOUR, Quality.QUALITY,
        "https://github.com/hyuunnn/band-mr/releases/download/model-v3/htdemucs4s-quality-fp32.onnx",
        "a523c02ba1819986ab9b3d75508a63d3d608b47a8c6019733a1afd5e4ed22dde",
        approxSizeMb = 236,
    ),
    S6_BALANCED(
        "balanced", ModelFamily.HTDEMUCS_6, StemLayout.SIX, Quality.BALANCED,
        "https://github.com/hyuunnn/band-mr/releases/download/model-v3/htdemucs6s-balanced-fp32.onnx",
        "d2d04ceaeaa865dd6ab35c41526baecfd7d4353e532b87fe134dc0873a66c597",
    ),
    S6_QUALITY(
        "quality", ModelFamily.HTDEMUCS_6, StemLayout.SIX, Quality.QUALITY,
        "https://github.com/hyuunnn/band-mr/releases/download/model-v3/htdemucs6s-quality-fp32.onnx",
        "f743870066a9ea71656df9acddc8988f17f97b7056994eac3aa0221d7b44c71e",
    ),
    /**
     * ZFTurbo SCNet-Roformer (MUSDB18HQ + MoisesDB). 학습은 8초지만 온디바이스는 6초(262144).
     * 모델 출력(vocals, bass, drums, other)은 export에서 [StemLayout.FOUR] 순서로 바꾼다.
     * SHA는 `tools/export_scnet_roformer_onnx.py`가 출력한 값을 핀한다.
     */
    S4_SCNET_ROFORMER(
        "scnet-roformer", ModelFamily.SCNET_ROFORMER, StemLayout.FOUR, Quality.BALANCED,
        "https://github.com/hyuunnn/band-mr/releases/download/model-v3/scnet-roformer-fp32.onnx",
        "7777822fe7728fda31ef71202004ada28997a056997b48c7b31542e258c4d620",
        approxSizeMb = 152,
        fileNameOverride = "model-scnet-roformer.onnx",
    ),
    /**
     * ZFTurbo SCNet XL (MUSDB-only). 온디바이스는 IHF와 같은 6초(262144).
     * SHA는 `tools/export_scnet_onnx.py xl`이 출력한 값을 핀한다.
     */
    S4_SCNET_XL(
        "scnet-xl", ModelFamily.SCNET_XL, StemLayout.FOUR, Quality.BALANCED,
        "https://github.com/hyuunnn/band-mr/releases/download/model-v3/scnetxl-fp32.onnx",
        "ee8253be97e77b649fa59e6aa8c7021a26eb1ccc372114545775bcacd19cf107",
        approxSizeMb = 286,
        fileNameOverride = "model-scnet-xl.onnx",
    ),
    /**
     * ZFTurbo SCNet XL IHF (MUSDB-only). 학습은 11초지만 온디바이스는 6초(262144).
     * 11초 export는 S25에서 첫 추론 스왑 7GB로 LMKD SIGKILL.
     * SHA는 `tools/export_scnet_onnx.py xl-ihf`가 출력한 값을 핀한다.
     */
    S4_SCNET_XL_IHF(
        "scnet-xl-ihf", ModelFamily.SCNET_XL_IHF, StemLayout.FOUR, Quality.BALANCED,
        "https://github.com/hyuunnn/band-mr/releases/download/model-v3/scnetxl-ihf-fp32.onnx",
        "e6ec76d395c73481978e4f6f0874b9e7e317e4f2f58203258c8e7261e4e3bdf5",
        approxSizeMb = 283,
        fileNameOverride = "model-scnet-xl-ihf.onnx",
    );

    val label: String get() = if (family.isScnet) family.label else "${layout.label} ${quality.label}"
    val description: String get() = when (family) {
        ModelFamily.SCNET_ROFORMER -> "SCNet XL과 비슷한 품질로 더 빠르게 분리해요."
        ModelFamily.SCNET_XL -> "악기 분리에 집중한 모델이에요. Demucs보다 처리 시간이 길어요."
        ModelFamily.SCNET_XL_IHF -> "보컬과 높은 음역을 더 정교하게 분리해요. XL보다 약 1.5~2배 느려요."
        else -> quality.description
    }
    val cardTitle: String get() = when (family) {
        ModelFamily.SCNET_ROFORMER -> "Roformer"
        ModelFamily.SCNET_XL -> "XL"
        ModelFamily.SCNET_XL_IHF -> "XL IHF"
        else -> quality.label
    }
    /** 라이브러리 칩. Demucs는 4/6스템만, SCNet은 가족 이름. */
    val chipLabel: String get() = if (family.isScnet) family.label else layout.label
    val segmentSamples: Int get() = quality.segmentSamples
    val stemOrder: List<String> get() = layout.stemOrder
    val displayStems: List<Stem> get() = layout.displayStems
    val fileName: String get() = fileNameOverride
        ?: if (layout == StemLayout.SIX) "model-6s.onnx" else "model-4s.onnx"

    companion object {
        /** 폐지된 경량(light)과 모르는 id는 6스템 균형형으로 읽는다. 예전 `balanced`·`quality`는 6스템 id 그대로다. */
        fun fromId(id: String?): Tier = entries.firstOrNull { it.id == id } ?: S6_BALANCED
    }
}

/** 모델 입출력 규격. [stemOrder]는 선택한 [Tier]에서 가져온다. */
data class ModelConfig(
    val sampleRate: Int = PIPELINE_SAMPLE_RATE,
    val stemOrder: List<String>,
)
