package kr.co.snail.tacitq.hmd.hud

/**
 * 알림음 종류 — 5가지뿐이다. 다른 알림끼리 소리가 비슷하면 헷갈리므로, 뜻이 같은 상황은 같은 소리를 쓴다.
 *  - [START]   올라가는 두 음 = 검사가 돌아감 (검사 시작 · 연결 복구)
 *  - [STOP]    내려가는 두 음 = 검사가 멈춤 (교대 마감 · 연결 끊김 H-09). 어느 쪽인지는 화면(회색 대기 · 빨간 수동 판정)으로 구별
 *  - [FAIL]    부저 = 검사 결과 불합격
 *  - [PASS]    합격
 *  - [INSPECT] "삐빅" = 검사 중 (2026-12-04 — 바코드 스캐너 방식: 삐빅 = 검사 중, 조용함 = 제품이 안 잡힘)
 * [ms] 는 소리 길이(res/raw 파일을 잰 값) — 그동안 "삐빅"을 쉰다([InspectBeep]).
 */
enum class Cue(val ms: Long) { START(1_310), STOP(650), FAIL(1_100), PASS(300), INSPECT(250) }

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

/**
 * 검사 중 "삐빅" — 폰은 서버 판정(inspect)이 오는 동안 "<면> 검사 중" 안내(HINT tone INFO)를 0.4초마다 다시 보낸다.
 * 그 안내를 받을 때마다 낸다. HMD 가 스스로 타이머를 돌리지 않으므로 판정이 멈추면(영상 멈춤 · 서버 끊김 · BLE 끊김) 삐빅도 멈춘다.
 *  - 조준 화면(H-01)에서만. "제품을 비춰 주세요"(tone IDLE)는 소리 없음
 *  - 다른 소리(결과음 · 시작음 등)가 나는 동안은 쉰다 — 불합격 부저가 묻히지 않게
 *  - [MIN_GAP_MS] 안에 다시 오면(면이 바뀐 안내가 바로 뒤따름 등) 한 번만
 * now 는 단조 시계(SystemClock.elapsedRealtime) — 벽시계가 뒤로 가면(시간 동기화) 그만큼 삐빅이 멈추므로 쓰지 않는다(2026-12-08).
 * 안드로이드 없이 시험하는 순수 로직.
 */
class InspectBeep {
    private var quietUntil = 0L
    private var lastAt: Long? = null

    /** 안내를 받았을 때 — 삐빅을 낼지 */
    fun onHint(tone: String, screen: String?, now: Long): Boolean {
        if (tone != "INFO" || screen != "H-01" || now < quietUntil) return false
        lastAt?.let { if (now - it < MIN_GAP_MS) return false }
        lastAt = now
        return true
    }

    /** 다른 소리를 냈을 때 — 그 소리가 끝날 때까지 쉰다 */
    fun onPlayed(cue: Cue, now: Long) {
        if (cue != Cue.INSPECT) quietUntil = maxOf(quietUntil, now + cue.ms)
    }

    companion object {
        const val MIN_GAP_MS = 300L
    }
}
