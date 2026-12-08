package kr.co.snail.tacitq.mobile.ai

import kotlinx.coroutines.flow.StateFlow
import kr.co.snail.tacitq.mobile.relay.StreamRelay

/**
 * AI 서버 연결 — 압축(WebRTC, [AiEdgeLink])과 압축 안 함(JPEG, [AiDirectLink])이 같은 모양으로 붙는다([VideoTransport]).
 * 서버 메시지 처리([AiFlow])·재연결 간격([Reconnect])·지연 측정([LatencyMeter])·통신 로그([LinkLog])는 두 연결이 같다.
 */
interface AiLink {
    /** M-01·M-07 표시용 상태 */
    val status: StateFlow<StreamRelay.Status>

    /** HMD 프레임 한 장 — 어느 스레드에서 불러도 된다 */
    fun offer(hmdSeq: Long, capturedAt: Long, data: ByteArray, codec: String = "jpeg", key: Boolean = true)

    /** 취소될 때까지 연결·재연결·영상 보내기를 돌린다 */
    suspend fun run()
}
