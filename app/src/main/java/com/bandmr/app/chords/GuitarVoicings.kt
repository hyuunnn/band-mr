package com.bandmr.app.chords

/**
 * 6현 스탠다드 튜닝(E2-A2-D3-G3-B3-E4) 기타 코드 운지표.
 *
 * [frets]와 [fingers]는 모두 6현(저음 E, 인덱스 0) → 1현(고음 e, 인덱스 5) 순서다.
 * - `frets[i] == -1`: 뮤트(X)
 * - `frets[i] == 0`: 개방현(O)
 * - `frets[i] >= 1`: 절대 프렛 번호
 */
data class GuitarVoicing(
    val frets: IntArray,
    val fingers: IntArray,
    val barreFret: Int? = null,
    val barreFromString: Int = 0,
    val barreToString: Int = 5,
    /** 슬래시 코드에 대한 기본 코드(루트 베이스) 폴백 운지 여부. */
    val baseFallback: Boolean = false,
) {
    init {
        require(frets.size == 6 && fingers.size == 6) { "GuitarVoicing requires 6 strings" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is GuitarVoicing) return false
        return frets.contentEquals(other.frets) &&
            fingers.contentEquals(other.fingers) &&
            barreFret == other.barreFret &&
            barreFromString == other.barreFromString &&
            barreToString == other.barreToString &&
            baseFallback == other.baseFallback
    }

    override fun hashCode(): Int {
        var result = frets.contentHashCode()
        result = 31 * result + fingers.contentHashCode()
        result = 31 * result + (barreFret ?: 0)
        result = 31 * result + barreFromString
        result = 31 * result + barreToString
        result = 31 * result + baseFallback.hashCode()
        return result
    }
}

/**
 * 12키 × 14코드 품질(168종) 전체에 대해 실연 가능한 6현 기타 운지표를 제공한다.
 * 오픈 코드 사전을 우선 배치하고, E-폼(6현 루트)·A-폼(5현 루트)·D-폼(4현 루트) 이동식 바레 보이싱을
 * 자동 생성·중복 제거해 모든 코드가 최소 2개 이상의 대체 보이싱을 갖도록 한다.
 */
object GuitarVoicings {

    /**
     * 이동식 바레 템플릿. `offsets`는 루트 프렛 `rootFret` 기준 상대 프렛(-1은 뮤트).
     * `barreFrom..barreTo`는 검지(1) 바레 범위.
     */
    private data class MovableShape(
        val rootStringPitch: Int, // fret == 0일 때 이 템플릿이 내는 코드의 루트 피치 클래스(0..11)
        val offsets: IntArray,
        val fingers: IntArray,
        val barreFrom: Int?,
        val barreTo: Int = 5,
    )

    private fun v(
        f6: Int, f5: Int, f4: Int, f3: Int, f2: Int, f1: Int,
        n6: Int, n5: Int, n4: Int, n3: Int, n2: Int, n1: Int,
        barreFret: Int? = null,
        barreFrom: Int = 0,
        barreTo: Int = 5,
    ): GuitarVoicing = GuitarVoicing(
        frets = intArrayOf(f6, f5, f4, f3, f2, f1),
        fingers = intArrayOf(n6, n5, n4, n3, n2, n1),
        barreFret = barreFret,
        barreFromString = barreFrom,
        barreToString = barreTo,
    )

    /** 오픈 포지션·대표 1~4프렛 보이싱 사전. */
    private val OPEN_LIBRARY: Map<Pair<Int, ChordQuality>, List<GuitarVoicing>> = mapOf(
        // C (0)
        (0 to ChordQuality.MAJ) to listOf(
            v(-1, 3, 2, 0, 1, 0, 0, 3, 2, 0, 1, 0),
        ),
        (0 to ChordQuality.DOM7) to listOf(
            v(-1, 3, 2, 3, 1, 0, 0, 3, 2, 4, 1, 0),
        ),
        (0 to ChordQuality.MAJ7) to listOf(
            v(-1, 3, 2, 0, 0, 0, 0, 3, 2, 0, 0, 0),
        ),
        (0 to ChordQuality.MAJ6) to listOf(
            v(-1, 3, 2, 2, 1, 0, 0, 4, 2, 3, 1, 0),
        ),
        (0 to ChordQuality.SUS2) to listOf(
            v(-1, 3, 0, 0, 1, 3, 0, 3, 0, 0, 1, 4),
        ),
        (0 to ChordQuality.SUS4) to listOf(
            v(-1, 3, 3, 0, 1, 1, 0, 3, 4, 0, 1, 1, barreFret = 1, barreFrom = 4, barreTo = 5),
        ),
        (0 to ChordQuality.AUG) to listOf(
            v(-1, 3, 2, 1, 1, 0, 0, 3, 2, 1, 1, 0, barreFret = 1, barreFrom = 3, barreTo = 4),
        ),

        // D (2)
        (2 to ChordQuality.MAJ) to listOf(
            v(-1, -1, 0, 2, 3, 2, 0, 0, 0, 1, 3, 2),
        ),
        (2 to ChordQuality.MIN) to listOf(
            v(-1, -1, 0, 2, 3, 1, 0, 0, 0, 2, 3, 1),
        ),
        (2 to ChordQuality.DOM7) to listOf(
            v(-1, -1, 0, 2, 1, 2, 0, 0, 0, 2, 1, 3),
        ),
        (2 to ChordQuality.MAJ7) to listOf(
            v(-1, -1, 0, 2, 2, 2, 0, 0, 0, 1, 1, 1, barreFret = 2, barreFrom = 3, barreTo = 5),
        ),
        (2 to ChordQuality.MIN7) to listOf(
            v(-1, -1, 0, 2, 1, 1, 0, 0, 0, 2, 1, 1, barreFret = 1, barreFrom = 4, barreTo = 5),
        ),
        (2 to ChordQuality.MINMAJ7) to listOf(
            v(-1, -1, 0, 2, 2, 1, 0, 0, 0, 2, 3, 1),
        ),
        (2 to ChordQuality.MAJ6) to listOf(
            v(-1, -1, 0, 2, 0, 2, 0, 0, 0, 1, 0, 2),
        ),
        (2 to ChordQuality.MIN6) to listOf(
            v(-1, -1, 0, 2, 0, 1, 0, 0, 0, 2, 0, 1),
        ),
        (2 to ChordQuality.SUS2) to listOf(
            v(-1, -1, 0, 2, 3, 0, 0, 0, 0, 1, 3, 0),
        ),
        (2 to ChordQuality.SUS4) to listOf(
            v(-1, -1, 0, 2, 3, 3, 0, 0, 0, 1, 3, 4),
        ),
        (2 to ChordQuality.DIM) to listOf(
            v(-1, -1, 0, 1, 3, 1, 0, 0, 0, 1, 3, 2),
        ),
        (2 to ChordQuality.DIM7) to listOf(
            v(-1, -1, 0, 1, 0, 1, 0, 0, 0, 1, 0, 2),
        ),
        (2 to ChordQuality.HDIM7) to listOf(
            v(-1, -1, 0, 1, 1, 1, 0, 0, 0, 1, 1, 1, barreFret = 1, barreFrom = 3, barreTo = 5),
        ),
        (2 to ChordQuality.AUG) to listOf(
            v(-1, -1, 0, 3, 3, 2, 0, 0, 0, 2, 3, 1),
        ),

        // E (4)
        (4 to ChordQuality.MAJ) to listOf(
            v(0, 2, 2, 1, 0, 0, 0, 2, 3, 1, 0, 0),
        ),
        (4 to ChordQuality.MIN) to listOf(
            v(0, 2, 2, 0, 0, 0, 0, 2, 3, 0, 0, 0),
        ),
        (4 to ChordQuality.DOM7) to listOf(
            v(0, 2, 0, 1, 0, 0, 0, 2, 0, 1, 0, 0),
            v(0, 2, 2, 1, 3, 0, 0, 2, 3, 1, 4, 0),
        ),
        (4 to ChordQuality.MAJ7) to listOf(
            v(0, 2, 1, 1, 0, 0, 0, 3, 1, 2, 0, 0),
        ),
        (4 to ChordQuality.MIN7) to listOf(
            v(0, 2, 0, 0, 0, 0, 0, 2, 0, 0, 0, 0),
            v(0, 2, 2, 0, 3, 0, 0, 1, 2, 0, 3, 0),
        ),
        (4 to ChordQuality.MINMAJ7) to listOf(
            v(0, 2, 1, 0, 0, 0, 0, 2, 1, 0, 0, 0),
        ),
        (4 to ChordQuality.MAJ6) to listOf(
            v(0, 2, 2, 1, 2, 0, 0, 2, 3, 1, 4, 0),
        ),
        (4 to ChordQuality.MIN6) to listOf(
            v(0, 2, 2, 0, 2, 0, 0, 1, 2, 0, 3, 0),
        ),
        (4 to ChordQuality.SUS2) to listOf(
            v(0, 2, 4, 4, 0, 0, 0, 1, 3, 4, 0, 0),
        ),
        (4 to ChordQuality.SUS4) to listOf(
            v(0, 2, 2, 2, 0, 0, 0, 1, 2, 3, 0, 0),
        ),
        (4 to ChordQuality.DIM) to listOf(
            v(0, 1, 2, 0, -1, -1, 0, 1, 2, 0, 0, 0),
        ),
        (4 to ChordQuality.DIM7) to listOf(
            v(0, 1, 2, 0, 2, 0, 0, 1, 2, 0, 3, 0),
        ),
        (4 to ChordQuality.HDIM7) to listOf(
            v(0, 1, 0, 0, 3, 0, 0, 1, 0, 0, 3, 0),
        ),
        (4 to ChordQuality.AUG) to listOf(
            v(0, 3, 2, 1, 1, 0, 0, 3, 2, 1, 1, 0, barreFret = 1, barreFrom = 3, barreTo = 4),
        ),

        // F (5)
        (5 to ChordQuality.MAJ) to listOf(
            v(1, 3, 3, 2, 1, 1, 1, 3, 4, 2, 1, 1, barreFret = 1, barreFrom = 0, barreTo = 5),
            v(-1, -1, 3, 2, 1, 1, 0, 0, 3, 2, 1, 1, barreFret = 1, barreFrom = 4, barreTo = 5),
        ),
        (5 to ChordQuality.MAJ7) to listOf(
            v(-1, -1, 3, 2, 1, 0, 0, 0, 3, 2, 1, 0),
        ),
        (5 to ChordQuality.MAJ6) to listOf(
            v(-1, -1, 3, 2, 3, 1, 0, 0, 3, 2, 4, 1),
        ),
        (5 to ChordQuality.MIN6) to listOf(
            v(1, -1, 0, 1, 1, -1, 1, 0, 0, 2, 3, 0),
        ),
        (5 to ChordQuality.HDIM7) to listOf(
            v(1, -1, 1, 1, 0, -1, 1, 0, 2, 3, 0, 0),
        ),

        // G (7)
        (7 to ChordQuality.MAJ) to listOf(
            v(3, 2, 0, 0, 0, 3, 2, 1, 0, 0, 0, 3),
            v(3, 2, 0, 0, 3, 3, 2, 1, 0, 0, 3, 4),
        ),
        (7 to ChordQuality.DOM7) to listOf(
            v(3, 2, 0, 0, 0, 1, 3, 2, 0, 0, 0, 1),
        ),
        (7 to ChordQuality.MAJ7) to listOf(
            v(3, 2, 0, 0, 0, 2, 3, 2, 0, 0, 0, 1),
        ),
        (7 to ChordQuality.MAJ6) to listOf(
            v(3, 2, 0, 0, 0, 0, 2, 1, 0, 0, 0, 0),
        ),
        (7 to ChordQuality.SUS4) to listOf(
            v(3, 3, 0, 0, 1, 3, 2, 3, 0, 0, 1, 4),
        ),

        // A (9)
        (9 to ChordQuality.MAJ) to listOf(
            v(-1, 0, 2, 2, 2, 0, 0, 0, 1, 2, 3, 0),
        ),
        (9 to ChordQuality.MIN) to listOf(
            v(-1, 0, 2, 2, 1, 0, 0, 0, 2, 3, 1, 0),
        ),
        (9 to ChordQuality.DOM7) to listOf(
            v(-1, 0, 2, 0, 2, 0, 0, 0, 2, 0, 3, 0),
        ),
        (9 to ChordQuality.MAJ7) to listOf(
            v(-1, 0, 2, 1, 2, 0, 0, 0, 2, 1, 3, 0),
        ),
        (9 to ChordQuality.MIN7) to listOf(
            v(-1, 0, 2, 0, 1, 0, 0, 0, 2, 0, 1, 0),
        ),
        (9 to ChordQuality.MINMAJ7) to listOf(
            v(-1, 0, 2, 1, 1, 0, 0, 0, 3, 1, 2, 0),
        ),
        (9 to ChordQuality.MAJ6) to listOf(
            v(-1, 0, 2, 2, 2, 2, 0, 0, 1, 1, 1, 1, barreFret = 2, barreFrom = 2, barreTo = 5),
        ),
        (9 to ChordQuality.MIN6) to listOf(
            v(-1, 0, 2, 2, 1, 2, 0, 0, 2, 3, 1, 4),
        ),
        (9 to ChordQuality.SUS2) to listOf(
            v(-1, 0, 2, 2, 0, 0, 0, 0, 1, 2, 0, 0),
        ),
        (9 to ChordQuality.SUS4) to listOf(
            v(-1, 0, 2, 2, 3, 0, 0, 0, 1, 2, 3, 0),
        ),
        (9 to ChordQuality.DIM) to listOf(
            v(-1, 0, 1, 2, 1, -1, 0, 0, 1, 3, 2, 0),
        ),
        (9 to ChordQuality.DIM7) to listOf(
            v(-1, 0, 1, 2, 1, 2, 0, 0, 1, 3, 2, 4),
        ),
        (9 to ChordQuality.HDIM7) to listOf(
            v(-1, 0, 1, 0, 1, -1, 0, 0, 1, 0, 2, 0),
        ),
        (9 to ChordQuality.AUG) to listOf(
            v(-1, 0, 3, 2, 2, 1, 0, 0, 4, 2, 3, 1),
        ),

        // Bb (10)
        (10 to ChordQuality.DIM7) to listOf(
            v(-1, 1, 2, 0, 2, -1, 0, 1, 2, 0, 3, 0),
        ),

        // B (11)
        (11 to ChordQuality.DOM7) to listOf(
            v(-1, 2, 1, 2, 0, 2, 0, 2, 1, 3, 0, 4),
        ),
        (11 to ChordQuality.MIN7) to listOf(
            v(-1, 2, 0, 2, 0, 2, 0, 1, 0, 2, 0, 3),
        ),
        (11 to ChordQuality.HDIM7) to listOf(
            v(-1, 2, 3, 2, 3, -1, 0, 1, 3, 2, 4, 0),
        ),
        (11 to ChordQuality.AUG) to listOf(
            v(-1, 2, 1, 0, 0, -1, 0, 2, 1, 0, 0, 0),
        ),
    )

    /** 품질별 이동식 바레·포지션 템플릿 (E·A·D-폼 및 4현 쉘). */
    private val MOVABLE_SHAPES: Map<ChordQuality, List<MovableShape>> = mapOf(
        ChordQuality.MAJ to listOf(
            MovableShape(4, intArrayOf(0, 2, 2, 1, 0, 0), intArrayOf(1, 3, 4, 2, 1, 1), barreFrom = 0),
            MovableShape(9, intArrayOf(-1, 0, 2, 2, 2, 0), intArrayOf(0, 1, 2, 3, 4, 1), barreFrom = 1),
        ),
        ChordQuality.MIN to listOf(
            MovableShape(4, intArrayOf(0, 2, 2, 0, 0, 0), intArrayOf(1, 3, 4, 1, 1, 1), barreFrom = 0),
            MovableShape(9, intArrayOf(-1, 0, 2, 2, 1, 0), intArrayOf(0, 1, 3, 4, 2, 1), barreFrom = 1),
        ),
        ChordQuality.DOM7 to listOf(
            MovableShape(4, intArrayOf(0, 2, 0, 1, 0, 0), intArrayOf(1, 3, 1, 2, 1, 1), barreFrom = 0),
            MovableShape(9, intArrayOf(-1, 0, 2, 0, 2, 0), intArrayOf(0, 1, 3, 1, 4, 1), barreFrom = 1),
        ),
        ChordQuality.MAJ7 to listOf(
            MovableShape(4, intArrayOf(0, -1, 1, 1, 0, -1), intArrayOf(1, 0, 3, 4, 2, 0), barreFrom = null),
            MovableShape(9, intArrayOf(-1, 0, 2, 1, 2, 0), intArrayOf(0, 1, 3, 2, 4, 1), barreFrom = 1),
        ),
        ChordQuality.MIN7 to listOf(
            MovableShape(4, intArrayOf(0, 2, 0, 0, 0, 0), intArrayOf(1, 3, 1, 1, 1, 1), barreFrom = 0),
            MovableShape(9, intArrayOf(-1, 0, 2, 0, 1, 0), intArrayOf(0, 1, 3, 1, 2, 1), barreFrom = 1),
        ),
        ChordQuality.MINMAJ7 to listOf(
            MovableShape(4, intArrayOf(0, 2, 1, 0, 0, 0), intArrayOf(1, 3, 2, 1, 1, 1), barreFrom = 0),
            MovableShape(9, intArrayOf(-1, 0, 2, 1, 1, 0), intArrayOf(0, 1, 4, 2, 3, 1), barreFrom = 1),
        ),
        ChordQuality.MAJ6 to listOf(
            MovableShape(5, intArrayOf(1, -1, 0, 2, 1, -1), intArrayOf(2, 0, 1, 4, 3, 0), barreFrom = null),
            MovableShape(2, intArrayOf(-1, -1, 0, 2, 0, 2), intArrayOf(0, 0, 1, 3, 1, 4), barreFrom = 2, barreTo = 5),
        ),
        ChordQuality.MIN6 to listOf(
            MovableShape(5, intArrayOf(1, -1, 0, 1, 1, -1), intArrayOf(2, 0, 1, 3, 4, 0), barreFrom = null),
            MovableShape(2, intArrayOf(-1, -1, 0, 2, 0, 1), intArrayOf(0, 0, 1, 3, 1, 2), barreFrom = 2, barreTo = 5),
        ),
        ChordQuality.SUS2 to listOf(
            MovableShape(9, intArrayOf(-1, 0, 2, 2, 0, 0), intArrayOf(0, 1, 3, 4, 1, 1), barreFrom = 1),
            MovableShape(2, intArrayOf(-1, -1, 0, 2, 3, 0), intArrayOf(0, 0, 1, 3, 4, 1), barreFrom = 2, barreTo = 5),
        ),
        ChordQuality.SUS4 to listOf(
            MovableShape(4, intArrayOf(0, 2, 2, 2, 0, 0), intArrayOf(1, 2, 3, 4, 1, 1), barreFrom = 0),
            MovableShape(9, intArrayOf(-1, 0, 2, 2, 3, 0), intArrayOf(0, 1, 2, 3, 4, 1), barreFrom = 1),
        ),
        ChordQuality.DIM to listOf(
            MovableShape(9, intArrayOf(-1, 0, 1, 2, 1, -1), intArrayOf(0, 1, 2, 4, 3, 0), barreFrom = null),
            MovableShape(4, intArrayOf(0, 1, 2, 0, -1, -1), intArrayOf(1, 2, 3, 1, 0, 0), barreFrom = 0, barreTo = 3),
        ),
        ChordQuality.DIM7 to listOf(
            MovableShape(10, intArrayOf(-1, 1, 2, 0, 2, -1), intArrayOf(0, 2, 3, 1, 4, 0), barreFrom = null),
            MovableShape(2, intArrayOf(-1, -1, 0, 1, 0, 1), intArrayOf(0, 0, 1, 3, 2, 4), barreFrom = null),
        ),
        ChordQuality.HDIM7 to listOf(
            MovableShape(9, intArrayOf(-1, 0, 1, 0, 1, -1), intArrayOf(0, 1, 3, 2, 4, 0), barreFrom = null),
            MovableShape(5, intArrayOf(1, -1, 1, 1, 0, -1), intArrayOf(2, 0, 3, 4, 1, 0), barreFrom = null),
        ),
        ChordQuality.AUG to listOf(
            MovableShape(11, intArrayOf(-1, 2, 1, 0, 0, -1), intArrayOf(0, 3, 2, 1, 1, 0), barreFrom = 3, barreTo = 4),
            MovableShape(4, intArrayOf(-1, -1, 2, 1, 1, 0), intArrayOf(0, 0, 4, 2, 3, 1), barreFrom = null),
        ),
    )

    /** 실전 연주에서 자주 쓰이는 오픈 포지션 슬래시 코드(루트, 품질, 베이스) 사전. */
    private val SLASH_OPEN_LIBRARY: Map<Triple<Int, ChordQuality, Int>, List<GuitarVoicing>> = mapOf(
        // C 계열
        Triple(0, ChordQuality.MAJ, 7) to listOf(v(3, 3, 2, 0, 1, 0, 3, 4, 2, 0, 1, 0)), // C/G
        Triple(0, ChordQuality.MAJ, 4) to listOf(v(0, 3, 2, 0, 1, 0, 0, 3, 2, 0, 1, 0)), // C/E
        Triple(0, ChordQuality.MAJ, 11) to listOf(v(-1, 2, 2, 0, 1, 0, 0, 2, 3, 0, 1, 0)), // C/B
        Triple(0, ChordQuality.MAJ7, 7) to listOf(v(3, 3, 2, 0, 0, 0, 3, 4, 2, 0, 0, 0)), // Cmaj7/G
        Triple(0, ChordQuality.MAJ7, 4) to listOf(v(0, 3, 2, 0, 0, 0, 0, 3, 2, 0, 0, 0)), // Cmaj7/E
        Triple(0, ChordQuality.MAJ7, 11) to listOf(v(-1, 2, 2, 0, 1, 0, 0, 2, 3, 0, 1, 0)), // Cmaj7/B
        Triple(0, ChordQuality.DOM7, 4) to listOf(v(0, 3, 2, 3, 1, 0, 0, 3, 2, 4, 1, 0)), // C7/E
        Triple(0, ChordQuality.DOM7, 7) to listOf(v(3, -1, 2, 3, 1, 0, 3, 0, 2, 4, 1, 0)), // C7/G
        // D 계열
        Triple(2, ChordQuality.MAJ, 6) to listOf(
            v(2, 0, 0, 2, 3, 2, 1, 0, 0, 2, 4, 3), // D/F#
            v(2, -1, 0, 2, 3, 2, 1, 0, 0, 2, 4, 3),
        ),
        Triple(2, ChordQuality.MAJ, 9) to listOf(v(-1, 0, 0, 2, 3, 2, 0, 0, 0, 1, 3, 2)), // D/A
        Triple(2, ChordQuality.MAJ, 0) to listOf(
            v(-1, 3, 0, 2, 3, 2, 0, 2, 0, 1, 3, 1, barreFret = 2, barreFrom = 3, barreTo = 5), // D/C
        ),
        Triple(2, ChordQuality.MIN, 5) to listOf(v(-1, -1, 3, 2, 3, 1, 0, 0, 3, 2, 4, 1)), // Dm/F
        Triple(2, ChordQuality.MIN, 9) to listOf(v(-1, 0, 0, 2, 3, 1, 0, 0, 0, 2, 3, 1)), // Dm/A
        Triple(2, ChordQuality.MIN, 0) to listOf(v(-1, 3, 0, 2, 3, 1, 0, 3, 0, 2, 4, 1)), // Dm/C
        Triple(2, ChordQuality.MIN7, 0) to listOf(
            v(-1, 3, 0, 2, 1, 1, 0, 3, 0, 2, 1, 1, barreFret = 1, barreFrom = 4, barreTo = 5), // Dm7/C
        ),
        Triple(2, ChordQuality.DOM7, 6) to listOf(v(2, 0, 0, 2, 1, 2, 2, 0, 0, 3, 1, 4)), // D7/F#
        // E 계열
        Triple(4, ChordQuality.MAJ, 8) to listOf(v(4, -1, 2, 4, 0, 0, 3, 0, 1, 4, 0, 0)), // E/G#
        Triple(4, ChordQuality.MAJ, 11) to listOf(v(-1, 2, 2, 1, 0, 0, 0, 2, 3, 1, 0, 0)), // E/B
        Triple(4, ChordQuality.DOM7, 8) to listOf(v(4, -1, 0, 4, 3, 0, 2, 0, 0, 3, 1, 0)), // E7/G#
        Triple(4, ChordQuality.MIN, 7) to listOf(v(3, 2, 2, 0, 0, 0, 3, 1, 2, 0, 0, 0)), // Em/G
        Triple(4, ChordQuality.MIN, 11) to listOf(v(-1, 2, 2, 0, 0, 0, 0, 2, 3, 0, 0, 0)), // Em/B
        Triple(4, ChordQuality.MIN, 2) to listOf(v(-1, -1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)), // Em/D
        Triple(4, ChordQuality.MIN, 6) to listOf(v(2, 2, 2, 0, 0, 0, 1, 2, 3, 0, 0, 0)), // Em/F#
        Triple(4, ChordQuality.MIN7, 2) to listOf(v(-1, -1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)), // Em7/D
        Triple(4, ChordQuality.MIN7, 7) to listOf(v(3, 2, 0, 0, 0, 0, 3, 2, 0, 0, 0, 0)), // Em7/G
        // F 계열
        Triple(5, ChordQuality.MAJ, 9) to listOf(
            v(-1, 0, 3, 2, 1, 1, 0, 0, 3, 2, 1, 1, barreFret = 1, barreFrom = 4, barreTo = 5), // F/A
        ),
        Triple(5, ChordQuality.MAJ, 0) to listOf(
            v(-1, 3, 3, 2, 1, 1, 0, 3, 4, 2, 1, 1, barreFret = 1, barreFrom = 4, barreTo = 5), // F/C
        ),
        Triple(5, ChordQuality.MAJ, 7) to listOf(
            v(3, -1, 3, 2, 1, 1, 3, 0, 4, 2, 1, 1, barreFret = 1, barreFrom = 4, barreTo = 5), // F/G
        ),
        Triple(5, ChordQuality.MAJ, 4) to listOf(
            v(0, -1, 3, 2, 1, 1, 0, 0, 3, 2, 1, 1, barreFret = 1, barreFrom = 4, barreTo = 5), // F/E
        ),
        Triple(5, ChordQuality.MAJ7, 9) to listOf(v(-1, 0, 3, 2, 1, 0, 0, 0, 3, 2, 1, 0)), // Fmaj7/A
        Triple(5, ChordQuality.MAJ7, 0) to listOf(v(-1, 3, 3, 2, 1, 0, 0, 3, 4, 2, 1, 0)), // Fmaj7/C
        Triple(5, ChordQuality.MAJ7, 7) to listOf(v(3, -1, 3, 2, 1, 0, 3, 0, 4, 2, 1, 0)), // Fmaj7/G
        // G 계열
        Triple(7, ChordQuality.MAJ, 11) to listOf(
            v(-1, 2, 0, 0, 0, 3, 0, 1, 0, 0, 0, 3), // G/B
            v(-1, 2, 0, 0, 3, 3, 0, 1, 0, 0, 3, 4),
        ),
        Triple(7, ChordQuality.MAJ, 2) to listOf(v(-1, -1, 0, 0, 0, 3, 0, 0, 0, 0, 0, 3)), // G/D
        Triple(7, ChordQuality.MAJ, 6) to listOf(v(2, -1, 0, 0, 0, 3, 1, 0, 0, 0, 0, 3)), // G/F#
        Triple(7, ChordQuality.MAJ, 5) to listOf(v(1, -1, 0, 0, 0, 3, 1, 0, 0, 0, 0, 4)), // G/F
        Triple(7, ChordQuality.MAJ, 9) to listOf(v(-1, 0, 0, 0, 0, 3, 0, 0, 0, 0, 0, 3)), // G/A
        Triple(7, ChordQuality.DOM7, 11) to listOf(v(-1, 2, 0, 0, 0, 1, 0, 2, 0, 0, 0, 1)), // G7/B
        Triple(7, ChordQuality.DOM7, 5) to listOf(v(1, -1, 0, 0, 0, 3, 1, 0, 0, 0, 0, 4)), // G7/F
        // A 계열
        Triple(9, ChordQuality.MAJ, 1) to listOf(
            v(-1, 4, 2, 2, 2, 0, 0, 4, 1, 1, 1, 0, barreFret = 2, barreFrom = 2, barreTo = 4), // A/C#
        ),
        Triple(9, ChordQuality.MAJ, 4) to listOf(v(0, 0, 2, 2, 2, 0, 0, 0, 1, 2, 3, 0)), // A/E
        Triple(9, ChordQuality.MAJ, 7) to listOf(
            v(3, 0, 2, 2, 2, 0, 2, 0, 1, 1, 1, 0, barreFret = 2, barreFrom = 2, barreTo = 4), // A/G
        ),
        Triple(9, ChordQuality.DOM7, 1) to listOf(
            v(-1, 4, 5, 0, 5, 5, 0, 1, 2, 0, 3, 4), // A7/C#
        ),
        Triple(9, ChordQuality.DOM7, 7) to listOf(v(3, 0, 2, 0, 2, 0, 3, 0, 1, 0, 2, 0)), // A7/G
        Triple(9, ChordQuality.MIN, 4) to listOf(v(0, 0, 2, 2, 1, 0, 0, 0, 2, 3, 1, 0)), // Am/E
        Triple(9, ChordQuality.MIN, 7) to listOf(v(3, 0, 2, 2, 1, 0, 4, 0, 2, 3, 1, 0)), // Am/G
        Triple(9, ChordQuality.MIN, 6) to listOf(v(2, 0, 2, 2, 1, 0, 2, 0, 3, 4, 1, 0)), // Am/F#
        Triple(9, ChordQuality.MIN, 0) to listOf(v(-1, 3, 2, 2, 1, 0, 0, 4, 2, 3, 1, 0)), // Am/C
        Triple(9, ChordQuality.MIN7, 7) to listOf(v(3, 0, 2, 0, 1, 0, 3, 0, 2, 0, 1, 0)), // Am7/G
        // B 계열
        Triple(11, ChordQuality.MIN, 9) to listOf(v(-1, 0, 4, 4, 3, 2, 0, 0, 3, 4, 2, 1)), // Bm/A
        Triple(11, ChordQuality.MIN, 6) to listOf(
            v(2, 2, 4, 4, 3, 2, 1, 1, 3, 4, 2, 1, barreFret = 2, barreFrom = 0, barreTo = 5), // Bm/F#
        ),
        Triple(11, ChordQuality.MIN7, 9) to listOf(v(-1, 0, 0, 2, 0, 2, 0, 0, 0, 1, 0, 2)), // Bm7/A
    )

    private val OPEN_STRING_PITCHES = intArrayOf(4, 9, 2, 7, 11, 4) // E, A, D, G, B, e

    internal val slashOpenLibraryChords: Set<ChordSymbol> by lazy {
        SLASH_OPEN_LIBRARY.keys.mapTo(LinkedHashSet()) { (root, quality, bass) ->
            ChordSymbol(root, quality, bass)
        }
    }

    private val cache = HashMap<Int, List<GuitarVoicing>>()

    /** 해당 슬래시 코드가 폴백이 아닌 오픈·로우 포지션(풀 바레 제외) 보이싱을 갖는지 여부(카포 추천 가중치용). */
    fun hasOpenSlashVoicing(chord: ChordSymbol): Boolean {
        if (chord.bass == null) return false
        return forChord(chord).any {
            !it.baseFallback && (it.barreFret == null || it.barreToString - it.barreFromString <= 2)
        }
    }

    /** 해당 코드의 연주 가능한 6현 보이싱 목록(가장 치기 쉬운 순). */
    fun forChord(chord: ChordSymbol): List<GuitarVoicing> = synchronized(cache) {
        cache.getOrPut(chord.id) { buildVoicings(chord) }
    }

    private fun buildVoicings(chord: ChordSymbol): List<GuitarVoicing> {
        val bass = chord.bass
        if (bass != null) {
            val result = ArrayList<GuitarVoicing>()
            SLASH_OPEN_LIBRARY[Triple(chord.root, chord.quality, bass)]?.let { result.addAll(it) }
            val baseVoicings = buildBaseVoicings(chord.withoutBass())
            for (adapted in adaptBassVoicings(baseVoicings, bass)) {
                if (result.none { it.frets.contentEquals(adapted.frets) }) {
                    result.add(adapted)
                }
            }
            for (base in baseVoicings) {
                if (result.none { it.frets.contentEquals(base.frets) }) {
                    result.add(base.copy(baseFallback = true))
                }
            }
            return result
        }
        return buildBaseVoicings(chord)
    }

    /**
     * 오픈 사전에 없는 슬래시 코드는 오픈/로우 포지션 기본 보이싱의 6현·5현에 베이스 음을 자연스럽게 배치할 수 있을 때만
     * (개방현 인접 뮤트 갭 없음, 기본 코드 최대 프렛 ≤ 4, 추가 베이스 프렛 ≤ 3, 프렛 폭 ≤ 2, 손가락 ≤ 4, 저음현 역교차 없음)
     * 슬래시 보이싱을 생성한다.
     */
    private fun adaptBassVoicings(baseVoicings: List<GuitarVoicing>, bass: Int): List<GuitarVoicing> {
        val adapted = ArrayList<GuitarVoicing>()
        for (base in baseVoicings) {
            if (base.barreFret != null) continue // 바레 보이싱은 임의 변형 시 운지 충돌 위험이 크므로 제외
            val firstSounded = base.frets.indexOfFirst { it >= 0 }
            if (firstSounded < 0) continue
            val baseMaxFret = base.frets.filter { it > 0 }.maxOrNull() ?: 0
            if (baseMaxFret > 4) continue // 하이 포지션 이동식 코드에 개방/로우 베이스를 억지로 붙이지 않는다.
            // 기존 보이싱 위쪽(더 낮은 번호의 현, 즉 6현 또는 5현)에 베이스 음을 개방현 또는 자연스러운 운지로 추가
            for (bassString in 0 until minOf(firstSounded, 2)) {
                val fret = PitchNames.normalize(bass - OPEN_STRING_PITCHES[bassString])
                if (fret > 3) continue
                val newFrets = base.frets.copyOf()
                newFrets[bassString] = fret
                if (fret == 0) {
                    // 6현 개방 바로 옆 5현이 뮤트(-1)이면 스트로크 시 왼손 뮤트가 불가능하므로 제외한다.
                    if (firstSounded - bassString > 1) continue
                    adapted.add(GuitarVoicing(newFrets, base.fingers.copyOf()))
                    break
                }
                val pressed = (0 until 6).filter { newFrets[it] > 0 }
                if (pressed.size > 4) continue
                val minFret = pressed.minOf { newFrets[it] }
                val maxFret = pressed.maxOf { newFrets[it] }
                if (maxFret - minFret > 2) continue
                // 베이스 현과 멀리 떨어진 고음 현이 같은 프렛을 공유하면 손가락이 꼬이므로 제외한다(예: 6현 1프렛 + 2현 1프렛).
                if (pressed.any { it != bassString && newFrets[it] == fret && kotlin.math.abs(it - bassString) > 1 }) {
                    continue
                }
                // 낮은 프렛부터 1..4번 손가락을 단조 배치해 해부학적으로 불가능한 역순 운지를 방지한다.
                val newFingers = IntArray(6)
                val ordered = pressed.sortedWith(compareBy<Int> { newFrets[it] }.thenBy { it })
                ordered.forEachIndexed { idx, s -> newFingers[s] = idx + 1 }
                val bassFinger = newFingers[bassString]
                // 새끼손가락(4) 저음현 역교차, 약지(3)-중지(2) 역교차, 4손가락 중지(2)-검지(1) 교차를 차단한다.
                if (bassFinger == 4) continue
                if (bassFinger == 3 && pressed.any { it >= 3 && newFingers[it] == 2 }) continue
                if (bassFinger == 2 && pressed.size >= 4 && pressed.any { it >= 3 && newFingers[it] == 1 }) continue
                adapted.add(GuitarVoicing(newFrets, newFingers))
                break
            }
        }
        return adapted
    }

    private fun buildBaseVoicings(chord: ChordSymbol): List<GuitarVoicing> {
        val result = ArrayList<GuitarVoicing>()
        OPEN_LIBRARY[chord.root to chord.quality]?.let { result.addAll(it) }

        val templates = MOVABLE_SHAPES[chord.quality].orEmpty()
        val generated = templates.mapNotNull { shape ->
            val rawFret = PitchNames.normalize(chord.root - shape.rootStringPitch)
            // rawFret == 0: 오픈 코드 사전에 이미 같은 코드가 있으면 이 이동식 템플릿은 건너뛰고(12프렛 중복 방지),
            // 없을 때만 12프렛으로 생성한다. 그 외에는 rawFret(1..11)을 루트 프렛으로 쓴다.
            val fret = if (rawFret == 0) {
                if (result.isEmpty()) 12 else return@mapNotNull null
            } else {
                rawFret
            }
            val frets = IntArray(6) { s ->
                val off = shape.offsets[s]
                if (off < 0) -1 else fret + off
            }
            val maxFret = frets.filter { it > 0 }.maxOrNull() ?: fret
            if (maxFret > 15) return@mapNotNull null
            GuitarVoicing(
                frets = frets,
                fingers = shape.fingers.copyOf(),
                barreFret = shape.barreFrom?.let { fret },
                barreFromString = shape.barreFrom ?: 0,
                barreToString = shape.barreTo,
            )
        }.sortedBy { v -> v.frets.filter { it > 0 }.minOrNull() ?: 0 }

        for (voicing in generated) {
            if (result.none { it.frets.contentEquals(voicing.frets) }) {
                result.add(voicing)
            }
        }
        return result
    }
}
