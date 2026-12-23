package kr.co.snail.tacitq.mobile.ai

import kotlinx.coroutines.flow.StateFlow
import kr.co.snail.tacitq.mobile.relay.StreamRelay

/**
 * AI 서버 연결 — 구현은 [AiDirectLink](JPEG 를 WebSocket 으로).
 */
interface AiLink {
    /** M-01·M-07 표시용 상태 */
    val status: StateFlow<StreamRelay.Status>

    /** HMD 프레임 한 장 — 어느 스레드에서 불러도 된다 */
    fun offer(hmdSeq: Long, capturedAt: Long, data: ByteArray, codec: String = "jpeg", key: Boolean = true)

    /** 취소될 때까지 연결·재연결·영상 보내기를 돌린다 */
    suspend fun run()

    /** 폰 상태 — 서버(웹 화면)에 보낼 마지막 값. 어느 스레드에서 불러도 된다 (2026-12-23) */
    fun updateStatus(status: PhoneStatus)
}
