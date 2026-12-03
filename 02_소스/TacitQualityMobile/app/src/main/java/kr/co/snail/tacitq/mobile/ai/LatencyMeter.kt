package kr.co.snail.tacitq.mobile.ai

/**
 * 구간별 지연 — 통신 로그 5초 요약에 붙인다. 안드로이드·WebRTC 를 모른다(단위 시험 대상). 시각은 밖에서 넣는다.
 *
 * 폰이 WebRTC 에 넣은 k번째 장 ↔ 서버 inspect `seq` k 로 맞춘다. `seq` 는 이 연결에서 서버가 받은 순번(1부터,
 * 서버가 건너뛴 장도 번호를 차지함 — A4_WEBRTC_API.md §3.3)이므로, 연결마다 [reset] 하고 넣은 장을 1부터 센다.
 * WebRTC 가 장을 버리면(통신 로그 "넣음 > 인코딩"·손실) 그 뒤 순번이 밀려 지연이 버린 장 수 × 약 100ms(초당 10장) 만큼 크게 나온다.
 *
 *  - 폰 수신 → 판정 도착: 폰 시계만 쓴다. JPEG 풀기·VP8 압축·전송·서버 판정·데이터 채널.
 *  - HMD 촬영 → 폰 수신: HMD 시계(X-Captured-At)와 폰 시계의 차 — 두 기기 시계가 어긋난 만큼 틀린다.
 *    절대값보다 늘었다 줄었다 하는 것(HMD 송출 큐·Wi-Fi 막힘)을 본다.
 *  - 판정 도착 → HMD 표시(BLE)는 들어 있지 않다(LIVE 는 응답 없는 쓰기라 HMD 가 언제 그렸는지 모른다).
 */
class LatencyMeter(private val keep: Int = KEEP) {

    class Summary(
        val samples: Int,
        val judgeAvgMs: Long, val judgeMaxMs: Long,       // 폰 수신 → 판정 도착
        val hmdAvgMs: Long, val hmdMaxMs: Long,           // HMD 촬영 → 폰 수신(두 기기 시계 차 포함)
        val unmatched: Int,                               // 넣은 기록이 없는 seq(너무 오래됐거나 넣은 장보다 큰 순번)
    ) {
        fun line(): String =
            "지연(판정 ${samples}장): 폰 수신→판정 도착 평균 ${judgeAvgMs}ms·최대 ${judgeMaxMs}ms · " +
                "HMD 촬영→폰 수신 평균 ${hmdAvgMs}ms·최대 ${hmdMaxMs}ms(두 기기 시계 차 포함)" +
                if (unmatched > 0) " · 맞출 수 없는 순번 ${unmatched}개" else ""
    }

    private class Pushed(val capturedAt: Long, val receivedAt: Long)

    private val pushed = LinkedHashMap<Long, Pushed>()
    private var count = 0L
    private var n = 0
    private var judgeSum = 0L; private var judgeMax = 0L
    private var hmdSum = 0L; private var hmdMax = 0L
    private var unmatched = 0

    /** 새 연결 — 서버 순번이 1부터 다시 시작한다 */
    @Synchronized
    fun reset() {
        pushed.clear(); count = 0
        clearWindow()
    }

    /** 한 장을 WebRTC 에 넣음. [capturedAt] HMD 촬영 시각(HMD 시계), [receivedAt] 폰이 HMD 에서 받은 시각(폰 시계) */
    @Synchronized
    fun onPushed(capturedAt: Long, receivedAt: Long) {
        pushed[++count] = Pushed(capturedAt, receivedAt)
        if (pushed.size > keep) pushed.remove(pushed.keys.first())
    }

    /** 서버 inspect 도착 — [now] 폰 시계 */
    @Synchronized
    fun onInspect(seq: Long, now: Long) {
        val p = pushed[seq] ?: run { unmatched++; return }
        val judge = now - p.receivedAt
        val hmd = p.receivedAt - p.capturedAt
        n++
        judgeSum += judge; judgeMax = maxOf(judgeMax, judge)
        hmdSum += hmd; hmdMax = maxOf(hmdMax, hmd)
    }

    /** 지금까지 모은 것을 꺼내고 0 부터 다시 모은다. 모은 것이 없으면 null */
    @Synchronized
    fun take(): Summary? {
        if (n == 0 && unmatched == 0) return null
        val s = if (n == 0) Summary(0, 0, 0, 0, 0, unmatched)
        else Summary(n, judgeSum / n, judgeMax, hmdSum / n, hmdMax, unmatched)
        clearWindow()
        return s
    }

    private fun clearWindow() {
        n = 0; judgeSum = 0; judgeMax = 0; hmdSum = 0; hmdMax = 0; unmatched = 0
    }

    companion object {
        /** 넣은 장 기록 — 초당 10장 기준 30초. 판정이 이보다 늦으면 맞출 수 없음으로 센다 */
        const val KEEP = 300
    }
}
