package kr.co.snail.tacitq.mobile.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * AI 서버로 영상을 보내는 방식 — M-01 선택(2026-12-02). 안드로이드를 모른다(단위 시험 대상).
 *
 *  - [COMPRESSED] 압축: HMD JPEG 를 풀어 VP8 로 다시 압축해 WebRTC 로 → 게이트웨이(`:8080`, [AiEdgeLink])
 *  - [JPEG] 압축 안 함: HMD JPEG 를 그대로 WebSocket 으로 → 판정 서버 `/ws`(`:8000`, [AiDirectLink])
 *
 * 두 방식의 서버 메시지·조회 결과는 같다(A4_WEBRTC_API.md). 주소(포트)는 사용자가 넣고, 방식과 맞지 않으면
 * 시작 전 확인([mismatch])과 연결 중([offerError] · [wsHandshakeError] · [wsCloseError])에 고칠 문구를 알린다.
 */
object VideoTransport {
    const val COMPRESSED = "webrtc"
    const val JPEG = "jpeg"

    const val GATEWAY_PORT = 8080
    const val API_PORT = 8000

    fun label(t: String) = if (t == JPEG) "압축 안 함 (JPEG · 포트 $API_PORT)" else "압축 (WebRTC · 포트 $GATEWAY_PORT)"

    /** 주소가 가리키는 서버 프로그램 — `GET /openapi.json` 의 info.title (server gateway.py · api.py 의 FastAPI title) */
    enum class Server { GATEWAY, API, UNKNOWN }

    fun server(openApiJson: String): Server = try {
        when (Json.parseToJsonElement(openApiJson).jsonObject["info"]?.jsonObject?.get("title")?.jsonPrimitive?.content) {
            "A4 WebRTC gateway" -> Server.GATEWAY
            "Product defect inspection" -> Server.API
            else -> Server.UNKNOWN
        }
    } catch (e: Exception) {
        Server.UNKNOWN
    }

    /** 선택한 방식과 주소의 서버가 맞지 않으면 고칠 문구, 맞거나 모르면 null */
    fun mismatch(transport: String, server: Server, url: String): String? = when {
        transport == JPEG && server == Server.GATEWAY -> notApi(url)
        transport != JPEG && server == Server.API -> notGateway(url)
        else -> null
    }

    /** `POST /offer` 응답 — 404·405 는 판정 서버(`:8000`)에 붙은 것. 설정 오류 문구, 아니면 null */
    fun offerError(code: Int, url: String): String? = if (code == 404 || code == 405) notGateway(url) else null

    /** `/ws` 연결(WebSocket 핸드셰이크)이 HTTP 로 거절됨 — 게이트웨이(`:8080`)에는 `/ws` 가 없다(403·404) */
    fun wsHandshakeError(code: Int, url: String): String? = if (code == 403 || code == 404) notApi(url) else null

    /** `/ws` 가 연결을 닫음 — 4403·4422 는 설정 오류(다시 시도하지 않음) 문구, 그 밖은 null(다시 연결) */
    fun wsCloseError(code: Int): String? = when (code) {
        4403 -> "설정 오류 4403 — 스테이션이 서버에 등록돼 있지 않습니다(스테이션 확인)"
        4422 -> "설정 오류 4422 — 피드백 모드 값이 잘못됐습니다"
        else -> null
    }

    /** 서버가 응답하지 않을 때(연결 거부·시간 초과) — 첫 실패에 한 번 알린다 */
    fun noResponse(transport: String, url: String) =
        "AI 서버 응답 없음 ($url) — 주소·포트·Wi-Fi 를 확인하세요. " +
            (if (transport == JPEG) "'압축 안 함'은 포트 $API_PORT" else "'압축'은 포트 $GATEWAY_PORT")

    /** 판정 서버 WebSocket 주소 — http(s)://서버:8000 → ws(s)://서버:8000/ws?station=…&mode=… */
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

    private fun port(url: String): String = Regex(":(\\d+)").findAll(url.substringAfter("://")).lastOrNull()?.let { ":" + it.groupValues[1] } ?: ""

    private fun notApi(url: String) =
        "포트 확인: 이 주소(${port(url).ifEmpty { url }})는 WebRTC 게이트웨이입니다. '압축 안 함'은 판정 서버 포트($API_PORT)로 바꾸세요"

    private fun notGateway(url: String) =
        "포트 확인: 이 주소(${port(url).ifEmpty { url }})는 판정 서버입니다. '압축'은 게이트웨이 포트($GATEWAY_PORT)로 바꾸거나 '압축 안 함'을 선택하세요"
}
