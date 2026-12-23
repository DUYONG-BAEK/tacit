package kr.co.snail.tacitq.mobile.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.media.AudioAttributes
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.lifecycle.LifecycleService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kr.co.snail.tacitq.mobile.BuildConfig
import kr.co.snail.tacitq.mobile.R
import kr.co.snail.tacitq.mobile.core.Profile
import kr.co.snail.tacitq.mobile.core.Screens
import kr.co.snail.tacitq.mobile.ai.AiBox
import kr.co.snail.tacitq.mobile.ai.AiDirectLink
import kr.co.snail.tacitq.mobile.ai.AiLink
import kr.co.snail.tacitq.mobile.ai.AiMsg
import kr.co.snail.tacitq.mobile.ai.AiProduct
import kr.co.snail.tacitq.mobile.ai.LiveMark
import kr.co.snail.tacitq.mobile.ai.PhoneStatus
import kr.co.snail.tacitq.mobile.relay.DevSettings
import kr.co.snail.tacitq.mobile.relay.HmdVideoSource
import kr.co.snail.tacitq.mobile.relay.StreamRelay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kr.co.snail.tacitq.mobile.core.AppState
import kr.co.snail.tacitq.mobile.core.Event
import kr.co.snail.tacitq.mobile.core.Mode
import kr.co.snail.tacitq.mobile.core.ShowCommand
import kr.co.snail.tacitq.mobile.hmd.GattBleLink
import kr.co.snail.tacitq.mobile.hmd.HmdHello
import kr.co.snail.tacitq.mobile.hmd.HmdProtocol
import kr.co.snail.tacitq.mobile.hmd.HintWire
import kr.co.snail.tacitq.mobile.hmd.LiveWire
import kr.co.snail.tacitq.mobile.hmd.ResultWire
import kr.co.snail.tacitq.mobile.log.CommLog
import kr.co.snail.tacitq.mobile.hmd.HmdRenderer
import java.util.concurrent.Executors

/**
 * 검사 서비스 — C3 상태 기계 · C4 HmdRenderer 를 한 줄로 잇는 오케스트레이터. 검사 기록은 서버가 남긴다(폰 기록 C5 는 2026-12-04 삭제).
 * 개발가이드 §2. 폰은 작업자 옆 거치대에 두고 필요할 때만 화면을 누른다 — 화면이 꺼져 있거나 다른 앱을 봐도
 * 이 서비스는 교대 내내(8시간) 살아 있어야 한다.
 *
 * 앱 프로세스가 죽었다가 안드로이드가 서비스를 다시 띄우면(START_STICKY, intent 없음) 진행 중이던 교대를 스스로 이어 간다
 * ([DevSettings.shiftActive]). 진행 중인 교대가 없으면 바로 끝낸다 — 잠금(CPU·Wi-Fi)만 쥔 채 남지 않게.
 *
 * 실제 로직(줄 세우기·분배)은 안드로이드를 모르는 [InspectionEngine] 에 있고, 여기서는
 * 포그라운드·잠금·알림과 **실물 부품 주입**만 한다.
 *
 * [start] 로 교대를 시작하면 HMD 영상([HmdVideoSource]) → AI 서버([AiDirectLink], JPEG WebSocket) 중계를 돌리고,
 *   엣지 판정은 [InspectionEngine] 으로 되먹인다. [stop] 은 교대 마감.
 * C1 [GattBleLink]: 상태기계의 화면 지시(SHOW)를 BLE 로 HMD 에 보내고 ACK 를 받는다.
 */
class InspectionService : LifecycleService() {

    private val job = SupervisorJob()
    private val ioScope = CoroutineScope(job + Dispatchers.IO)
    private val effectScope = CoroutineScope(job + Dispatchers.Default)
    // 상태 기계 전용 단일 스레드 — 동시 진입이 없다
    private val stateDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val stateScope = CoroutineScope(job + stateDispatcher)

    private lateinit var hmd: HmdRenderer
    private lateinit var ble: GattBleLink
    private lateinit var engine: InspectionEngine
    private var relayJob: Job? = null
    /** HMD 실시간 결함 쪽지(LIVE) — 메시지마다 코루틴을 띄우면 BLE 잠금 앞에 쌓이므로 최신 1개만 두는 통로 하나로 보낸다 */
    private val liveOut = Channel<ByteArray>(Channel.CONFLATED)
    /** HMD 진행 안내 쪽지(HINT) — LIVE 와 같은 이유로 최신 1개만 두는 통로 하나로 보낸다. 밀린 안내가 늦게 가거나(뒤늦은 "삐빅") 순서가 바뀌지 않게 */
    private val hintOut = Channel<ByteArray>(Channel.CONFLATED)
    @Volatile private var hmdUrl = ""
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile private var protocolAlerted: String? = null     // 마지막으로 알린 쪽지 규격 문구(같은 것은 다시 띄우지 않음)
    @Volatile private var ackFails = 0                         // 화면 지시 ACK 실패 수 — HMD 표시 점검이 ACK 여부를 본다
    private val shift = MutableStateFlow(AppState())           // 상태 기계 마지막 상태 — 알림줄 스테이션·건수

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForegroundCompat("검사 대기 중")
        acquireLocks()

        // C1 — 실물 BLE. HMD ACK 는 렌더러로 되먹이고, 연결되면 지금 화면을 다시 보낸다.
        ble = GattBleLink(
            this, onAck = { seq -> hmd.onAck(seq) }, onReady = ::resendCurrentScreen,
            // HMD 가 BLE 로 알려 준 영상 주소 — 다음 연결부터 쓰고, 화면 설정에도 남긴다(IP 수동 입력 제거)
            onVideoUrl = { url ->
                if (url != hmdUrl) { CommLog.i(CommLog.Ch.HMD, TAG, "HMD 영상 주소 자동 변경 $hmdUrl → $url"); hmdUrl = url; DevSettings(this).hmdUrl = url }
            },
            // HMD 카메라 상태·배터리 — M-01·M-07 표시(배터리 부족이면 화면 위 띠)
            onHello = { h ->
                hmdInfo.value = h
                // 쪽지 규격 — 다르면(또는 옛 HMD 앱) 바뀔 때 한 번 알린다. 검사는 막지 않는다
                val bad = HmdProtocol.mismatch(h)
                if (bad != protocolAlerted) {
                    protocolAlerted = bad
                    if (bad != null) { CommLog.w(CommLog.Ch.HMD, TAG, bad); alert(bad) }
                }
            },
        )
        hmd = HmdRenderer(
            ble = ble,
            onAckFailed = { seq ->
                ackFails++
                CommLog.w(CommLog.Ch.HMD, TAG, "HMD 화면 지시 ACK 없음 seq=$seq → BLE 재연결")
                ble.reset()   // 붙으면 onReady 가 현재 화면을 다시 보낸다
            },
        )
        engine = InspectionEngine(
            sinks = sinks,
            stateScope = stateScope,
            effectScope = effectScope,
        )
        engine.start()
        // 알림줄 — 실제 연결 상태로(바뀔 때만 다시 띄운다). 상태 기계 모드로 만들던 '육안 검사 모드'는 HMD 가 다시 붙어도 풀리지 않았다
        effectScope.launch {
            combine(running, relayStatus, hmdBle, hmdVideo, shift) { on, st, ble, video, s ->
                statusLine(on, s.station, s.doneCount, st?.edgeConnected == true, st?.configError != null, ble == HMD_BLE_OK, video)
            }.distinctUntilChanged().collect { text ->
                getSystemService(NotificationManager::class.java).notify(NOTI_ID, notification(text))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_START -> startShift(hmdUrl = intent.getStringExtra(EXTRA_HMD_URL) ?: "")
            ACTION_STOP -> closeShift()
            ACTION_CHECK_HMD -> checkHmdDisplay()
            null -> resumeOrStop()
        }
        return START_STICKY   // 죽어도 안드로이드가 다시 띄운다
    }

    /**
     * 안드로이드가 서비스를 다시 띄움(intent 없음) — 앱이 메모리 부족·오류로 죽었던 경우다.
     * 마감하지 않은 교대가 있으면 작업자 개입 없이 이어 가고(새 세션 · 같은 스테이션·주소), 없으면 서비스를 끝낸다.
     */
    private fun resumeOrStop() {
        val settings = DevSettings(this)
        if (settings.shiftActive) {
            CommLog.w(CommLog.Ch.AI, TAG, "앱이 다시 시작됨 — 마감하지 않은 검사를 이어 갑니다")
            CommLog.w(CommLog.Ch.HMD, TAG, "앱이 다시 시작됨 — 마감하지 않은 검사를 이어 갑니다")
            startShift(hmdUrl = settings.hmdUrl)
        } else {
            Log.i(TAG, "다시 시작됐지만 진행 중인 교대 없음 — 서비스 종료")
            stopSelf()
        }
    }

    /** 교대 시작 — 상태기계를 RUNNING 으로, HMD 영상 → AI 서버 중계를 시작한다. 스테이션은 M-01 입력값(설정). */
    private fun startShift(hmdUrl: String) {
        if (relayJob != null) return
        // 저장된 값 우선 — 지난 교대에 BLE HELLO 로 받은 주소가 들어 있다(화면 입력칸은 옛 값일 수 있음).
        // 그래도 틀리면 BLE 가 붙는 즉시 HELLO 로 다시 맞춘다.
        this.hmdUrl = DevSettings(this).hmdUrl.ifBlank { hmdUrl }
        val settings = DevSettings(this)
        settings.shiftActive = true                            // 앱이 죽었다 살아나면 이어 간다([resumeOrStop])
        val profile = Profile(liveMarks = settings.liveMarks)
        engine.send(Event.ShiftStarted(settings.stationId, profile))
        val sessionId = "S-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + "-${settings.stationId}"
        val toEngine: (Event) -> Unit = { e ->
            Log.i(TAG, "엣지 → 엔진: $e")
            engine.send(e)
        }
        val onHint: (String, String) -> Unit = ::sendHint
        // 실시간 결함 쪽지 — 최신 1개만 남기고(앞 쓰기가 안 끝났으면 덮어씀) 응답 없는 쓰기로 보낸다(R8)
        val onLive: (LiveMark) -> Unit = { m ->
            liveOut.trySend(LiveWire.encode(m, profile.liveMarks))
            liveMark.value = LiveMarkAt(m, System.currentTimeMillis())    // M-07 결함 원
            m.resultId?.let { lastDefectId.value = it }                   // M-07 최근 결함 확대
        }
        // 면 검사 완료(서버 판정) — M-07 최근 검사 카드, HMD 직전 결과, 불합격이면 진동
        val onProduct: (AiProduct) -> Unit = { p -> showProduct(p, settings.feedbackMode) }
        // 설정 오류(주소·스테이션)·응답 없음 — 알림 창(확인을 누를 때까지)
        val onAlert: (String) -> Unit = { alert(it) }
        // 다른 곳(웹·이력)에서 피드백이 바뀜 — 최근 검사 카드에 반영(2026-12-23)
        val onFeedback: (AiMsg.Feedback) -> Unit = ::applyFeedback
        // 다른 폰이 검사를 시작함(새 연결 우선) — 알림 창은 AiDirectLink 가 띄운다. 검사를 마감해 앱이 다시 떠도 이어 가지 않게(shiftActive)
        val onReplaced: () -> Unit = {
            CommLog.w(CommLog.Ch.AI, TAG, "다른 폰이 검사를 시작함(close 4409) — 이 폰의 검사를 마감합니다")
            stop(this)                                            // 마감은 메인 스레드(onStartCommand)에서
        }
        val ai: AiLink = AiDirectLink(settings.aiUrl, settings.stationId, toEngine, profile, settings.feedbackMode,
            onHint, onLive, onProduct, onAlert, onFeedback, onReplaced)
        // 폰 상태 — 웹 화면용으로 서버에 보낸다(2026-12-23). 바뀜 비교·보내는 때는 AiDirectLink. 검사 중에 바뀌지 않는 값은 한 번만 읽는다
        val fixed = PhoneStatusFixed(
            phoneApp = "${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})", device = settings.deviceLabel,
            station = settings.stationId, mode = settings.feedbackMode, liveMarks = settings.liveMarks,
        )
        CommLog.i(CommLog.Ch.AI, TAG, "교대 시작 $sessionId · AI 서버 ${settings.aiUrl} · 스테이션 ${settings.stationId}")
        CommLog.i(CommLog.Ch.HMD, TAG, "교대 시작 $sessionId · HMD 영상 주소 ${this.hmdUrl.ifBlank { "(없음 — BLE 로 HMD 가 알려 줄 때까지 대기)" }}")
        relayJob = ioScope.launch {
            launch { ai.run() }
            launch { while (isActive) { ai.updateStatus(phoneStatus(fixed)); delay(STATUS_POLL_MS) } }
            launch {
                HmdVideoSource({ this@InspectionService.hmdUrl }, { seq, at, data, codec, key ->
                    ai.offer(seq, at, data, codec, key)
                    liveFrame.value = LiveFrame(seq, data, codec)     // M-07 영상 화면용 — 마지막 1장만
                }, onConnected = { on ->
                    hmdVideo.value = on
                    if (!on) ble.refreshVideoUrl()                    // 끊기면 HMD IP 가 바뀌었는지 BLE 로 다시 묻는다
                }).run()
            }
            launch { ble.run() }
            launch { for (b in liveOut) runCatching { ble.writeNoResponse(b) } }
            launch { for (b in hintOut) runCatching { ble.write(b) } }
            launch { ble.state.collect { hmdBle.value = it } }
            launch { ble.peer.collect { hmdPeer.value = it } }
            ai.status.collect { relayStatus.value = it }
        }
        running.value = true
    }

    /**
     * 면 검사 결과 — 서버 판정을 그대로 보인다(폰은 판정하지 않음). 최근 [RECENT]건 카드 맨 앞에 넣고,
     * HMD 직전 결과 칸을 바꾼다(다음 결과까지 유지). 판정이 없는 것(끊긴 검사)은 서버가 보내지 않는다.
     */
    private fun showProduct(p: AiProduct, mode: String) {
        val decision = p.decision ?: return
        if (recentProducts.value.any { it.product.productId == p.productId }) return
        recentProducts.update { (listOf(ProductCard(p, mode)) + it).take(RECENT) }
        sendResult(decision, p.defectLabel, p.face)
        if (!p.pass) vibrate(3)
    }

    /**
     * HMD 조준 화면 진행 안내 — 화면 지시(SHOW)와 달리 순번·ACK 없이 최신 것만 보낸다([hintOut]). M-07 따라 그리기에도.
     * 검사 중에는 0.4초마다 오므로(HMD "삐빅") 안내마다 코루틴을 띄우면 BLE 가 느릴 때 쌓이고 순서도 보장되지 않는다(2026-12-08)
     */
    private fun sendHint(text: String, tone: String) {
        hudHint.value = text to tone
        hintOut.trySend(HintWire.encode(text, tone))
    }

    /** 서버가 알린 피드백 변경(웹·이력 등) — 최근 검사 카드의 값을 바꾼다. 이 폰이 보낸 것도 다시 오지만 같은 값이라 그대로다 */
    private fun applyFeedback(f: AiMsg.Feedback) {
        recentProducts.update { list ->
            list.map { c ->
                if (c.product.productId != f.productId) c
                else c.copy(product = c.product.copy(feedback = f.feedback, feedbackAt = f.feedbackAt), sent = f.feedback, error = null)
            }
        }
    }

    /** 검사 중에 바뀌지 않는 폰 상태 값 (M-01 입력칸은 검사 중 잠긴다) */
    private class PhoneStatusFixed(val phoneApp: String, val device: String, val station: String, val mode: String, val liveMarks: Boolean)

    /** 지금 폰 상태 — M-01·M-07 이 보는 값과 같다 */
    private fun phoneStatus(f: PhoneStatusFixed): PhoneStatus {
        val hello = hmdInfo.value
        val screen = hudScreen.value
        return PhoneStatus(
            phoneApp = f.phoneApp, device = f.device, station = f.station, mode = f.mode, liveMarks = f.liveMarks,
            hmdBle = hmdBle.value, hmdConnected = hmdBle.value == HMD_BLE_OK, hmdPeer = hmdPeer.value, hmdVideo = hmdVideo.value,
            hmd = hello, protocolMismatch = hello?.let { HmdProtocol.mismatch(it) },
            hudScreen = screen?.screen, hudFields = screen?.fields ?: emptyMap(),
            hint = hudHint.value, overlay = hudOverlay.value,
            result = hudResult.value?.let { PhoneStatus.Result(it.decision, it.label, it.face) },
            alerts = alerts.value,
        )
    }

    /** HMD 직전 검사 결과 칸 — 다음 결과까지 유지. M-07 따라 그리기에도 */
    private fun sendResult(decision: String, label: String?, face: String?) {
        hudResult.value = HudResult(decision, label, face)
        effectScope.launch { runCatching { ble.write(ResultWire.encode(decision, label, face)) } }
    }

    /**
     * HMD 표시 점검(M-07 버튼, 2026-12-02) — 견본 쪽지를 차례로 보낸다: 지금 화면 지시(ACK 시간 자동 측정) → 진행 안내 →
     * 화면 가운데 결함 원 → 직전 결과 칸 → 예외 띠 켜기·끄기 → 원래대로. 화면 지시 말고는 ACK 가 없는 쪽지라 HMD 화면을
     * 눈으로 본다(M-07 따라 그리기에도 같은 화면). 제품을 비추는 중이면 실제 판정 표시와 섞인다 — 제품을 내려놓고 누른다.
     * 직전 결과 칸은 지우는 쪽지가 없어, 이번 교대에 결과가 없었으면 "점검 ✓ 정상"이 첫 검사 결과로 바뀔 때까지 남는다.
     */
    private fun checkHmdDisplay() {
        if (displayCheckRunning.value) return
        if (relayJob == null || hmdBle.value != HMD_BLE_OK) {
            notice.value = "HMD 가 연결돼 있지 않아 표시 점검을 할 수 없습니다"
            return
        }
        displayCheckRunning.value = true
        effectScope.launch {
            try {
                CommLog.i(CommLog.Ch.HMD, TAG, "HMD 표시 점검 시작")
                val hint = hudHint.value; val result = hudResult.value; val overlay = hudOverlay.value
                // 1. 화면 지시 — 지금 화면을 다시 보내 ACK 시간을 잰다
                val s = engine.currentState
                val screen = if (s.mode == Mode.RUNNING || s.mode == Mode.DEGRADED)
                    Screens.guide(s.station, s.doneCount, s.profile) else Screens.idle()
                val failsBefore = ackFails
                val t0 = System.currentTimeMillis()
                sinks.show(screen)
                val ackMs = System.currentTimeMillis() - t0
                val acked = ackFails == failsBefore
                // 2. 진행 안내
                sendHint("표시 점검 — 안내 글자", "INFO"); delay(1_500)
                // 3. 화면 가운데 결함 원 + "✕ 불량 · 점검" (HMD 는 마지막 결함 뒤 0.5초만 보이므로 몇 번 보낸다)
                val mark = LiveMark("NG", "점검", listOf(AiBox("점검", 1.0, listOf(450.0, 450.0, 550.0, 550.0))), 1000, 1000)
                repeat(4) {
                    liveOut.trySend(LiveWire.encode(mark, true)); liveMark.value = LiveMarkAt(mark, System.currentTimeMillis())
                    delay(400)
                }
                liveOut.trySend(LiveWire.encode(LiveMark.CLEAR, true)); liveMark.value = LiveMarkAt(LiveMark.CLEAR, System.currentTimeMillis())
                // 4. 직전 결과 칸
                sendResult("FAIL", "점검", "점검"); delay(1_200)
                sendResult("PASS", null, "점검"); delay(1_200)
                // 5. 예외 띠 — 이미 켜져 있으면(실제 장애 표시) 건너뛴다
                if (overlay == null) { sinks.show(Screens.overlay("표시 점검 중")); delay(1_500); sinks.show(Screens.overlayOff()) }
                // 6. 원래대로
                hint?.let { (t, tone) -> sendHint(t, tone) }
                result?.let { sendResult(it.decision, it.label, it.face) }
                if (acked) {
                    val msg = "HMD 표시 점검 끝 — 화면 지시 ACK ${ackMs}ms. 안내 글자·가운데 결함 원·직전 결과 칸" +
                        (if (overlay == null) "·예외 띠" else "") + "가 HMD 에 보였는지 확인하세요" +
                        (if (result == null) " (직전 결과 칸의 '점검'은 첫 검사 결과로 바뀝니다)" else "")
                    CommLog.i(CommLog.Ch.HMD, TAG, msg)
                    notice.value = msg
                } else {
                    val msg = "HMD 표시 점검: HMD 가 화면 지시에 응답하지 않았습니다(ACK 없음) — BLE 를 다시 연결합니다. 통신 로그를 확인하세요"
                    CommLog.w(CommLog.Ch.HMD, TAG, msg)
                    alert(msg)
                }
            } finally {
                displayCheckRunning.value = false
            }
        }
    }

    /**
     * BLE 가 (다시) 붙었을 때 — 그 사이 보낸 지시는 못 갔으므로 지금 화면과 직전 검사 결과를 다시 보낸다
     * (HMD 는 끊기면 직전 결과를 지운다).
     */
    private fun resendCurrentScreen() {
        val s = engine.currentState
        val cmd = if (s.mode == Mode.RUNNING || s.mode == Mode.DEGRADED)
            Screens.guide(s.station, s.doneCount, s.profile) else Screens.idle()
        effectScope.launch {
            sinks.show(cmd)
            hudResult.value?.let { r -> runCatching { ble.write(ResultWire.encode(r.decision, r.label, r.face)) } }
        }
    }

    /** 교대 마감(R20) — 중계를 멈추고, 상태기계가 마감 효과를 처리할 틈을 준 뒤 서비스 종료. */
    private fun closeShift() {
        DevSettings(this).shiftActive = false
        engine.send(Event.ShiftClosed)
        running.value = false
        relayStatus.value = null
        hmdVideo.value = false
        hmdBle.value = "-"
        hmdPeer.value = null
        hmdInfo.value = null
        liveFrame.value = null
        liveMark.value = null
        lastDefectId.value = null
        recentProducts.value = emptyList()
        hudResult.value = null
        hudHint.value = null
        hudOverlay.value = null
        val job = relayJob
        relayJob = null
        effectScope.launch {
            delay(500)          // 마감 화면(대기)이 BLE 로 HMD 에 닿은 뒤 끊는다 — 먼저 끊으면 HMD 가 장애(H-09)로 본다
            job?.cancel()
            stopSelf()
        }
    }

    /** 상태 기계 출력을 실물 부품에 연결. */
    private val sinks = object : EffectSinks {
        override suspend fun show(cmd: ShowCommand) {
            // M-07 HMD 화면 따라 그리기 — HMD 에 보낸 화면·예외 띠를 기억한다
            if (cmd.screen == "OVERLAY") hudOverlay.value = cmd.fields["text"]?.takeIf { cmd.fields["on"] != "false" }
            else hudScreen.value = cmd
            // BLE 가 아직 안 붙었으면 쓰기가 예외를 던진다 — 앱을 죽이지 않고 남긴다(붙으면 resendCurrentScreen)
            try { hmd.show(cmd) } catch (e: Exception) { CommLog.w(CommLog.Ch.HMD, TAG, "화면 지시 ${cmd.screen} 못 보냄: ${e.message}") }
        }
        override fun vibrate(times: Int) {
            this@InspectionService.vibrate(times)
        }
        override suspend fun snapshot(state: AppState) {
            shift.value = state
        }
    }

    /** 판정 촉각 피드백. 색·아이콘과 함께 3중 부호화를 이룬다(O-40: 520 에 햅틱 없음). */
    private fun vibrate(times: Int) {
        if (times <= 0) return
        val pattern = LongArray(times * 2) { if (it % 2 == 0) 80L else 120L }
        val v = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            getSystemService(VibratorManager::class.java).defaultVibrator
        else @Suppress("DEPRECATION") getSystemService(Vibrator::class.java)
        val effect = VibrationEffect.createWaveform(pattern, -1)
        // 미디어 진동 세기에 묶이지 않게 경보 용도로 — 판정 알림은 작업자 안전 신호다
        if (Build.VERSION.SDK_INT >= 33) {
            v.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(effect, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
        }
    }

    private fun acquireLocks() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TacitQ:inspection").apply {
            setReferenceCounted(false); acquire()
        }
        // 화면이 꺼져도 Wi-Fi 성능을 낮추지 않는다 — 스트림 끊김의 흔한 원인
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "TacitQ:wifi").apply {
            setReferenceCounted(false); acquire()
        }
    }

    private fun createChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CH_ID, "검사 진행", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun startForegroundCompat(text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            startForeground(NOTI_ID, notification(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else
            @Suppress("DEPRECATION") startForeground(NOTI_ID, notification(text))
    }

    private fun notification(text: String): Notification =
        Notification.Builder(this, CH_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)                    // "A라인 · 247건 · 정상"
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .build()

    override fun onDestroy() {
        relayJob?.cancel()
        running.value = false
        relayStatus.value = null
        liveFrame.value = null
        engine.close()
        runCatching { wakeLock?.release() }
        runCatching { wifiLock?.release() }
        job.cancel()
        stateDispatcher.close()
        super.onDestroy()
    }


    companion object {
        private const val TAG = "TacitQ.Service"
        private const val NOTI_ID = 1001
        private const val CH_ID = "inspection"
        private const val ACTION_START = "kr.co.snail.tacitq.mobile.START_SHIFT"
        private const val ACTION_STOP = "kr.co.snail.tacitq.mobile.CLOSE_SHIFT"
        private const val ACTION_CHECK_HMD = "kr.co.snail.tacitq.mobile.CHECK_HMD_DISPLAY"
        private const val EXTRA_HMD_URL = "hmd_url"

        /** 화면(M-01) 표시용 — 프로세스 안에서 공유하는 가장 단순한 방법 */
        val running = MutableStateFlow(false)
        val relayStatus = MutableStateFlow<StreamRelay.Status?>(null)
        val hmdVideo = MutableStateFlow(false)
        val hmdBle = MutableStateFlow("-")
        /** 잠깐 띄울 안내(HMD 표시 점검 결과 등) — 화면이 토스트로 띄우고 지운다 */
        val notice = MutableStateFlow<String?>(null)
        /** HMD 표시 점검 중 — M-07 버튼을 막는다 */
        val displayCheckRunning = MutableStateFlow(false)

        /** HMD 표시 점검(M-07) — 검사 중·HMD 연결됨일 때만 동작한다 */
        fun checkHmdDisplay(ctx: Context) {
            ctx.startService(Intent(ctx, InspectionService::class.java).setAction(ACTION_CHECK_HMD))
        }

        /**
         * 사용자에게 띄울 알림 창 문구(AI 서버 설정 오류·응답 없음 · 쪽지 규격 불일치 · HMD 표시 점검) — 맨 앞 것을 띄우고
         * 확인을 누르면 다음 것. 2026-12-04: 한 칸이던 때는 겹쳐 오면 앞 문구가 보이지도 않고 사라졌다. 같은 문구는 한 번만 쌓는다.
         */
        val alerts = MutableStateFlow<List<String>>(emptyList())
        fun alert(text: String) = alerts.update { if (text in it) it else it + text }
        fun dismissAlert() = alerts.update { it.drop(1) }

        /** [hmdBle] 의 연결됨 문구(GattBleLink) */
        const val HMD_BLE_OK = "HMD 연결됨"

        /** 지금 붙은 HMD — "이름(BLE 주소)". null = 없음 */
        val hmdPeer = MutableStateFlow<String?>(null)
        /** HMD HELLO 마지막 값(카메라 상태·배터리) — 30초마다 갱신. null = 아직 못 받음 */
        val hmdInfo = MutableStateFlow<HmdHello?>(null)
        /** HMD 에서 받은 마지막 프레임 — 영상 화면(M-07)이 켜져 있을 때만 그림으로 바꾼다 */
        val liveFrame = MutableStateFlow<LiveFrame?>(null)

        class LiveFrame(val hmdSeq: Long, val data: ByteArray, val codec: String)

        /** AI 서버 실시간 결함(NG 프레임·지움)과 받은 시각 — M-07 결함 원(마지막 결함 뒤 markHoldMs 유지) */
        val liveMark = MutableStateFlow<LiveMarkAt?>(null)
        /** 서버가 저장한 가장 최근 결함 프레임 — M-07 확대 작은 창 */
        val lastDefectId = MutableStateFlow<String?>(null)

        class LiveMarkAt(val mark: LiveMark, val at: Long)

        /** M-07 HMD 화면 따라 그리기 — 마지막으로 보낸 화면(OVERLAY 제외) · 진행 안내(text, tone) · 켜진 예외 띠 */
        val hudScreen = MutableStateFlow<ShowCommand?>(null)
        val hudHint = MutableStateFlow<Pair<String, String>?>(null)
        val hudOverlay = MutableStateFlow<String?>(null)
        /** M-07 따라 그리기 — HMD 직전 검사 결과 칸(다음 결과까지 유지, null = 아직 없음) */
        val hudResult = MutableStateFlow<HudResult?>(null)

        class HudResult(val decision: String, val label: String?, val face: String?)

        /**
         * M-07 최근 검사 카드 하나 — 끝난 면 검사. [mode] 가 수동이면 맞음·틀림·확인필요 버튼을 보인다.
         * [sent] 는 이 화면에서 보낸 피드백(서버 응답 기준), [error] 는 보내기 실패 문구.
         */
        data class ProductCard(val product: AiProduct, val mode: String, val sent: String? = null, val error: String? = null)
        /** 최근 면 검사 — 새 것이 앞, 최대 [RECENT]건. 더 오래된 것은 M-05 이력(서버) */
        val recentProducts = MutableStateFlow<List<ProductCard>>(emptyList())
        const val RECENT = 5
        /** 폰 상태를 다시 만드는 간격 — 바뀌었으면 AiDirectLink 가 다음 tick 에 보낸다 */
        private const val STATUS_POLL_MS = 500L

        fun start(ctx: Context, hmdUrl: String) {
            ctx.startForegroundService(
                Intent(ctx, InspectionService::class.java).setAction(ACTION_START).putExtra(EXTRA_HMD_URL, hmdUrl),
            )
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, InspectionService::class.java).setAction(ACTION_STOP))
        }
    }
}
