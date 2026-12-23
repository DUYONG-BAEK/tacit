package kr.co.snail.tacitq.mobile.ai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kr.co.snail.tacitq.mobile.hmd.HmdHello

/**
 * 폰 상태 — 폰이 `/ws` 로 서버에 보내는 글자 메시지 `{"type":"status", …}` (2026-12-23, `server/API.md` §5.3).
 * 웹 화면이 폰과 같은 것(HMD 연결·배터리·카메라·규격·HMD 화면 등)을 보고, 서버는 [hmd] 의 고유 값(hmd_id)을 면 검사 기록에 남긴다.
 * 안드로이드를 모른다(단위 시험 대상). 보내는 때는 [AiDirectLink] — 값이 바뀌면 바로(0.5초 안), 안 바뀌어도 5초마다, 연결 직후.
 *
 * 영상 받음·보냄 장수([json] 의 received·sent)는 계속 바뀌므로 이 클래스(바뀜 비교)에 넣지 않고 보낼 때 붙인다.
 */
data class PhoneStatus(
    /** 폰 앱 버전 "0.3.0(4)" */
    val phoneApp: String,
    /** 기기 이름(모델 + ANDROID_ID 앞 6자리, 피드백 변경 기록과 같은 값) */
    val device: String,
    val station: String,
    val mode: String,
    /** HMD 결함 원 켜기 */
    val liveMarks: Boolean,
    /** HMD 화면(BLE) 연결 문구 — "HMD 연결됨" 등 */
    val hmdBle: String,
    val hmdConnected: Boolean,
    /** 붙은 HMD "이름(BLE 주소)" */
    val hmdPeer: String?,
    /** HMD 영상 받는 중 */
    val hmdVideo: Boolean,
    /** HMD HELLO 마지막 값 — 30초마다 다시 읽는다. null = 아직 못 받음 */
    val hmd: HmdHello?,
    /** 쪽지 규격 불일치 문구 (같으면 null) */
    val protocolMismatch: String?,
    /** HMD 에 보낸 마지막 화면 지시 (M-07 따라 그리기와 같은 값) */
    val hudScreen: String?,
    val hudFields: Map<String, String>,
    /** 진행 안내 (글자, 색) */
    val hint: Pair<String, String>?,
    /** 켜진 예외 띠 글자 */
    val overlay: String?,
    /** HMD 직전 검사 결과 칸 */
    val result: Result?,
    /** 확인을 기다리는 알림 창 문구 */
    val alerts: List<String>,
) {
    data class Result(val decision: String, val label: String?, val face: String?)

    fun json(received: Long, sent: Long): String = obj(
        "type" to str("status"),
        "v" to JsonPrimitive(VERSION),
        "phone" to obj("app" to str(phoneApp), "device" to str(device)),
        "settings" to obj("station" to str(station), "mode" to str(mode), "live_marks" to JsonPrimitive(liveMarks)),
        "hmd" to obj(
            "ble" to str(hmdBle), "connected" to JsonPrimitive(hmdConnected), "peer" to str(hmdPeer),
            "video" to JsonPrimitive(hmdVideo),
            "name" to str(hmd?.name), "id" to str(hmd?.id), "proto" to JsonPrimitive(hmd?.proto), "app" to str(hmd?.app),
            "camera" to str(hmd?.camera), "battery" to JsonPrimitive(hmd?.battery), "charging" to JsonPrimitive(hmd?.charging),
            "battery_low" to JsonPrimitive(hmd?.batteryLow ?: false), "video_url" to str(hmd?.videoUrl),
            "protocol_mismatch" to str(protocolMismatch),
        ),
        "hud" to obj(
            "screen" to str(hudScreen),
            "fields" to JsonObject(hudFields.mapValues { JsonPrimitive(it.value) }),
            "hint" to (hint?.let { (text, tone) -> obj("text" to str(text), "tone" to str(tone)) } ?: JsonNull),
            "overlay" to str(overlay),
            "result" to (result?.let { obj("decision" to str(it.decision), "label" to str(it.label), "face" to str(it.face)) } ?: JsonNull),
        ),
        "link" to obj("received" to JsonPrimitive(received), "sent" to JsonPrimitive(sent)),
        "alerts" to JsonArray(alerts.map { JsonPrimitive(it) }),
    ).toString()

    companion object {
        /** 메시지 모양 번호 — 필드를 바꾸면 올린다 (서버·웹은 모르는 필드를 무시한다) */
        const val VERSION = 1

        private fun str(v: String?): JsonElement = if (v == null) JsonNull else JsonPrimitive(v)
        private fun obj(vararg kv: Pair<String, JsonElement>) = JsonObject(mapOf(*kv))
    }
}
