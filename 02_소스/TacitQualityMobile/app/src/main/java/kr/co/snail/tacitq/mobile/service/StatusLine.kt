package kr.co.snail.tacitq.mobile.service

/**
 * 폰 알림줄 한 줄 — 검사 중에는 실제 연결 상태로 만든다(2026-12-04). 앱을 열지 않고 알림줄에서 확인하는 용도다.
 * 상태 기계 모드로 만들던 때는 HMD 화면 지시 ACK 가 한 번 실패하면(OFFLINE) HMD 가 다시 붙어도
 * '연결 끊김 — 육안 검사 모드'가 교대 끝까지 남았고, HMD 영상이 끊겨도 '정상'으로 보였다.
 *
 *   "ST-02 · 37건 · 정상" / "ST-02 · 37건 · 끊김: HMD 영상, AI 서버" / "ST-02 · 37건 · AI 서버 설정 오류"
 */
internal fun statusLine(
    running: Boolean, station: String, done: Int,
    edgeConnected: Boolean, edgeConfigError: Boolean, hmdBle: Boolean, hmdVideo: Boolean,
): String {
    if (!running) return "검사 대기 중"
    val down = listOfNotNull(
        "HMD 화면".takeUnless { hmdBle },
        "HMD 영상".takeUnless { hmdVideo },
        "AI 서버".takeUnless { edgeConnected || edgeConfigError },
    )
    val problems = listOfNotNull(
        "AI 서버 설정 오류".takeIf { edgeConfigError && !edgeConnected },
        down.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = "끊김: "),
    )
    return "$station · ${done}건 · " + problems.joinToString(" · ").ifEmpty { "정상" }
}
