package kr.co.snail.tacitq.mobile.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kr.co.snail.tacitq.mobile.core.Event
import kr.co.snail.tacitq.mobile.core.Profile
import kr.co.snail.tacitq.mobile.log.CommLog
import kr.co.snail.tacitq.mobile.log.CommLog.Ch.AI
import kr.co.snail.tacitq.mobile.relay.StreamRelay
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.JavaI420Buffer
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpParameters
import org.webrtc.RtpSender
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SoftwareVideoDecoderFactory
import org.webrtc.SoftwareVideoEncoderFactory
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.YuvHelper
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * 실제 AI 엣지 연결 — HMD JPEG 를 WebRTC 영상 트랙으로 AI 서버에 보내고, 데이터 채널 메시지를 [AiFlow] 로 넘긴다.
 * 설계서 §3 · 「제품 불량 판정 — 모바일 앱 연동 API」 2026-11-03 규격 §5 + 2026-11-06 제품 단위(`server/PLAN_product_feedback.md`).
 * 모의 엣지용 [StreamRelay] 자리를 그대로 대신한다(같은 offer · status).
 *
 *  - 영상: HMD JPEG 가 오는 대로 I420 으로 바꿔 넣는다(쉬는 간격 없음 — HMD 송출 초당 8장이 상한). 변환이 밀리면 최신 1장만 남긴다.
 *  - 해상도: 대역폭이 모자라도 해상도를 낮추지 않게 MAINTAIN_RESOLUTION (서버는 결함을 640px 타일로 보므로 해상도가 곧 검출력, API §5.5).
 *  - 장애: 생존 신호가 없으므로 연결 상태 disconnected·failed·closed 를 끊김으로 보고 새 POST /offer.
 *    재시도 간격·시도 마감은 [Reconnect](1→2→4→5초, 10초). 422·403 은 설정 오류 — 다시 시도하지 않고 화면에 띄운다.
 */
class AiEdgeLink(
    context: Context,
    /** AI 서버 주소 — 예: http://<서버>:8080 */
    private val baseUrl: String,
    private val stationId: String,
    private val emit: (Event) -> Unit,
    profile: Profile = Profile(),
    /** 피드백 모드 — `/offer` 의 feedback_mode (manual · auto). 바꾸려면 새로 연결한다 */
    private val feedbackMode: String = FeedbackMode.AUTO,
    /** HMD 조준 화면 진행 안내(제품을 비춰 주세요 · 검사 중) */
    onHint: (text: String, tone: String) -> Unit = { _, _ -> },
    /** 실시간 결함 표시(HMD LIVE · M-07) — NG·REVIEW 프레임과 지우는 순간 */
    onLive: (LiveMark) -> Unit = {},
    /** 면 검사 완료(서버 product_end) — 최근 검사 카드 · HMD 직전 결과 · 진동 */
    onProduct: (AiProduct) -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val api = AiResultsApi(baseUrl)
    private val flow = AiFlow(emit, profile.markHoldMs, onHint = onHint, onLive = onLive, onProduct = onProduct)
    private val policy = Reconnect()
    // WebRTC 콜백(신호 스레드)에서 pc 를 닫으면 멈추므로, 연결 다루기는 모두 이 한 줄 스레드에서 한다
    private val linkThread = Executors.newSingleThreadExecutor { Thread(it, "AiEdgeLink") }.asCoroutineDispatcher()

    /** HMD JPEG 한 장 — [capturedAt] HMD 촬영 시각(HMD 시계), [receivedAt] 폰이 받은 시각(폰 시계) */
    private class Incoming(val jpeg: ByteArray, val capturedAt: Long, val receivedAt: Long)

    /** HMD 최신 JPEG 1장 — 변환이 끝나기 전에 새 장이 오면 덮어쓴다(밀린 프레임은 버림) */
    private val latest = Channel<Incoming>(Channel.CONFLATED)
    /** 구간별 지연(M5) — 통신 로그 5초 요약 */
    private val latency = LatencyMeter()
    /** JPEG 풀기 + I420 변환 시간(5초 요약용) — 영상 스레드에서 쌓고 연결 스레드에서 꺼낸다 */
    private val convertNs = AtomicLong()
    private val converted = AtomicInteger()
    /** 다시 쓰는 그림 버퍼(M4) — 장마다 약 6MB(1440×1080 ARGB)를 새로 잡지 않게. 영상 스레드(pumpLoop)에서만 */
    private var reuse: Bitmap? = null
    @Volatile private var received = 0L
    @Volatile private var sent = 0L
    @Volatile private var width = 0
    @Volatile private var height = 0

    private lateinit var factory: PeerConnectionFactory
    private lateinit var source: VideoSource
    private var pc: PeerConnection? = null
    private var channel: DataChannel? = null
    @Volatile private var connected = false
    @Volatile private var unreachable = false
    @Volatile private var configError: String? = null
    /** 지금 PeerConnection 의 세대 — [closePc] 마다 올린다. 닫힌 연결이 뒤늦게 보내는 상태 콜백을 거른다. */
    private var gen = 0
    private var lastStats = 0L
    // 통신 로그 요약(5초마다 한 줄) — 받은 HMD 영상 · 보낸 프레임 · 서버 메시지 수
    private val nInspect = AtomicInteger()
    private val nSearching = AtomicInteger()
    private val nProduct = AtomicInteger()
    private val nUnknown = AtomicInteger()
    @Volatile private var lastUnknown: String? = null
    @Volatile private var firstMessage = true
    private var statsReceived = 0L
    private var statsSent = 0L
    private var idleSince = 0L                        // HMD 영상이 끊긴 것을 처음 본 시각 (0 = 들어오는 중) — 연결 스레드에서만
    private var idleLogged = 0L                       // 마지막으로 "HMD 영상 없음"을 남긴 시각
    private var connectedAt = 0L                      // 이번 연결 시각 — 연결 뒤 처음 영상이 들어온 때를 "다시 들어옴"과 가른다
    private var everReceived = false                  // 이번 연결에서 HMD 영상을 한 번이라도 받았나
    @Volatile private var sentInfo: String? = null
    /**
     * WebRTC 누적 통계 한 번(연결마다 0부터) — 폰이 넣은 장수와 인코딩·전송·손실을 같은 순간에 잰다.
     * 2026-11-10: 폰이 초당 12장 넣는데 서버(A4 API)는 10.7장 — 어디서 빠지는지 게이트웨이 video_stats 와 맞춰 본다.
     */
    private class RtcCount(
        val pushed: Long = 0, val encoded: Long = 0, val framesSent: Long = 0, val packets: Long = 0,
        val retransmitted: Long = 0, val nack: Long = 0, val pli: Long = 0, val lost: Long = 0,
    )
    @Volatile private var rtcPrev = RtcCount()                // 직전 통계 — getStats 콜백에서만 바꾼다(연결 때 0으로)
    @Volatile private var sentAtConnect = 0L                  // 이번 연결이 시작될 때의 [sent]
    private var argb: ByteBuffer? = null

    private val _status = MutableStateFlow(StreamRelay.Status())
    val status: StateFlow<StreamRelay.Status> = _status

    /** HMD 프레임 한 장 — [StreamRelay.offer] 와 같은 모양. 어느 스레드에서 불러도 된다. */
    @Suppress("UNUSED_PARAMETER")
    fun offer(hmdSeq: Long, capturedAt: Long, data: ByteArray, codec: String = "jpeg", key: Boolean = true) {
        received++
        // H.265 는 1차 범위 밖(설계서 §3) — HMD 기본값이 MJPEG
        if (codec == "jpeg") latest.trySend(Incoming(data, capturedAt, System.currentTimeMillis()))
    }

    /** 취소될 때까지 연결·재연결·영상 넣기를 돌린다. */
    suspend fun run() {
        withContext(linkThread) { init() }
        try {
            coroutineScope {
                launch(Dispatchers.Default) { pumpLoop() }
                while (isActive) {
                    withContext(linkThread) { tick() }
                    delay(TICK_MS)
                }
            }
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + linkThread) { closePc() }
            linkThread.close()
        }
    }

    private fun init() {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext).createInitializationOptions()
        )
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(SoftwareVideoEncoderFactory())       // VP8 — EGL 없이 동작
            .setVideoDecoderFactory(SoftwareVideoDecoderFactory())
            .createPeerConnectionFactory()
        source = factory.createVideoSource(false)
        source.capturerObserver.onCapturerStarted(true)
    }

    private suspend fun tick() {
        val now = System.currentTimeMillis()
        if (policy.expired(now)) {
            CommLog.w(AI, TAG, "연결 시도 ${Reconnect.ATTEMPT_TIMEOUT_MS}ms 초과 — 닫고 다시")
            pc?.let { logPairs(it) }
            closePc()
            lost("연결 시간 초과")
        }
        if (policy.due(now)) connect(now)
        if (connected && now - lastStats >= STATS_MS) { lastStats = now; summary(); logStats() }
        _status.value = StreamRelay.Status(
            edgeConnected = connected, received = received, sent = sent, queued = 0,
            dropped = (received - sent).coerceAtLeast(0), edgeFps = 0.0,
            lastSegment = flow.lastSegment,
            guide = configError ?: (flow.guide + (sentInfo?.let { "\n$it" } ?: if (width > 0) " · ${width}×$height" else "")),
        )
    }

    // ── 연결 ─────────────────────────────────────────────

    private suspend fun connect(now: Long) {
        policy.onAttempt(now)
        if (policy.failures == 0) CommLog.i(AI, TAG, "연결 시도 $baseUrl (스테이션 $stationId, 모드 $feedbackMode)")
        try {
            closePc()
            val myGen = gen
            val gathered = CompletableDeferred<Unit>()
            val p = factory.createPeerConnection(
                PeerConnection.RTCConfiguration(emptyList()).apply {            // ICE 서버 없음 — 같은 망 전제
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                },
                observer(gathered, myGen),
            ) ?: error("PeerConnection 생성 실패")
            pc = p
            val sender = p.addTrack(factory.createVideoTrack("hmd", source), listOf("hmd"))
            keepResolution(sender)
            // 데이터 채널은 offer 전에 — 그래야 SDP 에 들어간다(API §5.1)
            channel = p.createDataChannel("tacitq", DataChannel.Init()).also { it.registerObserver(channelObserver(it)) }

            val offer = sdp { p.createOffer(it, MediaConstraints()) } ?: error("offer 생성 실패")
            sdpSet { p.setLocalDescription(it, offer) }
            val done = withTimeoutOrNull(GATHER_MS) { gathered.await() } != null   // trickle 없음 — 후보 수집 끝까지 기다린다
            val local = candidates(p.localDescription.description)
            CommLog.i(AI, TAG, "폰 ICE 후보 ${local.size}개${if (done) "" else " (수집 ${GATHER_MS}ms 초과)"}: " +
                local.joinToString(" · ").ifEmpty { "없음" })

            val reply = withContext(Dispatchers.IO) { api.offer(p.localDescription.description, stationId, feedbackMode) }
            when (reply.code) {
                200 -> {
                    val answer = Json.parseToJsonElement(reply.body).jsonObject["sdp"]!!.jsonPrimitive.content
                    val remote = candidates(answer)
                    CommLog.i(AI, TAG, "서버 ICE 후보 ${remote.size}개: " + remote.joinToString(" · ").ifEmpty { "없음" })
                    sdpSet { p.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer)) }
                    keepResolution(sender)                                    // 협상 뒤에야 encodings 가 채워진다 — 다시 건다
                    CommLog.i(AI, TAG, "offer 수락 — 연결 대기 $baseUrl station=$stationId")
                }
                403, 422 -> {
                    configError = "설정 오류 ${reply.code} — 스테이션·주소 확인 (${detail(reply.body)})"
                    CommLog.w(AI, TAG, configError!!)
                    policy.onConfigError()
                    closePc()
                    lost("설정 오류 ${reply.code}")
                }
                else -> { closePc(); lost("offer 응답 ${reply.code} ${detail(reply.body)}") }
            }
        } catch (e: Exception) {
            CommLog.w(AI, TAG, "연결 실패: ${e.message}")
            closePc()
            lost("연결 실패 ${e.message}")
        }
    }

    /** 대역폭이 모자라도 해상도를 낮추지 않게 — 해상도가 낮을수록 작은 결함을 놓친다(API §5.5). */
    private fun keepResolution(sender: RtpSender) {
        val p = sender.parameters
        p.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
        p.encodings.forEach { it.maxBitrateBps = MAX_BITRATE; it.minBitrateBps = MIN_BITRATE; it.scaleResolutionDownBy = 1.0 }
        val ok = sender.setParameters(p)
        CommLog.i(AI, TAG, "해상도 유지 설정 ok=$ok encodings=${p.encodings.size}")
    }

    /** 통신 로그 5초 요약 — HMD 영상이 안 들어오면 서버로 보낼 것도 없다는 것을 바로 보이게 */
    private fun summary() {
        val now = System.currentTimeMillis()
        val r = received - statsReceived; val s = sent - statsSent
        statsReceived = received; statsSent = sent
        val u = nUnknown.getAndSet(0)
        val line = "최근 ${STATS_MS / 1000}초: HMD 영상 ${r}장 받음 · 서버로 ${s}장 보냄 · 서버 메시지 inspect ${nInspect.getAndSet(0)} · " +
            "searching ${nSearching.getAndSet(0)} · product_end ${nProduct.getAndSet(0)}" + (if (u > 0) " · 모르는 메시지 $u (예: $lastUnknown)" else "") +
            convertAvg() + (latency.take()?.let { " · ${it.line()}" } ?: "") +
            (sentInfo?.let { " · $it" } ?: "")
        if (r > 0L) {
            if (idleSince > 0L) CommLog.i(AI, TAG,
                if (everReceived) "HMD 영상 다시 들어옴 (${(now - idleSince) / 1000}초 만)"
                else "HMD 영상 들어옴 (연결 후 ${(now - connectedAt) / 1000}초)")
            idleSince = 0L
            everReceived = true
            CommLog.i(AI, TAG, line)
            return
        }
        // HMD 영상 없음 — 끊긴 순간 한 번, 그 뒤로는 1분에 한 번만 남긴다. 5초마다 남기면 KEEP(300줄)이 25분 만에 차서
        // 시험하던 때의 줄이 밀려난다 (2026-11-10: HMD 를 끄고 앱만 켜 둔 동안 같은 경고만 남았다).
        if (idleSince == 0L) {
            idleSince = now; idleLogged = now
            CommLog.w(AI, TAG, "$line — HMD 영상이 들어오지 않아 서버로 보낼 프레임이 없음(HMD 로그 확인)")
        } else if (now - idleLogged >= IDLE_LOG_MS) {
            idleLogged = now
            CommLog.w(AI, TAG, "HMD 영상 없음 ${(now - idleSince) / 60_000}분째 — 서버로 보낸 프레임 없음 (1분마다 한 줄)")
        }
    }

    /** 폰 변환(JPEG 풀기 + I420) 평균 — 넣은 장이 없으면 빈 문자열 */
    private fun convertAvg(): String {
        val n = converted.getAndSet(0)
        val ns = convertNs.getAndSet(0)
        return if (n == 0) "" else " · 폰 변환 평균 %.1fms".format(ns / 1e6 / n)
    }

    /**
     * 실제로 나가는 영상 — WebRTC 통계(outbound-rtp) + 서버(게이트웨이)가 RTCP 로 알려 준 손실(remote-inbound-rtp).
     * 직전 통계와의 차이(약 5초)와 연결 누적을 남긴다 — 넣음 > 인코딩이면 폰 인코더가 버림, 인코딩 = 전송인데
     * 손실 보고·NACK·PLI 가 많으면 네트워크, 둘 다 아닌데 게이트웨이 디코딩 장수가 적으면 게이트웨이.
     */
    private fun logStats() {
        val pushed = sent - sentAtConnect                    // 통계와 같은 순간의 넣은 장수 — 콜백보다 먼저 읽는다
        pc?.getStats { report ->
            val all = report.statsMap.values
            all.firstOrNull { it.type == "outbound-rtp" && it.members["kind"] == "video" }?.let { s ->
                val m = s.members
                val remote = all.firstOrNull { it.type == "remote-inbound-rtp" && it.members["kind"] == "video" }?.members
                fun n(x: Any?) = (x as? Number)?.toLong() ?: 0L
                val now = RtcCount(
                    pushed = pushed, encoded = n(m["framesEncoded"]), framesSent = n(m["framesSent"]),
                    packets = n(m["packetsSent"]), retransmitted = n(m["retransmittedPacketsSent"]),
                    nack = n(m["nackCount"]), pli = n(m["pliCount"]), lost = n(remote?.get("packetsLost")),
                )
                val p = rtcPrev
                rtcPrev = now
                sentInfo = "보냄 ${m["frameWidth"]}×${m["frameHeight"]} · ${m["framesPerSecond"] ?: "-"}fps · " +
                    "목표 ${(m["targetBitrate"] as? Number)?.toInt()?.div(1000) ?: "-"}kbps · 제한 ${m["qualityLimitationReason"]} · " +
                    "WebRTC 직전 5초: 넣음 ${now.pushed - p.pushed} · 인코딩 ${now.encoded - p.encoded} · 전송 ${now.framesSent - p.framesSent} · " +
                    "패킷 ${now.packets - p.packets} · 재전송 ${now.retransmitted - p.retransmitted} · NACK ${now.nack - p.nack} · " +
                    "PLI ${now.pli - p.pli} · 서버 보고 손실 ${now.lost - p.lost} · " +
                    "누적: 넣음 ${now.pushed} · 인코딩 ${now.encoded} · 전송 ${now.framesSent} · 패킷 ${now.packets} · " +
                    "손실 ${now.lost} · PLI ${now.pli}"
            }
        }
    }

    /** [myGen]: 이 관찰자가 붙은 PeerConnection 의 세대. 이미 닫힌 연결(dispose 때 CLOSED 를 보낸다)의 콜백은 버린다. */
    private fun observer(gathered: CompletableDeferred<Unit>, myGen: Int) = object : PeerConnection.Observer {
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {
            if (s == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
        }
        override fun onConnectionChange(s: PeerConnection.PeerConnectionState) {
            CommLog.i(AI, TAG, "연결 상태 $s (세대 $myGen)")
            kotlinx.coroutines.CoroutineScope(linkThread).launch {
                if (myGen != gen) return@launch
                when (s) {
                    PeerConnection.PeerConnectionState.CONNECTED -> onConnected()
                    // 연결 전(시도 중)에 온 것도 실패로 센다 — Reconnect 가 다음 간격을 정한다
                    PeerConnection.PeerConnectionState.DISCONNECTED,
                    PeerConnection.PeerConnectionState.FAILED,
                    PeerConnection.PeerConnectionState.CLOSED -> {
                        if (s != PeerConnection.PeerConnectionState.CLOSED) pc?.let { logPairs(it) }
                        closePc(); lost("연결 $s")
                    }
                    else -> Unit
                }
            }
        }
        override fun onSignalingChange(s: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {
            CommLog.i(AI, TAG, "ICE 상태 $s (세대 $myGen)")
        }
        override fun onIceConnectionReceivingChange(b: Boolean) = Unit
        override fun onIceCandidate(c: IceCandidate) = Unit
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) = Unit
        override fun onAddStream(s: MediaStream) = Unit
        override fun onRemoveStream(s: MediaStream) = Unit
        override fun onDataChannel(d: DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
    }

    private fun channelObserver(ch: DataChannel) = object : DataChannel.Observer {
        override fun onBufferedAmountChange(l: Long) = Unit
        override fun onStateChange() { CommLog.i(AI, TAG, "데이터 채널 ${ch.state()}") }
        override fun onMessage(b: DataChannel.Buffer) {
            val bytes = ByteArray(b.data.remaining()).also { b.data.get(it) }
            val text = String(bytes, Charsets.UTF_8)
            Log.d(TAG, "← $text")
            val msg = AiMessages.parse(text)
            if (firstMessage) { firstMessage = false; CommLog.i(AI, TAG, "첫 서버 메시지 ← ${text.take(300)}") }
            when (msg) {
                is AiMsg.Inspect -> { nInspect.incrementAndGet(); latency.onInspect(msg.seq, System.currentTimeMillis()) }
                is AiMsg.Searching -> nSearching.incrementAndGet()
                is AiMsg.ProductEnd -> {
                    nProduct.incrementAndGet()
                    val p = msg.product
                    CommLog.i(AI, TAG, "면 검사 ${p.productId} ${p.face ?: "-"} ${p.decision}(${p.aiDecision}${p.defectLabel?.let { " $it" } ?: ""}) · " +
                        "프레임 ${p.frames}장(결함 ${p.defectFrames}) · ${p.endReason}")
                }
                is AiMsg.Unknown -> { nUnknown.incrementAndGet(); lastUnknown = text.take(200) }
            }
            flow.onMessage(msg)
        }
    }

    private fun onConnected() {
        latency.reset()                                  // 서버 순번이 1부터 다시 시작한다 — 영상을 넣기([connected]) 전에
        connected = true
        CommLog.i(AI, TAG, "연결됨 — 영상 전송 시작, 서버 메시지 대기 ($baseUrl)")
        firstMessage = true
        nInspect.set(0); nSearching.set(0); nProduct.set(0); nUnknown.set(0)
        statsReceived = received; statsSent = sent; lastStats = System.currentTimeMillis(); idleSince = 0L
        connectedAt = lastStats; everReceived = false
        sentAtConnect = sent; rtcPrev = RtcCount(); sentInfo = null
        convertNs.set(0); converted.set(0)
        policy.onConnected()
        flow.onConnected()
        if (unreachable) { unreachable = false; emit(Event.EdgeRecovered) }
    }

    private fun lost(reason: String) {
        connected = false
        policy.onFailure(System.currentTimeMillis())
        flow.onDisconnected()
        if (!unreachable) { unreachable = true; emit(Event.EdgeUnreachable(reason)) }
        if (configError == null) CommLog.w(AI, TAG, "끊김($reason) — 연속 실패 ${policy.failures}회, ${Reconnect.delayMs(policy.failures)}ms 뒤 재시도")
    }

    private fun closePc() {
        gen++
        channel?.let { runCatching { it.unregisterObserver(); it.close(); it.dispose() } }
        channel = null
        pc?.let { runCatching { it.dispose() } }
        pc = null
        connected = false
    }

    // ── 영상 ─────────────────────────────────────────────

    /**
     * 새 HMD 프레임이 오면 깨어나 바로 넣는다 — 2026-11-09: "넣은 뒤 100ms 쉼"이라 주기가 100ms + 변환 시간이 돼
     * 서버 도착이 초당 6.9장이었다. 프레임이 없으면 잠들어 기다린다(바쁜 대기 없음).
     */
    private suspend fun pumpLoop() {
        for (f in latest) {
            if (connected) runCatching { push(f) }.onFailure { CommLog.w(AI, TAG, "프레임 변환 실패: ${it.message}") }
        }
    }

    /**
     * JPEG → I420 → 영상 트랙. 안드로이드 ARGB_8888 은 메모리상 R,G,B,A 순서 = libyuv "ABGR".
     * 그림 버퍼는 [reuse] 를 다시 쓴다. I420 버퍼는 WebRTC 가 압축을 마치면 스스로 놓는다(네이티브 메모리, GC 대상 아님).
     */
    private fun push(f: Incoming) {
        val t0 = System.nanoTime()
        val bmp = decode(f.jpeg) ?: return
        val w = bmp.width and 1.inv()
        val h = bmp.height and 1.inv()
        val need = bmp.rowBytes * bmp.height
        val buf = argb?.takeIf { it.capacity() >= need }
            ?: ByteBuffer.allocateDirect(need).order(ByteOrder.nativeOrder()).also { argb = it }
        buf.clear()
        bmp.copyPixelsToBuffer(buf)
        buf.rewind()
        val i420 = JavaI420Buffer.allocate(w, h)
        YuvHelper.ABGRToI420(buf, bmp.rowBytes, i420.dataY, i420.strideY, i420.dataU, i420.strideU,
                             i420.dataV, i420.strideV, w, h)
        convertNs.addAndGet(System.nanoTime() - t0); converted.incrementAndGet()
        val frame = VideoFrame(i420, 0, System.nanoTime())
        source.capturerObserver.onFrameCaptured(frame)
        frame.release()
        latency.onPushed(f.capturedAt, f.receivedAt)
        width = w; height = h
        sent++
    }

    /** JPEG 풀기 — [reuse] 에 덮어쓴다. 크기가 커져 못 쓰면(HMD 해상도 변경) 새로 잡아 그것을 다시 쓴다. */
    private fun decode(jpeg: ByteArray): Bitmap? {
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
            inBitmap = reuse
        }
        val bmp = try {
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
        } catch (e: IllegalArgumentException) {
            opts.inBitmap = null
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
        }
        if (bmp != null) reuse = bmp
        return bmp
    }

    // ── SDP 콜백 → 코루틴 ─────────────────────────────────

    private suspend fun sdp(call: (SdpObserver) -> Unit): SessionDescription? = suspendCoroutine { c ->
        call(object : SdpObserver {
            override fun onCreateSuccess(d: SessionDescription) = c.resume(d)
            override fun onCreateFailure(e: String?) { CommLog.w(AI, TAG, "SDP 생성 실패 $e"); c.resume(null) }
            override fun onSetSuccess() = Unit
            override fun onSetFailure(e: String?) = Unit
        })
    }

    private suspend fun sdpSet(call: (SdpObserver) -> Unit) = suspendCoroutine { c ->
        call(object : SdpObserver {
            override fun onCreateSuccess(d: SessionDescription) = Unit
            override fun onCreateFailure(e: String?) = Unit
            override fun onSetSuccess() = c.resume(Unit)
            override fun onSetFailure(e: String?) { c.resumeWith(Result.failure(IllegalStateException("SDP 설정 실패 $e"))) }
        })
    }

    /** SDP 의 a=candidate 줄 → "host udp 192.168.1.11:54321" (a=candidate:<f> <comp> <proto> <prio> <ip> <port> typ <type> …) */
    private fun candidates(sdp: String): List<String> = sdp.lineSequence()
        .map { it.trim() }
        .filter { it.startsWith("a=candidate:") }
        .map { val f = it.split(' '); "${f.getOrNull(7)} ${f.getOrNull(2)?.lowercase()} ${f.getOrNull(4)}:${f.getOrNull(5)}" }
        .distinct().toList()

    /** 연결이 안 될 때 — 후보 쌍(폰 주소 → 서버 주소)마다 상태와 점검 요청·응답 수 (getStats candidate-pair) */
    private suspend fun logPairs(p: PeerConnection) {
        val report = withTimeoutOrNull(1_000) { suspendCancellableCoroutine<RTCStatsReport> { c -> p.getStats { c.resume(it) } } }
        if (report == null) { CommLog.w(AI, TAG, "ICE 후보 쌍 통계를 받지 못함"); return }
        val m = report.statsMap
        fun addr(id: Any?) = (id as? String)?.let { m[it] }?.members?.let {
            "${it["candidateType"]} ${it["protocol"]} ${it["address"] ?: it["ip"]}:${it["port"]}"
        } ?: "?"
        val pairs = m.values.filter { it.type == "candidate-pair" }
        if (pairs.isEmpty()) { CommLog.w(AI, TAG, "ICE 후보 쌍 없음"); return }
        pairs.take(10).forEach {
            val x = it.members
            CommLog.w(AI, TAG, "ICE 쌍 폰 ${addr(x["localCandidateId"])} → 서버 ${addr(x["remoteCandidateId"])} · ${x["state"]} · " +
                "점검 요청 ${x["requestsSent"]} · 응답 ${x["responsesReceived"]}")
        }
        if (pairs.size > 10) CommLog.w(AI, TAG, "ICE 쌍 ${pairs.size - 10}개 더 (생략)")
    }

    private fun detail(body: String) = runCatching {
        Json.parseToJsonElement(body).jsonObject["detail"]?.toString()?.take(80)
    }.getOrNull() ?: body.take(80)

    companion object {
        private const val TAG = "TacitQ.AiEdge"
        const val TICK_MS = 500L
        const val GATHER_MS = 5_000L
        // 2026-11-06: 6→12Mbps(출발값) — 압축을 덜 해 작은 결함을 지키려고(PLAN_product_feedback.md §7.3).
        // 폰 소프트웨어 VP8 이 1440×1080 초당 8장을 이 비트레이트로 내는지 통신 로그의 "보냄 … fps" 로 확인한다.
        const val MAX_BITRATE = 12_000_000
        const val MIN_BITRATE = 4_000_000          // 처음부터 낮은 비트레이트로 시작해 해상도를 깎지 않게
        const val STATS_MS = 5_000L
        const val IDLE_LOG_MS = 60_000L            // HMD 영상이 없는 동안 통신 로그에 남기는 간격
    }
}
