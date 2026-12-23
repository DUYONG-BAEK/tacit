package kr.co.snail.tacitq.mobile.ai

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.co.snail.tacitq.mobile.BuildConfig
import kr.co.snail.tacitq.mobile.core.Event
import kr.co.snail.tacitq.mobile.core.Profile
import kr.co.snail.tacitq.mobile.log.CommLog
import kr.co.snail.tacitq.mobile.log.CommLog.Ch.AI
import kr.co.snail.tacitq.mobile.relay.StreamRelay
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * AI 서버 연결 — HMD JPEG 를 다시 압축하지 않고 엣지 서버 `/ws`(프록시 `:8000` → 판정 서버)에 WebSocket 바이너리로 보낸다.
 * server/API.md. 서버 메시지 처리는 [AiFlow], 재연결 간격은 [Reconnect], 지연 측정은 [LatencyMeter], 통신 로그는 [LinkLog].
 *
 *  - 연결 성공: 서버가 연결 직후 보내는 첫 `searching`(§6.1). `onOpen` 만으로 보지 않는다(거절도 open 뒤 close 로 온다).
 *  - 거절: close 4403(미등록 스테이션)·4422(모드 값) → 설정 오류(다시 시도하지 않음), 4503·그 밖의 끊김 → 재연결(1→2→4→5초).
 *    close 4409 → 다른 폰이 검사를 시작함(새 연결 우선, 2026-12-23). 다시 연결하지 않고 [onReplaced] — 서비스가 검사를 마감한다.
 *    핸드셰이크가 HTTP 403·404 면 `/ws` 가 없는 주소 → 주소를 고치라는 설정 오류([AiServer]).
 *  - 살아 있는지: 5초마다 ping([PING_S]). 판정 서버는 제품이 안 보이면 메시지를 보내지 않아서 조용함과 끊김을 가를 수 없다.
 *  - 보내기: 최신 1장만. 앞 장이 아직 나가지 않았으면(OkHttp 큐가 비지 않음) 새 장을 버린다(§6.1 "밀린 프레임은 버린다").
 *    초당 [MAX_FPS]장 이하(HMD 가 초당 10장).
 *  - 지연: TCP 라 서버 seq 가 보낸 순서와 정확히 맞는다([LatencyMeter]).
 *  - 폰 상태(2026-12-23): [updateStatus] 로 받은 [PhoneStatus] 를 글자 메시지로 — 바뀌면 다음 tick(0.5초 안), 안 바뀌어도
 *    [STATUS_MS]마다, 연결 직후. 보내는 순간 OkHttp 큐가 잠깐 차서 영상 한 장이 버려질 수 있다(5초에 한 번, 1KB 남짓).
 *  - 피드백 바뀜(서버 `feedback` 메시지, 2026-12-23): [onFeedback] 으로 넘긴다(M-07 최근 검사 카드).
 */
class AiDirectLink(
    /** AI 서버 주소 — 예: http://<서버>:8000 (엣지 서버 프록시) */
    private val baseUrl: String,
    private val stationId: String,
    private val emit: (Event) -> Unit,
    profile: Profile = Profile(),
    private val feedbackMode: String = FeedbackMode.AUTO,
    onHint: (text: String, tone: String) -> Unit = { _, _ -> },
    onLive: (LiveMark) -> Unit = {},
    onProduct: (AiProduct) -> Unit = {},
    private val onAlert: (String) -> Unit = {},
    private val onFeedback: (AiMsg.Feedback) -> Unit = {},
    private val onReplaced: () -> Unit = {},
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)                  // 살아 있는지는 ping 으로 본다
        .pingInterval(PING_S, TimeUnit.SECONDS)
        .build(),
) : AiLink {
    private val flow = AiFlow(emit, profile.markHoldMs, onHint = onHint, onLive = onLive, onProduct = onProduct)
    private val policy = Reconnect()
    private val latency = LatencyMeter()
    private val log = LinkLog(TAG)
    // 연결 다루기는 모두 이 한 줄 스레드에서 한다 — OkHttp 콜백은 여기로 넘겨 처리한다
    private val linkThread = Executors.newSingleThreadExecutor { Thread(it, "AiDirectLink") }.asCoroutineDispatcher()

    private class Incoming(val jpeg: ByteArray, val capturedAt: Long, val receivedAt: Long)
    private val latest = Channel<Incoming>(Channel.CONFLATED)

    @Volatile private var received = 0L
    @Volatile private var sent = 0L
    @Volatile private var sentBytes = 0L
    @Volatile private var busyDropped = 0L                   // 앞 장이 아직 나가는 중이라 버린 장
    @Volatile private var ws: WebSocket? = null
    @Volatile private var connected = false
    private var gen = 0                                       // 지금 소켓의 세대 — 닫힌 소켓의 늦은 콜백을 거른다
    private var unreachable = false
    private var configError: String? = null
    private var everConnected = false
    private var alertedNoResponse = false
    private var lastStats = 0L
    private var statsBytes = 0L
    private var statsFrames = 0L
    private var statsDropped = 0L
    private var nextSendAt = 0L                               // 다음 보낼 수 있는 시각 — 보내기 스레드에서만
    @Volatile private var phoneStatus: PhoneStatus? = null   // 보낼 폰 상태 (서비스가 넣는다)
    private var statusSent: PhoneStatus? = null               // 마지막으로 보낸 것 — 연결 스레드에서만
    private var statusSentAt = 0L

    private val _status = MutableStateFlow(StreamRelay.Status())
    override val status: StateFlow<StreamRelay.Status> = _status

    @Suppress("UNUSED_PARAMETER")
    override fun offer(hmdSeq: Long, capturedAt: Long, data: ByteArray, codec: String, key: Boolean) {
        received++
        log.onHmdFrame(hmdSeq)
        if (codec == "jpeg") latest.trySend(Incoming(data, capturedAt, System.currentTimeMillis()))
    }

    override fun updateStatus(status: PhoneStatus) { phoneStatus = status }

    override suspend fun run() {
        CommLog.i(AI, TAG, "JPEG — ${AiServer.wsUrl(baseUrl, stationId, feedbackMode)}")
        try {
            coroutineScope {
                launch(Dispatchers.Default) { pumpLoop() }
                while (isActive) {
                    withContext(linkThread) { tick() }
                    delay(TICK_MS)
                }
            }
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + linkThread) { closeSocket() }
            linkThread.close()
        }
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        if (policy.expired(now)) {
            CommLog.w(AI, TAG, "연결 시도 ${Reconnect.ATTEMPT_TIMEOUT_MS}ms 초과 — 닫고 다시")
            closeSocket()
            lost("연결 시간 초과")
        }
        if (policy.due(now)) connect(now)
        if (connected) sendStatus(now)
        if (connected && now - lastStats >= LinkLog.STATS_MS) {
            val secs = (now - lastStats) / 1000.0
            lastStats = now
            val bytes = sentBytes - statsBytes; statsBytes = sentBytes
            val frames = sent - statsFrames; statsFrames = sent
            val dropped = busyDropped - statsDropped; statsDropped = busyDropped
            log.summary(now, received, sent,
                " · JPEG 평균 ${if (frames > 0) "${bytes / frames / 1024}KB" else "-"} · %.1fMbps".format(bytes * 8 / secs / 1e6) +
                    " · 전송 중이라 버림 ${dropped}장" + (latency.take()?.let { " · ${it.line()}" } ?: ""))
        }
        _status.value = StreamRelay.Status(
            edgeConnected = connected, received = received, sent = sent, queued = 0,
            dropped = (received - sent).coerceAtLeast(0), edgeFps = 0.0,
            lastSegment = flow.lastSegment, configError = configError,
            guide = configError ?: (flow.guide + " · JPEG 그대로"),
        )
    }

    // ── 연결 ─────────────────────────────────────────────

    private fun connect(now: Long) {
        policy.onAttempt(now)
        if (policy.failures == 0) CommLog.i(AI, TAG, "연결 시도 $baseUrl (스테이션 $stationId, 모드 $feedbackMode)")
        closeSocket()
        val myGen = gen
        val url = AiServer.wsUrl(baseUrl, stationId, feedbackMode)
        ws = try {
            client.newWebSocket(Request.Builder().url(url).build(), listener(myGen))
        } catch (e: Exception) {                               // 주소 형식 오류 등
            configError("설정 오류 — AI 서버 주소를 확인하세요 (${e.message})", "주소 오류")
            null
        }
    }

    private fun listener(myGen: Int) = object : WebSocketListener() {
        private fun onLink(block: () -> Unit) {
            CoroutineScope(linkThread).launch { if (myGen == gen) block() }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (BuildConfig.DEBUG) Log.d(TAG, "← $text")       // 서버 메시지 전부 — 릴리즈에서는 남기지 않는다
            val msg = AiMessages.parse(text)
            onLink {
                if (!connected) {
                    if (msg is AiMsg.Searching) { onConnected(); return@onLink }   // 첫 searching = 연결 성공(§6.1)
                }
                log.onMessage(msg, text)
                if (msg is AiMsg.Inspect) latency.onInspect(msg.seq, System.currentTimeMillis())
                if (msg is AiMsg.Feedback) onFeedback(msg)
                flow.onMessage(msg)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            onLink { onClosedBy(code, reason) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = onLink { onClosedBy(code, reason) }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val http = response?.code
            onLink {
                if (connected) {
                    CommLog.w(AI, TAG, "끊김 — ${t.javaClass.simpleName}: ${t.message}")
                    closeSocket(); lost("끊김 ${t.message}")
                    return@onLink
                }
                val wrongAddress = http?.let { AiServer.wsHandshakeError(it, baseUrl) }
                when {
                    wrongAddress != null -> configError(wrongAddress, "주소 $http")
                    http != null -> { CommLog.w(AI, TAG, "연결 거절 HTTP $http"); closeSocket(); lost("HTTP $http") }
                    else -> {
                        CommLog.w(AI, TAG, "연결 실패: ${t.javaClass.simpleName}: ${t.message}")
                        if (!everConnected && !alertedNoResponse) {
                            alertedNoResponse = true
                            onAlert(AiServer.noResponse(baseUrl))
                        }
                        closeSocket(); lost("연결 실패 ${t.message}")
                    }
                }
            }
        }
    }

    /** 서버가 닫음 — 4403·4422 는 설정 오류, 4409 는 다른 폰에 밀려남(검사 마감), 4503·그 밖은 다시 연결 */
    private fun onClosedBy(code: Int, reason: String) {
        if (ws == null) return                                    // 이미 처리함(onClosing 다음 onClosed)
        val error = AiServer.wsCloseError(code)
        if (error != null) {
            configError(error, "close $code")
            if (code == AiServer.REPLACED) onReplaced()
            return
        }
        CommLog.w(AI, TAG, "서버가 연결을 닫음 close $code${if (reason.isNotBlank()) " $reason" else ""}" +
            if (code == 4503) " — 판정 서버 장애(다시 연결)" else "")
        closeSocket()
        lost("close $code")
    }

    private fun onConnected() {
        latency.reset()                                          // 서버 순번이 1부터 — 영상을 보내기([connected]) 전에
        connected = true
        everConnected = true
        lastStats = System.currentTimeMillis()
        statsBytes = sentBytes; statsFrames = sent; statsDropped = busyDropped
        log.onConnected(lastStats, received, sent)
        CommLog.i(AI, TAG, "연결됨 — 첫 searching 받음, JPEG 전송 시작 ($baseUrl)")
        policy.onConnected()
        flow.onConnected()
        statusSent = null                                        // 새 연결 — 서버는 아직 이 폰의 상태를 모른다
        sendStatus(lastStats)
        if (unreachable) { unreachable = false; emit(Event.EdgeRecovered) }
    }

    /** 설정 오류 — 다시 시도하지 않고 화면(M-01 "AI 서버")·알림 창·통신 로그에 남긴다 */
    private fun configError(message: String, reason: String) {
        configError = message
        CommLog.w(AI, TAG, message)
        onAlert(message)
        policy.onConfigError()
        closeSocket()
        lost(reason)
    }

    private fun lost(reason: String) {
        connected = false
        policy.onFailure(System.currentTimeMillis())
        flow.onDisconnected()
        if (!unreachable) { unreachable = true; emit(Event.EdgeUnreachable(reason)) }
        if (configError == null) CommLog.w(AI, TAG, "끊김($reason) — 연속 실패 ${policy.failures}회, ${Reconnect.delayMs(policy.failures)}ms 뒤 재시도")
    }

    private fun closeSocket() {
        gen++
        ws?.let { runCatching { it.cancel() } }
        ws = null
        connected = false
    }

    /** 폰 상태 — 바뀌었거나 [STATUS_MS] 가 지났으면 보낸다(연결 스레드) */
    private fun sendStatus(now: Long) {
        val s = phoneStatus ?: return
        if (s == statusSent && now - statusSentAt < STATUS_MS) return
        val socket = ws ?: return
        if (socket.send(s.json(received, sent))) { statusSent = s; statusSentAt = now }
    }

    // ── 영상 ─────────────────────────────────────────────

    /**
     * 새 HMD 프레임이 오면 깨어나 보낸다. 앞 장이 아직 나가는 중이거나 평균 초당 [MAX_FPS]장을 넘으면 버린다
     * (예정 시각 방식에 반 간격 허용 — HMD 송출 간격이 조금 흔들려도 장을 버리지 않는다. HMD MainActivity 와 같은 방식).
     */
    private suspend fun pumpLoop() {
        for (f in latest) {
            val socket = ws
            if (!connected || socket == null) continue
            val now = System.currentTimeMillis()
            if (socket.queueSize() > 0 || now < nextSendAt - FRAME_MS / 2) { busyDropped++; continue }
            if (socket.send(f.jpeg.toByteString())) {
                nextSendAt = maxOf(nextSendAt + FRAME_MS, now - FRAME_MS / 2)
                latency.onPushed(f.capturedAt, f.receivedAt)
                sent++
                sentBytes += f.jpeg.size
            }
        }
    }

    companion object {
        private const val TAG = "TacitQ.AiDirect"
        const val TICK_MS = 500L
        const val PING_S = 5L
        const val STATUS_MS = 5_000L
        const val MAX_FPS = 10
        private const val FRAME_MS = 1000L / MAX_FPS
    }
}
