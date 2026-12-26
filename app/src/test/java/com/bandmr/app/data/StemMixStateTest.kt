package com.bandmr.app.data

import com.bandmr.app.separation.StemLayout
import org.junit.Assert.assertEquals
import org.junit.Test

class StemMixStateTest {
    private val sixStems = StemLayout.SIX.displayStems
    private val fourStems = StemLayout.FOUR.displayStems

    @Test
    fun `뮤트 토글은 기존 볼륨을 기억했다가 해제 시 복원한다`() {
        var state = StemMixState()
            .setLevel(Stem.GUITAR, 72)
            .setLevel(Stem.BASS, 85)

        state = state.toggleMute(Stem.GUITAR, sixStems)
        assertEquals(0, Stem.percentOf(state.levelsPacked, Stem.GUITAR))
        assertEquals(85, Stem.percentOf(state.levelsPacked, Stem.BASS))
        assertEquals(72, Stem.percentOf(state.rememberedLevelsPacked, Stem.GUITAR))

        state = state.toggleMute(Stem.GUITAR, sixStems)
        assertEquals(72, Stem.percentOf(state.levelsPacked, Stem.GUITAR))
        assertEquals(85, Stem.percentOf(state.levelsPacked, Stem.BASS))
    }

    @Test
    fun `처음부터 0퍼센트로 저장된 스템을 뮤트 해제하면 100퍼센트로 복원한다`() {
        val savedMuted = Stem.withPercent(Stem.DEFAULT_PACKED, Stem.VOCAL, 0)
        val initial = StemMixState(levelsPacked = savedMuted)
        val unmuted = initial.toggleMute(Stem.VOCAL, sixStems)
        assertEquals(Stem.GAIN_FULL, Stem.percentOf(unmuted.levelsPacked, Stem.VOCAL))
    }

    @Test
    fun `슬라이더를 연속 드래그해 0까지 내려도 직전 확정 볼륨을 기억해 복원한다`() {
        var state = StemMixState()
            .setLevel(Stem.DRUMS, 80, remember = false)
            .commitRemembered()
        // 연속 드래그(80 -> 40 -> 5 -> 2 -> 1 -> 0) 중 중간 틱이 기억 볼륨을 1%로 덮어쓰지 않는다.
        for (tick in listOf(40, 5, 2, 1, 0)) {
            state = state.setLevel(Stem.DRUMS, tick, remember = false)
        }
        state = state.commitRemembered()
        assertEquals(0, Stem.percentOf(state.levelsPacked, Stem.DRUMS))

        state = state.toggleMute(Stem.DRUMS, sixStems)
        assertEquals(80, Stem.percentOf(state.levelsPacked, Stem.DRUMS))
    }

    @Test
    fun `AI OFF 체크박스로 제거하면 해당 스템 솔로도 해제돼 AI ON 복귀 시 무음에 갇히지 않는다`() {
        val soloVocal = StemMixState()
            .setLevel(Stem.VOCAL, 90)
            .toggleSolo(Stem.VOCAL, sixStems)
        val removedInAiOff = soloVocal.setRemoved(Stem.VOCAL, removed = true)

        assertEquals(0, removedInAiOff.soloMask)
        assertEquals(0, Stem.percentOf(removedInAiOff.levelsPacked, Stem.VOCAL))
        assertEquals(90, Stem.percentOf(removedInAiOff.rememberedLevelsPacked, Stem.VOCAL))
        val effectiveInAiOn = removedInAiOff.effectiveLevelsPacked(sixStems, aiSeparated = true)
        assertEquals(0, Stem.percentOf(effectiveInAiOn, Stem.VOCAL))
        assertEquals(Stem.GAIN_FULL, Stem.percentOf(effectiveInAiOn, Stem.DRUMS))
    }

    @Test
    fun `솔로는 다른 스템 저장 볼륨을 보존하면서 솔로 스템만 유효 게인으로 출력한다`() {
        val custom = StemMixState()
            .setLevel(Stem.VOCAL, 30)
            .setLevel(Stem.DRUMS, 90)
            .setLevel(Stem.BASS, 80)
            .setLevel(Stem.GUITAR, 75)

        val soloGuitar = custom.toggleSolo(Stem.GUITAR, sixStems)
        // 저장용 levelsPacked는 훼손되지 않는다.
        assertEquals(custom.levelsPacked, soloGuitar.levelsPacked)

        val effective = soloGuitar.effectiveLevelsPacked(sixStems, aiSeparated = true)
        assertEquals(75, Stem.percentOf(effective, Stem.GUITAR))
        assertEquals(0, Stem.percentOf(effective, Stem.VOCAL))
        assertEquals(0, Stem.percentOf(effective, Stem.DRUMS))
        assertEquals(0, Stem.percentOf(effective, Stem.BASS))
        assertEquals(0, Stem.percentOf(effective, Stem.PIANO))
        assertEquals(0, Stem.percentOf(effective, Stem.OTHER))

        // 솔로를 끄면 원래 믹스가 그대로 돌아온다.
        val unsolo = soloGuitar.toggleSolo(Stem.GUITAR, sixStems)
        assertEquals(0, unsolo.soloMask)
        assertEquals(custom.levelsPacked, unsolo.effectiveLevelsPacked(sixStems, aiSeparated = true))
    }

    @Test
    fun `복수 솔로는 선택한 스템들만 함께 재생하고 개별 해제와 일괄 해제를 지원한다`() {
        var state = StemMixState()
            .setLevel(Stem.DRUMS, 95)
            .setLevel(Stem.BASS, 88)
            .toggleSolo(Stem.DRUMS, sixStems)
            .toggleSolo(Stem.BASS, sixStems)

        val both = state.effectiveLevelsPacked(sixStems, aiSeparated = true)
        assertEquals(95, Stem.percentOf(both, Stem.DRUMS))
        assertEquals(88, Stem.percentOf(both, Stem.BASS))
        assertEquals(0, Stem.percentOf(both, Stem.VOCAL))
        assertEquals(0, Stem.percentOf(both, Stem.GUITAR))

        state = state.toggleSolo(Stem.DRUMS, sixStems)
        val bassOnly = state.effectiveLevelsPacked(sixStems, aiSeparated = true)
        assertEquals(0, Stem.percentOf(bassOnly, Stem.DRUMS))
        assertEquals(88, Stem.percentOf(bassOnly, Stem.BASS))

        val cleared = state.clearSolo()
        assertEquals(0, cleared.soloMask)
        assertEquals(95, Stem.percentOf(cleared.effectiveLevelsPacked(sixStems, aiSeparated = true), Stem.DRUMS))
    }

    @Test
    fun `뮤트된 스템을 솔로하면 기억된 볼륨으로 함께 복원돼 바로 들린다`() {
        val mutedGuitar = StemMixState()
            .setLevel(Stem.GUITAR, 68)
            .toggleMute(Stem.GUITAR, sixStems)
        assertEquals(0, Stem.percentOf(mutedGuitar.levelsPacked, Stem.GUITAR))

        val soloed = mutedGuitar.toggleSolo(Stem.GUITAR, sixStems)
        assertEquals(68, Stem.percentOf(soloed.levelsPacked, Stem.GUITAR))
        val effective = soloed.effectiveLevelsPacked(sixStems, aiSeparated = true)
        assertEquals(68, Stem.percentOf(effective, Stem.GUITAR))
        assertEquals(0, Stem.percentOf(effective, Stem.DRUMS))
    }

    @Test
    fun `솔로 중인 스템을 뮤트하면 솔로도 해제되고 0퍼센트가 된다`() {
        val soloGuitar = StemMixState()
            .setLevel(Stem.GUITAR, 82)
            .toggleSolo(Stem.GUITAR, sixStems)

        val muted = soloGuitar.toggleMute(Stem.GUITAR, sixStems)
        assertEquals(0, muted.soloMask)
        assertEquals(0, Stem.percentOf(muted.levelsPacked, Stem.GUITAR))
        assertEquals(82, Stem.percentOf(muted.rememberedLevelsPacked, Stem.GUITAR))
        // 단독 솔로였으므로 뮤트 시 나머지 스템이 다시 들리는 MR 상태로 전환된다.
        val effective = muted.effectiveLevelsPacked(sixStems, aiSeparated = true)
        assertEquals(0, Stem.percentOf(effective, Stem.GUITAR))
        assertEquals(Stem.GAIN_FULL, Stem.percentOf(effective, Stem.DRUMS))
    }

    @Test
    fun `AI OFF 모드와 4스템 전환에서는 숨겨진 솔로가 전체를 음소거하지 않는다`() {
        val soloGuitar = StemMixState()
            .setLevel(Stem.VOCAL, 40)
            .toggleSolo(Stem.GUITAR, sixStems)

        // AI OFF는 솔로에 영향받지 않는다.
        assertEquals(soloGuitar.levelsPacked, soloGuitar.effectiveLevelsPacked(sixStems, aiSeparated = false))

        // 6스템에서 4스템으로 재분리되면 guitar 솔로는 무효화되어 4스템 믹스가 정상 재생된다.
        assertEquals(0, soloGuitar.activeSoloMask(fourStems))
        assertEquals(soloGuitar.levelsPacked, soloGuitar.effectiveLevelsPacked(fourStems, aiSeparated = true))

        val pruned = soloGuitar.pruneSolo(fourStems)
        assertEquals(0, pruned.soloMask)
    }

    @Test
    fun `세션 복원은 현재 비영 볼륨을 우선하고 0퍼센트 스템만 기억 볼륨을 이어받는다`() {
        val savedLevels = Stem.withPercent(Stem.withPercent(Stem.DEFAULT_PACKED, Stem.VOCAL, 0), Stem.BASS, 77)
        val sessionRemembered = Stem.withPercent(Stem.withPercent(Stem.DEFAULT_PACKED, Stem.VOCAL, 55), Stem.BASS, 99)

        val restored = StemMixState.restore(
            levelsPacked = savedLevels,
            rememberedLevelsPacked = sessionRemembered,
            soloMask = Stem.DRUMS.bit,
        )
        assertEquals(55, Stem.percentOf(restored.rememberedLevelsPacked, Stem.VOCAL))
        assertEquals(77, Stem.percentOf(restored.rememberedLevelsPacked, Stem.BASS))
        assertEquals(Stem.DRUMS.bit, restored.soloMask)
    }

    @Test
    fun `초기화는 모든 볼륨을 100으로 돌리고 솔로와 기억 볼륨도 초기화한다`() {
        val reset = StemMixState.reset()
        assertEquals(Stem.DEFAULT_PACKED, reset.levelsPacked)
        assertEquals(Stem.DEFAULT_PACKED, reset.rememberedLevelsPacked)
        assertEquals(0, reset.soloMask)
    }

    @Test
    fun `솔로 중인 스템을 0퍼센트로 드래그해도 솔로가 유지되고 뮤트 해제로 복원되거나 솔로 해제로 빠져나온다`() {
        val soloMuted = StemMixState()
            .setLevel(Stem.GUITAR, 74)
            .toggleSolo(Stem.GUITAR, sixStems)
            .setLevel(Stem.GUITAR, 0, remember = false)
            .commitRemembered()

        assertEquals(Stem.GUITAR.bit, soloMuted.soloMask)
        assertEquals(0, Stem.percentOf(soloMuted.levelsPacked, Stem.GUITAR))
        assertEquals(0L, soloMuted.effectiveLevelsPacked(sixStems, aiSeparated = true))

        val unmuted = soloMuted.toggleMute(Stem.GUITAR, sixStems)
        assertEquals(Stem.GUITAR.bit, unmuted.soloMask)
        assertEquals(74, Stem.percentOf(unmuted.levelsPacked, Stem.GUITAR))
        assertEquals(74, Stem.percentOf(unmuted.effectiveLevelsPacked(sixStems, aiSeparated = true), Stem.GUITAR))

        val unsoloed = soloMuted.toggleSolo(Stem.GUITAR, sixStems)
        assertEquals(0, unsoloed.soloMask)
        assertEquals(0, Stem.percentOf(unsoloed.levelsPacked, Stem.GUITAR))
        assertEquals(Stem.GAIN_FULL, Stem.percentOf(unsoloed.effectiveLevelsPacked(sixStems, aiSeparated = true), Stem.DRUMS))
    }

    @Test
    fun `다른 스템이 솔로 중일 때 비솔로 스템을 뮤트하거나 해제해도 솔로 상태는 유지된다`() {
        val drumsSolo = StemMixState()
            .setLevel(Stem.GUITAR, 65)
            .toggleSolo(Stem.DRUMS, sixStems)

        val guitarMuted = drumsSolo.toggleMute(Stem.GUITAR, sixStems)
        assertEquals(Stem.DRUMS.bit, guitarMuted.soloMask)
        assertEquals(0, Stem.percentOf(guitarMuted.levelsPacked, Stem.GUITAR))
        assertEquals(65, Stem.percentOf(guitarMuted.rememberedLevelsPacked, Stem.GUITAR))

        val guitarRestored = guitarMuted.toggleMute(Stem.GUITAR, sixStems)
        assertEquals(Stem.DRUMS.bit, guitarRestored.soloMask)
        assertEquals(65, Stem.percentOf(guitarRestored.levelsPacked, Stem.GUITAR))
    }

    @Test
    fun `처음부터 0퍼센트로 저장된 스템을 솔로하면 100퍼센트로 복원해 들려준다`() {
        val savedMuted = StemMixState(levelsPacked = Stem.withPercent(Stem.DEFAULT_PACKED, Stem.VOCAL, 0))
        val soloed = savedMuted.toggleSolo(Stem.VOCAL, sixStems)

        assertEquals(Stem.VOCAL.bit, soloed.soloMask)
        assertEquals(Stem.GAIN_FULL, Stem.percentOf(soloed.levelsPacked, Stem.VOCAL))
        assertEquals(Stem.GAIN_FULL, Stem.percentOf(soloed.effectiveLevelsPacked(sixStems, aiSeparated = true), Stem.VOCAL))
        assertEquals(0, Stem.percentOf(soloed.effectiveLevelsPacked(sixStems, aiSeparated = true), Stem.DRUMS))
    }

    @Test
    fun `AI OFF 체크 해제는 해당 스템의 볼륨과 기억 볼륨을 100퍼센트로 되돌린다`() {
        val restored = StemMixState()
            .setLevel(Stem.VOCAL, 70)
            .setRemoved(Stem.VOCAL, removed = true)
            .setRemoved(Stem.VOCAL, removed = false)

        assertEquals(Stem.GAIN_FULL, Stem.percentOf(restored.levelsPacked, Stem.VOCAL))
        assertEquals(Stem.GAIN_FULL, Stem.percentOf(restored.rememberedLevelsPacked, Stem.VOCAL))
    }
}
