package com.bandmr.app.data

/**
 * AI 분리 믹서의 볼륨·원터치 뮤트(기억 볼륨)·솔로 상태.
 *
 * - [levelsPacked]는 DB([Song.stemGainsPacked])에 저장되는 실제 믹스 볼륨이다.
 * - [rememberedLevelsPacked]는 각 스템의 마지막 0% 초과 볼륨으로, 뮤트 해제나 0% 스템 솔로 시 복원된다.
 * - [soloMask]는 현재 솔로된 스템의 비트마스크다(복수 솔로 지원). 실제 재생·내보내기 게인은
 *   [effectiveLevelsPacked]로 계산해, 솔로 중에도 다른 스템의 원래 믹스 볼륨([levelsPacked])을 덮어쓰지 않는다.
 */
data class StemMixState(
    val levelsPacked: Long = Stem.DEFAULT_PACKED,
    val rememberedLevelsPacked: Long = initialRemembered(levelsPacked),
    val soloMask: Int = 0,
) {
    /** 현재 화면에 보이는 스템([visibleStems]) 기준으로 유효한 솔로 마스크. */
    fun activeSoloMask(visibleStems: List<Stem>): Int = soloMask and maskOf(visibleStems)

    /**
     * 재생 엔진과 믹스 내보내기에 전달할 실제 게인.
     * AI 분리 재생이 아니거나 활성 솔로가 없으면 [levelsPacked]를 그대로 반환한다.
     */
    fun effectiveLevelsPacked(visibleStems: List<Stem>, aiSeparated: Boolean): Long {
        if (!aiSeparated) return levelsPacked
        val activeSolo = activeSoloMask(visibleStems)
        if (activeSolo == 0) return levelsPacked
        var out = 0L
        Stem.entries.forEach { stem ->
            val p = if (activeSolo and stem.bit != 0) Stem.percentOf(levelsPacked, stem) else 0
            out = Stem.withPercent(out, stem, p)
        }
        return out
    }

    /**
     * 슬라이더 볼륨 변경.
     * 연속 드래그 중에는 [remember]=false로 호출해 80→5→2→1→0 드래그 시 1%가 기억 볼륨을
     * 덮어쓰지 않게 하고, 드래그가 끝난 시점에 [commitRemembered]로 비영 볼륨을 확정한다.
     */
    fun setLevel(stem: Stem, percent: Int, remember: Boolean = true): StemMixState {
        val clamped = percent.coerceIn(0, Stem.GAIN_FULL)
        val nextLevels = Stem.withPercent(levelsPacked, stem, clamped)
        val nextRemembered = if (remember && clamped > 0) {
            Stem.withPercent(rememberedLevelsPacked, stem, clamped)
        } else {
            rememberedLevelsPacked
        }
        return copy(levelsPacked = nextLevels, rememberedLevelsPacked = nextRemembered)
    }

    /** 현재 0% 초과 볼륨을 뮤트 복원용 기억 볼륨으로 확정한다(슬라이더 드래그 완료 시 호출). */
    fun commitRemembered(): StemMixState {
        var next = rememberedLevelsPacked
        Stem.entries.forEach { stem ->
            val p = Stem.percentOf(levelsPacked, stem)
            if (p > 0) next = Stem.withPercent(next, stem, p)
        }
        return if (next == rememberedLevelsPacked) this else copy(rememberedLevelsPacked = next)
    }

    /** AI OFF 체크박스 제거 토글. 제거 시 해당 스템의 솔로도 해제해 AI ON 복귀 때 무음 함정을 막는다. */
    fun setRemoved(stem: Stem, removed: Boolean): StemMixState =
        if (removed) {
            val current = Stem.percentOf(levelsPacked, stem)
            copy(
                levelsPacked = Stem.withPercent(levelsPacked, stem, 0),
                rememberedLevelsPacked = if (current > 0) {
                    Stem.withPercent(rememberedLevelsPacked, stem, current)
                } else {
                    rememberedLevelsPacked
                },
                soloMask = soloMask and stem.bit.inv(),
            )
        } else {
            setLevel(stem, Stem.GAIN_FULL, remember = true)
        }

    /**
     * 원터치 뮤트(M) 토글.
     * - 켜진 스템(>0%): 현재 볼륨을 기억하고 0%로 내린다. 솔로 중이었으면 솔로도 해제한다.
     * - 꺼진 스템(0%): 기억해 둔 볼륨(없으면 100%)으로 복원한다.
     */
    fun toggleMute(stem: Stem, visibleStems: List<Stem>): StemMixState {
        val current = Stem.percentOf(levelsPacked, stem)
        val activeSolo = activeSoloMask(visibleStems)
        return if (current > 0) {
            copy(
                levelsPacked = Stem.withPercent(levelsPacked, stem, 0),
                rememberedLevelsPacked = Stem.withPercent(rememberedLevelsPacked, stem, current),
                soloMask = activeSolo and stem.bit.inv(),
            )
        } else {
            val restored = Stem.percentOf(rememberedLevelsPacked, stem).takeIf { it > 0 } ?: Stem.GAIN_FULL
            copy(
                levelsPacked = Stem.withPercent(levelsPacked, stem, restored),
                rememberedLevelsPacked = Stem.withPercent(rememberedLevelsPacked, stem, restored),
                soloMask = activeSolo,
            )
        }
    }

    /**
     * 솔로(S) 토글 (복수 솔로 지원).
     * - 이미 솔로 중이면 해당 스템만 솔로 해제한다.
     * - 새로 솔로할 때 0%(뮤트) 상태였다면 기억된 볼륨(없으면 100%)으로 함께 복원한다.
     */
    fun toggleSolo(stem: Stem, visibleStems: List<Stem>): StemMixState {
        val activeSolo = activeSoloMask(visibleStems)
        if (activeSolo and stem.bit != 0) {
            return copy(soloMask = activeSolo and stem.bit.inv())
        }
        val nextSolo = activeSolo or stem.bit
        val current = Stem.percentOf(levelsPacked, stem)
        return if (current == 0) {
            val restored = Stem.percentOf(rememberedLevelsPacked, stem).takeIf { it > 0 } ?: Stem.GAIN_FULL
            copy(
                levelsPacked = Stem.withPercent(levelsPacked, stem, restored),
                rememberedLevelsPacked = Stem.withPercent(rememberedLevelsPacked, stem, restored),
                soloMask = nextSolo,
            )
        } else {
            copy(
                rememberedLevelsPacked = Stem.withPercent(rememberedLevelsPacked, stem, current),
                soloMask = nextSolo,
            )
        }
    }

    fun clearSolo(): StemMixState = if (soloMask == 0) this else copy(soloMask = 0)

    fun pruneSolo(visibleStems: List<Stem>): StemMixState {
        val pruned = activeSoloMask(visibleStems)
        return if (pruned == soloMask) this else copy(soloMask = pruned)
    }

    companion object {
        fun initialRemembered(levelsPacked: Long): Long {
            var remembered = 0L
            Stem.entries.forEach { stem ->
                val p = Stem.percentOf(levelsPacked, stem)
                remembered = Stem.withPercent(remembered, stem, if (p > 0) p else Stem.GAIN_FULL)
            }
            return remembered
        }

        /** DB 저장 볼륨을 기준으로 세션에 남아 있던 기억 볼륨·솔로를 안전하게 합쳐 복원한다. */
        fun restore(levelsPacked: Long, rememberedLevelsPacked: Long, soloMask: Int): StemMixState {
            var merged = 0L
            Stem.entries.forEach { stem ->
                val cur = Stem.percentOf(levelsPacked, stem)
                val rem = if (cur > 0) {
                    cur
                } else {
                    Stem.percentOf(rememberedLevelsPacked, stem).takeIf { it > 0 } ?: Stem.GAIN_FULL
                }
                merged = Stem.withPercent(merged, stem, rem)
            }
            return StemMixState(levelsPacked, merged, soloMask)
        }

        fun maskOf(stems: List<Stem>): Int {
            var mask = 0
            stems.forEach { mask = mask or it.bit }
            return mask
        }

        fun reset(): StemMixState = StemMixState(
            levelsPacked = Stem.DEFAULT_PACKED,
            rememberedLevelsPacked = Stem.DEFAULT_PACKED,
            soloMask = 0,
        )
    }
}
