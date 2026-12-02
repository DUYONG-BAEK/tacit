package kr.co.snail.tacitq.hmd.hud

/**
 * 알림음 종류 — 4가지뿐이다. 다른 알림끼리 소리가 비슷하면 헷갈리므로, 뜻이 같은 상황은 같은 소리를 쓴다.
 *  - [START] 올라가는 두 음 = 검사가 돌아감 (검사 시작 · 연결 복구)
 *  - [STOP]  내려가는 두 음 = 검사가 멈춤 (교대 마감 · 연결 끊김 H-09). 어느 쪽인지는 화면(회색 대기 · 빨간 수동 판정)으로 구별
 *  - [FAIL]  부저 = 검사 결과 불합격
 *  - [PASS]  합격
 */
enum class Cue { START, STOP, FAIL, PASS }

/** 언제 어떤 소리를 낼지 — 안드로이드 없이 시험하는 순수 로직([LiveHold]·[ShowGate] 와 같은 방식) */
object SoundCues {

    /** 검사가 돌고 있지 않은 화면 — 연결 대기 · 대기 · 수동 판정(폰 끊김) */
    private val notRunning = setOf("WAIT", "IDLE", "H-09")

    /**
     * 화면이 [prev] → [next] 로 바뀔 때. 같은 화면을 다시 그리거나(안내·재전송) 판정 화면 → 조준 화면은 소리 없음.
     * 정상 마감 뒤 끊김은 H-09 가 아니라 연결 대기로 가므로 멈춤 소리는 한 번만 난다.
     */
    fun onScreen(prev: String?, next: String): Cue? = when {
        next == "H-01" && prev in notRunning -> Cue.START
        next in setOf("IDLE", "H-09") && prev != null && prev !in notRunning -> Cue.STOP
        else -> null
    }

    /** 검사 결과(RESULT d) — PASS · FAIL 외의 값은 소리 없음 */
    fun onResult(d: String): Cue? = when (d) {
        "FAIL" -> Cue.FAIL
        "PASS" -> Cue.PASS
        else -> null
    }
}
