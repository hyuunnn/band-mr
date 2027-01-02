package com.bandmr.app.chords

import com.bandmr.app.audio.PIPELINE_SAMPLE_RATE
import kotlin.math.sqrt

/** 카포 자동 추천 결과. */
data class CapoRecommendation(
    val capo: Int,
    /** 추천 카포 적용 시 오픈 코드 비중 (0f..1f) */
    val openRatio: Float,
    /** 카포 0(원래 코드) 기준 오픈 코드 비중 (0f..1f) */
    val openRatioAtZero: Float,
)

/**
 * 추출된 코드 진행에서 원곡 키(Key)를 추정하고, 기타 오픈 코드 비중이 높은 카포 프렛을 추천한다.
 *
 * Krumhansl-Schmuckler 장/단조 프로파일 상관과 다이아토닉 화성 적합도를 결합해
 * 별도 대형 AI 모델 없이 경량으로 조성을 판정한다.
 */
object KeyEstimator {

    // Krumhansl-Schmuckler (1990) key profiles
    private val MAJOR_PROFILE = doubleArrayOf(
        6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88,
    )
    private val MINOR_PROFILE = doubleArrayOf(
        6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17,
    )

    /** 기타에서 오픈 포지션으로 편하게 잡을 수 있는 대표 코드(루트, 품질). */
    private val OPEN_SHAPES: Set<Pair<Int, ChordQuality>> = setOf(
        // Major open chords: C, D, E, G, A
        0 to ChordQuality.MAJ,
        2 to ChordQuality.MAJ,
        4 to ChordQuality.MAJ,
        7 to ChordQuality.MAJ,
        9 to ChordQuality.MAJ,
        // Minor open chords: Dm, Em, Am
        2 to ChordQuality.MIN,
        4 to ChordQuality.MIN,
        9 to ChordQuality.MIN,
        // Dominant 7 open chords: C7, D7, E7, G7, A7, B7
        0 to ChordQuality.DOM7,
        2 to ChordQuality.DOM7,
        4 to ChordQuality.DOM7,
        7 to ChordQuality.DOM7,
        9 to ChordQuality.DOM7,
        11 to ChordQuality.DOM7,
        // Minor 7 open chords: Dm7, Em7, Am7
        2 to ChordQuality.MIN7,
        4 to ChordQuality.MIN7,
        9 to ChordQuality.MIN7,
        // Major 7 open chords: Cmaj7, Dmaj7, Emaj7, Fmaj7, Gmaj7, Amaj7
        0 to ChordQuality.MAJ7,
        2 to ChordQuality.MAJ7,
        4 to ChordQuality.MAJ7,
        5 to ChordQuality.MAJ7,
        7 to ChordQuality.MAJ7,
        9 to ChordQuality.MAJ7,
        // Sus2 / Sus4 open chords
        0 to ChordQuality.SUS2,
        2 to ChordQuality.SUS2,
        9 to ChordQuality.SUS2,
        2 to ChordQuality.SUS4,
        4 to ChordQuality.SUS4,
        9 to ChordQuality.SUS4,
        // Open 6th chords
        0 to ChordQuality.MAJ6,
        2 to ChordQuality.MAJ6,
        4 to ChordQuality.MAJ6,
        7 to ChordQuality.MAJ6,
        9 to ChordQuality.MAJ6,
        2 to ChordQuality.MIN6,
        4 to ChordQuality.MIN6,
        9 to ChordQuality.MIN6,
    )

    /** 반바레·약식 오픈 포지션으로 비교적 수월한 코드. */
    private val EASY_SHAPES: Set<Pair<Int, ChordQuality>> = setOf(
        5 to ChordQuality.MAJ, // F
        11 to ChordQuality.MIN, // Bm
        11 to ChordQuality.MIN7, // Bm7
        0 to ChordQuality.SUS4, // Csus4
        7 to ChordQuality.SUS4, // Gsus4
        5 to ChordQuality.MAJ6, // F6
    )

    /**
     * 코드 구간 목록으로 원곡 조성을 추정한다. 유효한 코드가 없으면 null을 반환한다.
     */
    fun estimateKey(segments: List<ChordSegment>): MusicalKey? {
        val valid = segments.filter { it.symbol != null && it.durationFrames > 0L }
        if (valid.isEmpty()) return null

        val pcWeights = DoubleArray(12)
        var totalDuration = 0.0
        for (seg in valid) {
            val chord = seg.symbol ?: continue
            val dur = seg.durationFrames.toDouble()
            totalDuration += dur
            chord.quality.intervals.forEachIndexed { idx, interval ->
                val weight = when (idx) {
                    0 -> 1.6 // 루트 가중치
                    1 -> 1.2 // 3음/서스음
                    2 -> 1.0 // 5음
                    else -> 0.7 // 6/7음
                }
                pcWeights[PitchNames.normalize(chord.root + interval)] += dur * weight
            }
        }
        if (totalDuration <= 0.0) return null

        // 페이드인·아웃 잔향에서 생기는 짧은 파편(0.5초 미만)은 종지 보너스 후보에서 제외한다.
        val firstChord = valid.firstOrNull { it.durationFrames >= MIN_CADENCE_FRAMES }?.symbol
        val lastChord = valid.lastOrNull { it.durationFrames >= MIN_CADENCE_FRAMES }?.symbol

        var bestKey = MusicalKey(0, false)
        var bestScore = Double.NEGATIVE_INFINITY

        for (tonic in 0..11) {
            for (isMinor in booleanArrayOf(false, true)) {
                val profile = if (isMinor) MINOR_PROFILE else MAJOR_PROFILE
                val corr = pearsonRotated(pcWeights, profile, tonic)
                val diatonicScore = diatonicFitScore(valid, totalDuration, tonic, isMinor)
                var cadenceBonus = 0.0
                if (firstChord != null && firstChord.root == tonic &&
                    firstChord.quality.isStableTonic && firstChord.quality.isMinorLike == isMinor
                ) {
                    cadenceBonus += 0.06
                }
                if (lastChord != null && lastChord.root == tonic &&
                    lastChord.quality.isStableTonic && lastChord.quality.isMinorLike == isMinor
                ) {
                    cadenceBonus += 0.10
                }
                val score = corr * 0.65 + diatonicScore * 0.35 + cadenceBonus
                if (score > bestScore) {
                    bestScore = score
                    bestKey = MusicalKey(tonic, isMinor)
                }
            }
        }
        return bestKey
    }

    /**
     * 현재 재생 키([semitones] 이조 반영 후)를 기준으로 오픈 코드 비중이 가장 높은 카포(0..7)를 추천한다.
     */
    fun recommendCapo(
        segments: List<ChordSegment>,
        semitones: Int = 0,
        maxCapo: Int = 7,
    ): CapoRecommendation {
        val valid = segments.filter { it.symbol != null && it.durationFrames > 0L }
        if (valid.isEmpty()) return CapoRecommendation(0, 0f, 0f)

        val totalDur = valid.sumOf { it.durationFrames }.toDouble().coerceAtLeast(1.0)
        var openAtZero = 0f
        var bestCapo = 0
        var bestOpenRatio = 0f
        var bestScore = Double.NEGATIVE_INFINITY

        for (capo in 0..maxCapo.coerceIn(0, 11)) {
            var openDur = 0L
            var scoreSum = 0.0
            for (seg in valid) {
                val shape = seg.symbol?.transpose(semitones)?.capoShape(capo) ?: continue
                val key = shape.root to shape.quality
                val dur = seg.durationFrames
                val hasOpenSlash = shape.bass != null &&
                    (key in OPEN_SHAPES || key in EASY_SHAPES) &&
                    GuitarVoicings.hasOpenSlashVoicing(shape)
                when {
                    hasOpenSlash || (shape.bass == null && key in OPEN_SHAPES) -> {
                        openDur += dur
                        scoreSum += dur * 2.0
                    }
                    key in OPEN_SHAPES -> {
                        // 실제 오픈 슬래시 운지 없이 기본 코드로 폴백하는 슬래시는 openDur(실제 오픈 비중)에서는 제외하고
                        // 점수 가중치만 부여해 오픈 키 안정성과 카포 추천 게이트 정확도를 함께 지킨다.
                        scoreSum += dur * 1.6
                    }
                    key in EASY_SHAPES -> {
                        scoreSum += dur * 0.6
                    }
                }
            }
            val openRatio = (openDur / totalDur).toFloat()
            if (capo == 0) openAtZero = openRatio
            // 오픈 코드 비중이 비슷하면 낮은 프렛(특히 카포 0)을 우선한다.
            val normalizedScore = (scoreSum / (totalDur * 2.0)) - capo * 0.025
            if (normalizedScore > bestScore) {
                bestScore = normalizedScore
                bestCapo = capo
                bestOpenRatio = openRatio
            }
        }
        return CapoRecommendation(
            capo = bestCapo,
            openRatio = bestOpenRatio,
            openRatioAtZero = openAtZero,
        )
    }

    private const val MIN_CADENCE_FRAMES = PIPELINE_SAMPLE_RATE / 2L // 0.5s

    private val MAJOR_SCALE_PCS = setOf(0, 2, 4, 5, 7, 9, 11)
    private val MINOR_SCALE_PCS = setOf(0, 2, 3, 5, 7, 8, 10)

    private val ChordQuality.isSuspended: Boolean
        get() = this == ChordQuality.SUS2 || this == ChordQuality.SUS4

    private val ChordQuality.isStableTonic: Boolean
        get() = this != ChordQuality.DIM &&
            this != ChordQuality.DIM7 &&
            this != ChordQuality.HDIM7 &&
            this != ChordQuality.AUG &&
            !isSuspended

    private val ChordQuality.isDiminishedLike: Boolean
        get() = this == ChordQuality.DIM ||
            this == ChordQuality.DIM7 ||
            this == ChordQuality.HDIM7

    private fun diatonicFitScore(
        segments: List<ChordSegment>,
        totalDuration: Double,
        tonic: Int,
        isMinor: Boolean,
    ): Double {
        val scalePcs = if (isMinor) MINOR_SCALE_PCS else MAJOR_SCALE_PCS
        var score = 0.0
        for (seg in segments) {
            val chord = seg.symbol ?: continue
            val rel = PitchNames.normalize(chord.root - tonic)
            val minor = chord.quality.isMinorLike
            val regular = chord.quality.isStableTonic
            val diminished = chord.quality.isDiminishedLike
            val weight = if (chord.quality.isSuspended) {
                // 3음이 없는 sus2/sus4는 장·단조 중립 화음이므로 구성음이 음계 안에 드는지만 대칭 판정한다.
                val allInScale = chord.quality.intervals.all { interval ->
                    PitchNames.normalize(rel + interval) in scalePcs
                }
                when {
                    !allInScale -> -0.25
                    rel == 0 || rel == 7 -> 0.90
                    else -> 0.75
                }
            } else if (!isMinor) {
                when {
                    rel == 0 && !minor && regular -> 1.35 // I
                    rel == 5 && !minor && regular -> 1.05 // IV
                    rel == 7 && !minor && regular -> 1.15 // V
                    rel == 9 && minor && regular -> 1.00 // vi
                    rel == 2 && minor && regular -> 0.85 // ii
                    rel == 4 && minor && regular -> 0.80 // iii
                    rel == 11 && diminished -> 0.60 // vii° / viiø7 / vii°7
                    else -> -0.25
                }
            } else {
                when {
                    rel == 0 && minor && regular -> 1.35 // i
                    rel == 5 && minor && regular -> 1.05 // iv
                    rel == 7 && !minor && regular -> 1.15 // V / V7
                    rel == 7 && minor && regular -> 0.90 // v
                    rel == 8 && !minor && regular -> 1.00 // bVI
                    rel == 10 && !minor && regular -> 1.00 // bVII
                    rel == 3 && !minor && regular -> 0.95 // bIII
                    rel == 2 && diminished -> 0.65 // ii° / iiø7
                    rel == 11 && diminished -> 0.60 // vii° / vii°7 (화성단음계 이끔음)
                    else -> -0.25
                }
            }
            score += (seg.durationFrames / totalDuration) * weight
        }
        return score
    }

    private fun pearsonRotated(obs: DoubleArray, profile: DoubleArray, tonic: Int): Double {
        var meanX = 0.0
        var meanY = 0.0
        for (i in 0 until 12) {
            meanX += obs[i]
            meanY += profile[i]
        }
        meanX /= 12.0
        meanY /= 12.0
        var num = 0.0
        var denX = 0.0
        var denY = 0.0
        for (i in 0 until 12) {
            val dx = obs[(i + tonic) % 12] - meanX
            val dy = profile[i] - meanY
            num += dx * dy
            denX += dx * dx
            denY += dy * dy
        }
        val denom = sqrt(denX * denY)
        return if (denom > 1e-12) num / denom else 0.0
    }
}
