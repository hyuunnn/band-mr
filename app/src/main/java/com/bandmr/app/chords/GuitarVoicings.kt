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
            barreToString == other.barreToString
    }

    override fun hashCode(): Int {
        var result = frets.contentHashCode()
        result = 31 * result + fingers.contentHashCode()
        result = 31 * result + (barreFret ?: 0)
        result = 31 * result + barreFromString
        result = 31 * result + barreToString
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
            v(-1, 3, 0, 0, 1, 3, 0, 2, 0, 0, 1, 4),
        ),
        (0 to ChordQuality.SUS4) to listOf(
            v(-1, 3, 3, 0, 1, 1, 0, 3, 4, 0, 1, 1, barreFret = 1, barreFrom = 4, barreTo = 5),
        ),
        (0 to ChordQuality.AUG) to listOf(
            v(-1, 3, 2, 1, 1, 0, 0, 4, 3, 1, 2, 0),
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
            v(0, 3, 2, 1, 1, 0, 0, 4, 3, 1, 2, 0),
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
            v(3, 2, 0, 0, 0, 2, 3, 1, 0, 0, 0, 2),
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

    private val cache = HashMap<Int, List<GuitarVoicing>>()

    /** 해당 코드의 연주 가능한 6현 보이싱 목록(가장 치기 쉬운 순). */
    fun forChord(chord: ChordSymbol): List<GuitarVoicing> = synchronized(cache) {
        cache.getOrPut(chord.btcId) { buildVoicings(chord) }
    }

    private fun buildVoicings(chord: ChordSymbol): List<GuitarVoicing> {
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
