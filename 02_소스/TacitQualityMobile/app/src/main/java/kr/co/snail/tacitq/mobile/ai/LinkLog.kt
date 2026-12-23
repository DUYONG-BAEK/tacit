package kr.co.snail.tacitq.mobile.ai

import kr.co.snail.tacitq.mobile.log.CommLog
import kr.co.snail.tacitq.mobile.log.CommLog.Ch.AI
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * AI 서버 연결([AiDirectLink])의 통신 로그.
 *
 *  - 5초 요약: "최근 5초: HMD 영상 n장 받음 · HMD 순번 빠짐 n장 · 서버로 n장 보냄 · 서버 메시지 inspect · searching · product_end"
 *    + 연결마다의 [summary] detail. HMD 순번 빠짐 = HMD 가 만들었지만 폰에 오지 못한 장([HmdSeqGap], 2026-12-03)
 *    (보낸 KB·Mbps·전송 중이라 버림·지연)
 *  - HMD 영상이 없으면 끊긴 순간 한 줄, 그 뒤 1분마다 한 줄 — 5초마다 남기면 KEEP(당시 300줄)이 25분 만에 차서 시험하던 때의 줄이
 *    밀려난다 (2026-11-10: HMD 를 끄고 앱만 켜 둔 동안 같은 경고만 남았다)
 *  - 첫 서버 메시지 · 면 검사 결과(product_end) 한 줄씩
 *
 * [onMessage] 는 메시지 스레드, 나머지는 연결 스레드에서 부른다.
 */
internal class LinkLog(private val tag: String) {
    private val nInspect = AtomicInteger()
    private val nSearching = AtomicInteger()
    private val nProduct = AtomicInteger()
    private val nUnknown = AtomicInteger()
    @Volatile private var lastUnknown: String? = null
    @Volatile private var firstMessage = true
    private var statsReceived = 0L
    private var statsSent = 0L
    private var idleSince = 0L                        // HMD 영상이 끊긴 것을 처음 본 시각 (0 = 들어오는 중)
    private var idleLogged = 0L                       // 마지막으로 "HMD 영상 없음"을 남긴 시각
    private var connectedAt = 0L                      // 이번 연결 시각 — 연결 뒤 처음 영상이 들어온 때를 "다시 들어옴"과 가른다
    private var everReceived = false                  // 이번 연결에서 HMD 영상을 한 번이라도 받았나
    private val hmdGap = HmdSeqGap()

    /** HMD 프레임 한 장 (X-Seq) — HMD 읽기 스레드 하나에서 부른다 */
    fun onHmdFrame(hmdSeq: Long) = hmdGap.on(hmdSeq)

    /** 연결됨 — 그때까지의 받음·보냄 수부터 센다 */
    fun onConnected(now: Long, received: Long, sent: Long) {
        firstMessage = true
        nInspect.set(0); nSearching.set(0); nProduct.set(0); nUnknown.set(0)
        statsReceived = received; statsSent = sent
        idleSince = 0L; connectedAt = now; everReceived = false
        hmdGap.take()                                 // 연결 전에 빠진 장은 이번 연결의 요약에 넣지 않는다
    }

    /** 서버 메시지 한 개 — 개수를 세고 첫 메시지·면 검사 결과를 남긴다 */
    fun onMessage(msg: AiMsg, text: String) {
        if (firstMessage) { firstMessage = false; CommLog.i(AI, tag, "첫 서버 메시지 ← ${text.take(300)}") }
        when (msg) {
            is AiMsg.Inspect -> nInspect.incrementAndGet()
            is AiMsg.Searching -> nSearching.incrementAndGet()
            is AiMsg.ProductEnd -> {
                nProduct.incrementAndGet()
                val p = msg.product
                CommLog.i(AI, tag, "면 검사 ${p.productId} ${p.face ?: "-"} ${p.decision}(${p.aiDecision}${p.defectLabel?.let { " $it" } ?: ""}) · " +
                    "프레임 ${p.frames}장(결함 ${p.defectFrames}) · ${p.endReason}")
            }
            is AiMsg.Feedback -> CommLog.i(AI, tag, "피드백 바뀜(다른 화면) ${msg.productId} → ${msg.feedback}")
            is AiMsg.Unknown -> { nUnknown.incrementAndGet(); lastUnknown = text.take(200) }
        }
    }

    /** 5초 요약 — [detail] 은 " · …" 로 시작하는 연결별 항목(없으면 빈 문자열) */
    fun summary(now: Long, received: Long, sent: Long, detail: String) {
        val r = received - statsReceived; val s = sent - statsSent
        statsReceived = received; statsSent = sent
        val u = nUnknown.getAndSet(0)
        val line = "최근 ${STATS_S}초: HMD 영상 ${r}장 받음 · HMD 순번 빠짐 ${hmdGap.take()}장 · 서버로 ${s}장 보냄 · " +
            "서버 메시지 inspect ${nInspect.getAndSet(0)} · " +
            "searching ${nSearching.getAndSet(0)} · product_end ${nProduct.getAndSet(0)}" +
            (if (u > 0) " · 모르는 메시지 $u (예: $lastUnknown)" else "") + detail
        if (r > 0L) {
            if (idleSince > 0L) CommLog.i(AI, tag,
                if (everReceived) "HMD 영상 다시 들어옴 (${(now - idleSince) / 1000}초 만)"
                else "HMD 영상 들어옴 (연결 후 ${(now - connectedAt) / 1000}초)")
            idleSince = 0L
            everReceived = true
            CommLog.i(AI, tag, line)
            return
        }
        if (idleSince == 0L) {
            idleSince = now; idleLogged = now
            CommLog.w(AI, tag, "$line — HMD 영상이 들어오지 않아 서버로 보낼 프레임이 없음(HMD 로그 확인)")
        } else if (now - idleLogged >= IDLE_LOG_MS) {
            idleLogged = now
            CommLog.w(AI, tag, "HMD 영상 없음 ${(now - idleSince) / 60_000}분째 — 서버로 보낸 프레임 없음 (1분마다 한 줄)")
        }
    }

    companion object {
        const val STATS_MS = 5_000L
        private const val STATS_S = STATS_MS / 1000
        const val IDLE_LOG_MS = 60_000L            // HMD 영상이 없는 동안 통신 로그에 남기는 간격
    }
}

/**
 * HMD → 폰 유실 — HMD 는 JPEG 마다 X-Seq 를 1씩 올려 붙인다(MjpegServer). 받은 순번이 건너뛰면 그 사이 장은 HMD 송출 큐가
 * 차서 버렸거나(가장 오래된 장부터) 연결이 막힌 동안 빠진 것이다. 순번이 줄거나 같으면(HMD 앱 재시작) 거기서부터 다시 센다.
 * 순번이 없는 프레임(0)은 세지 않는다. [on] 은 한 스레드, [take] 는 다른 스레드에서 불러도 된다.
 */
internal class HmdSeqGap {
    private var last = 0L
    private val missed = AtomicLong()

    fun on(seq: Long) {
        if (seq <= 0L) return
        if (last in 1 until seq) missed.addAndGet(seq - last - 1)
        last = seq
    }

    /** 직전 [take] 뒤로 빠진 장 수 */
    fun take(): Long = missed.getAndSet(0)
}
