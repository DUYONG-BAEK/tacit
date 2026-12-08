package kr.co.snail.tacitq.mobile.core

/**
 * 화면 쪽지(ShowCommand) 공장 — 구조설계서 §3 "화면별 fields 명세"를 코드로 옮긴 계약서.
 * 화면 번호와 ttl 은 여기 한 곳에서만 정한다. 지금 흐름이 보내는 화면은 H-01 조준·대기와 OVERLAY 뿐이다
 * (H-02 합격·H-03 불합격은 남아 있지만 2026-11-03 규격부터 보내지 않는다).
 * (2026-12-02: 제스처·라인 정지 흐름과 함께 H-04~H-08 화면 쪽지를 지웠다. H-09 는 HMD 가 스스로 띄운다)
 * fields 값이 비면 HMD 팀과 통합 시점에 반드시 어긋나므로, 설계서의 필수 필드를 채워 둔다.
 */
object Screens {

    /**
     * H-01 조준 가이드 — 검사 대기 기본 화면. 2026-11-03: 처리 건수·면 수·프레임 목표는 HMD 에 보내지 않는다
     * (처리 건수는 폰 M-05). 인자는 호출처를 그대로 두려고 남겼다.
     * 2026-11-11: 품번 대신 스테이션 — HMD 는 `part_no` 글자를 왼쪽 위에 그대로 그리므로 키 이름은 HMD 앱과 맞춰 둔다.
     */
    @Suppress("UNUSED_PARAMETER")
    fun guide(station: String, doneCnt: Int, profile: Profile) = ShowCommand(
        screen = "H-01",
        ttlMs = 0,
        fields = mapOf("part_no" to station),
    )

    /** 대기 배너 — INIT·READY·CLOSED */
    fun idle() = ShowCommand(screen = "H-01", ttlMs = 0, fields = mapOf("state" to "IDLE"))

    /** H-02 합격 — ttl>0 이면 자동 소거(R01), ttl=0 이면 표본 확인 요구(R02) */
    fun pass(e: Event.JudgeResult, ttl: Long) = ShowCommand(
        screen = "H-02",
        ttlMs = ttl,
        fields = mapOf(
            "part_id" to e.partId,
            "confidence" to e.confidence.toString(),
            "action_text" to actionText(ttl),
        ),
    )

    /** 판정 화면 아래 안내 — 자동이면 몇 초 뒤 카메라, 수동이면 버튼 */
    private fun actionText(ttl: Long) =
        if (ttl > 0) "%.1f초 뒤 카메라 · 버튼 = 바로".format(ttl / 1000.0).replace(".0초", "초") else "버튼을 누르면 카메라로"

    /** H-03 불합격 — ttl 뒤 조준 화면으로(0 = 확인까지 유지) */
    fun fail(e: Event.JudgeResult, ttl: Long = 0) = ShowCommand(
        screen = "H-03",
        ttlMs = ttl,
        vibrate = 3,
        fields = mapOf(
            "part_id" to e.partId,
            "severity" to (e.severity ?: ""),
            "evidence" to e.evidence,
            "frame_ref" to (e.frameRef ?: ""),
            "bbox" to (e.bbox?.joinToString(",") ?: ""),
            "action_text" to actionText(ttl),
        ),
    )

    /** OVERLAY 켜기 — Edge 지연 등 예외 스트립(R17). SHOW 가 아닌 OVERLAY 메시지로 나간다. */
    fun overlay(text: String) = ShowCommand(
        screen = "OVERLAY",
        fields = mapOf("type" to "NET", "text" to text, "on" to "true"),
    )

    /** OVERLAY 끄기 — 복구(R18) */
    fun overlayOff() = ShowCommand(
        screen = "OVERLAY",
        fields = mapOf("type" to "NET", "on" to "false"),
    )
}
