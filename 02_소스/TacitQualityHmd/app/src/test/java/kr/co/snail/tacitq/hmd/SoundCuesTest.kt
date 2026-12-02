package kr.co.snail.tacitq.hmd

import kr.co.snail.tacitq.hmd.hud.Cue
import kr.co.snail.tacitq.hmd.hud.SoundCues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        assertNull(SoundCues.onResult("REVIEW"))
    }
}
