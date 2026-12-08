package kr.co.snail.tacitq.mobile.core

import kotlinx.serialization.Serializable

/**
 * 상태 기계의 출력 — "할 일 목록". 상태 기계는 이 목록을 만들 뿐,
 * 실제 부작용(화면 전송·진동·타이머)은 서비스 층이 실행한다.
 * 이렇게 분리해야 상태 기계가 순수 함수로 남고 장비 없이 시험된다.
 */
sealed interface Effect {
    data class ShowScreen(val command: ShowCommand) : Effect      // → C4 HmdRenderer (BLE SHOW)
    data class Vibrate(val times: Int) : Effect                   // Navigator 520 에 햅틱 없음 → 모바일이 담당
    data class StartTimer(val key: String, val millis: Long, val partId: String?) : Effect
    data class CancelTimer(val key: String) : Effect
}

/**
 * HMD 로 보낼 "쪽지"(BLE SHOW) — 구조설계서 §3 "화면별 fields 명세".
 * 상태 기계는 화면과 내용을 정하고, seq 번호는 C4 HmdRenderer 가 전송 시 채운다.
 * fields 는 화면(H-01~H-09)별 계약서에 맞춘 문자열 맵이다.
 */
@Serializable
data class ShowCommand(
    val screen: String,                          // "H-01" ~ "H-09" · "OVERLAY"
    val ttlMs: Long = 0,                          // 0 = 수동 소거, >0 = 자동 소거
    val vibrate: Int = 0,
    val fields: Map<String, String> = emptyMap(),
    val seq: Long = 0,                            // 렌더러가 채움
)
