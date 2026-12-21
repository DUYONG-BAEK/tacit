package kr.co.snail.tacitq.hmd

import kr.co.snail.tacitq.hmd.hud.Cue
import kr.co.snail.tacitq.hmd.hud.InspectBeep
import kr.co.snail.tacitq.hmd.hud.SoundCues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 알림음 — 언제 어떤 소리를 내는지 */
class SoundCuesTest {

    /** 화면이 차례로 바뀔 때 난 소리들 */
    private fun cues(vararg screens: String): List<Cue> {
        var prev: String? = null
        return screens.mapNotNull { next -> SoundCues.onScreen(prev, next).also { prev = next } }
    }

    @Test fun `검사 시작 - 연결 대기에서 조준 화면으로 가면 시작음`() {
        assertEquals(listOf(Cue.START), cues("WAIT", "H-01"))
        assertEquals(Cue.START, SoundCues.onScreen("IDLE", "H-01"))
    }

    @Test fun `교대 마감 - 조준 화면에서 대기로 가면 멈춤음, 뒤이은 연결 대기는 소리 없음`() {
        assertEquals(listOf(Cue.START, Cue.STOP), cues("WAIT", "H-01", "IDLE", "WAIT"))
    }

    @Test fun `연결 끊김과 복구 - H-09 로 가면 멈춤음, 조준 화면으로 돌아오면 시작음`() {
        assertEquals(listOf(Cue.START, Cue.STOP, Cue.START), cues("WAIT", "H-01", "H-09", "H-01"))
    }

    @Test fun `같은 화면을 다시 그리거나 판정 화면에서 돌아오면 소리 없음`() {
        assertNull(SoundCues.onScreen("H-01", "H-01"))       // 진행 안내 · 재연결 때 다시 보낸 조준 화면
        assertNull(SoundCues.onScreen("H-03", "H-01"))       // 판정 화면 ttl · 버튼 → 조준 화면
        assertNull(SoundCues.onScreen("H-09", "H-09"))
    }

    @Test fun `검사가 돌지 않던 화면에서 H-09 나 대기로 가면 소리 없음`() {
        assertNull(SoundCues.onScreen("WAIT", "H-09"))       // 연결만 됐다가 검사 시작 전에 끊김
        assertNull(SoundCues.onScreen("H-09", "IDLE"))
        assertNull(SoundCues.onScreen(null, "WAIT"))         // 앱 시작
    }

    @Test fun `검사 결과 - 불합격은 부저, 합격은 합격음, 모르는 값은 소리 없음`() {
        assertEquals(Cue.FAIL, SoundCues.onResult("FAIL"))
        assertEquals(Cue.PASS, SoundCues.onResult("PASS"))
        assertNull(SoundCues.onResult("UNKNOWN"))
    }

    @Test fun `검사 중 안내마다 삐빅 - 조준 화면의 INFO 만`() {
        val b = InspectBeep()
        assertTrue(b.onHint("INFO", "H-01", 1_000))
        assertTrue(b.onHint("INFO", "H-01", 1_400))
        assertFalse(b.onHint("IDLE", "H-01", 1_800))          // 제품을 비춰 주세요
        assertFalse(b.onHint("INFO", "H-09", 2_200))          // 수동 판정 화면
        assertFalse(b.onHint("INFO", "WAIT", 2_600))
    }

    @Test fun `바로 뒤따르는 안내는 한 번만 - 면이 바뀐 안내`() {
        val b = InspectBeep()
        assertTrue(b.onHint("INFO", "H-01", 1_000))
        assertFalse(b.onHint("INFO", "H-01", 1_100))          // 0.1초 뒤 "측면 검사 중"
        assertTrue(b.onHint("INFO", "H-01", 1_300))
    }

    @Test fun `결과음이 나는 동안은 쉰다 - 합격 0점3초 불합격 1점1초`() {
        val b = InspectBeep()
        b.onPlayed(Cue.PASS, 1_000)
        assertFalse(b.onHint("INFO", "H-01", 1_200))
        assertTrue(b.onHint("INFO", "H-01", 1_300))
        b.onPlayed(Cue.FAIL, 2_000)
        assertFalse(b.onHint("INFO", "H-01", 2_400))
        assertFalse(b.onHint("INFO", "H-01", 2_800))
        assertTrue(b.onHint("INFO", "H-01", 3_100))
        b.onPlayed(Cue.INSPECT, 3_100)                       // 삐빅 자신은 쉬게 하지 않는다
        assertTrue(b.onHint("INFO", "H-01", 3_500))
    }

    @Test fun `제품을 계속 비출 때 - 삐빅 삐빅 띵 삐빅 삐빅 부저 - 띵이 끝나면 바로 다시`() {
        val b = InspectBeep()
        val heard = mutableListOf<String>()
        // 폰: 0.4초마다 안내, 결과는 0.9초 · 1.8초에
        val events = (0..4).map { it * 400L to "hint" } + listOf(900L to "PASS", 1_800L to "FAIL")
        for ((t, e) in events.sortedBy { it.first }) when (e) {
            "hint" -> if (b.onHint("INFO", "H-01", t)) heard += "삐빅@$t"
            else -> { val c = Cue.valueOf(e); b.onPlayed(c, t); heard += "$e@$t" }
        }
        assertEquals(listOf("삐빅@0", "삐빅@400", "삐빅@800", "PASS@900", "삐빅@1200", "삐빅@1600", "FAIL@1800"), heard)
    }
}
