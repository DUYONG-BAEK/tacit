package kr.co.snail.tacitq.mobile.ai

/**
 * AI 서버(엣지 서버의 프록시) 주소와 연결 응답 해석 — 안드로이드를 모른다(단위 시험 대상).
 * 앱은 주소 하나만 쓴다: 판정(`/ws`)과 조회(`/products` 등)를 프록시가 서버 안에서 나눠 넘긴다(server/API.md).
 */
object AiServer {
    const val PORT = 8000

    /** `/ws` 연결(WebSocket 핸드셰이크)이 HTTP 403·404 로 거절됨 — `/ws` 가 없는 주소. 설정 오류 문구, 아니면 null */
    fun wsHandshakeError(code: Int, url: String): String? =
        if (code == 403 || code == 404) "주소 확인: 이 주소($url)에는 판정 서버가 없습니다 — 엣지 서버 주소(포트 $PORT)로 바꾸세요" else null

    /** 다른 폰이 검사를 시작해 서버가 이 연결을 닫음 (새 연결 우선, 2026-12-23) — 다시 연결하지 않고 검사를 마감한다 */
    const val REPLACED = 4409

    /** `/ws` 가 연결을 닫음 — 4403·4422·4409 는 다시 시도하지 않는 문구, 그 밖은 null(다시 연결) */
    fun wsCloseError(code: Int): String? = when (code) {
        4403 -> "설정 오류 4403 — 스테이션이 서버에 등록돼 있지 않습니다(스테이션 확인)"
        4422 -> "설정 오류 4422 — 피드백 모드 값이 잘못됐습니다"
        REPLACED -> "다른 폰이 검사를 시작해 이 폰의 검사를 마감했습니다 — 이 폰으로 다시 하려면 검사 시작을 누르세요(그 폰의 검사가 마감됩니다)"
        else -> null
    }

    /** 서버가 응답하지 않을 때(연결 거부·시간 초과) — 첫 실패에 한 번 알린다 */
    fun noResponse(url: String) = "AI 서버 응답 없음 ($url) — 주소·포트($PORT)·Wi-Fi 를 확인하세요"

    /** 판정 WebSocket 주소 — http(s)://서버:8000 → ws(s)://서버:8000/ws?station=…&mode=… */
    fun wsUrl(baseUrl: String, station: String, mode: String): String {
        val base = baseUrl.trim().trimEnd('/')
        val ws = when {
            base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
            base.startsWith("http://") -> "ws://" + base.removePrefix("http://")
            else -> base
        }
        return "$ws/ws?station=${enc(station)}&mode=${enc(mode)}"
    }

    private fun enc(v: String) = java.net.URLEncoder.encode(v, "UTF-8")
}
