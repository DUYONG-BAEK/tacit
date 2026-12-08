package kr.co.snail.tacitq.mobile.ui.screen

import android.graphics.BitmapFactory
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.co.snail.tacitq.mobile.ai.AiFrame
import kr.co.snail.tacitq.mobile.ai.AiMessages
import kr.co.snail.tacitq.mobile.ai.AiProduct
import kr.co.snail.tacitq.mobile.ai.AiResultsApi
import kr.co.snail.tacitq.mobile.ai.AiSummary
import kr.co.snail.tacitq.mobile.relay.DevSettings
import kr.co.snail.tacitq.mobile.service.InspectionService
import kr.co.snail.tacitq.mobile.ui.components.*
import kr.co.snail.tacitq.mobile.ui.theme.T
import kr.co.snail.tacitq.mobile.vm.AppViewModel
import java.time.LocalDate

/**
 * M-05 검사 이력 — AI 서버의 제품 기록(`GET /products`)을 최신 순으로 본다. 2026-11-06: 이력의 원본은 서버다
 * (폰 DB 가 아님 — 폰을 바꿔도 남는다. 2026-12-04 폰 쪽 기록은 삭제). 제품을 누르면 상세: 프레임 사진 전부 넘겨 보기,
 * 결함 확대, 피드백 맞음·틀림·확인필요 바꾸기(누구나, 서버가 변경 기록을 남긴다), 변경 기록.
 * 2026-12-03: 불합격 행에는 그 검사의 결함 프레임 사진을 가로로 붙인다([DefectStrip], 화면에 보이는 사진만 받는다).
 * 2026-12-04: 조회 조건 — 기간(오늘·어제·7일·30일·전체) · 스테이션(이 스테이션·전체) · 판정 없는 검사(끊김·진행 중) 포함 ·
 * 제품 ID 바로 열기. 위에 기간·스테이션 요약(`GET /summary` — 건수·불합격률·확인 상태별 건수, 목록 필터와 무관).
 * 2026-12-08: 날짜 지정(직접 입력 2026-12-08) · 하루짜리 기간(오늘·어제·날짜 지정)은 2시간 단위 시각 범위(서버 from_hour·to_hour) ·
 * 목록과 상세에서 제품 ID 복사.
 * 서버 주소·스테이션은 M-01 설정값을 쓴다. 새 검사가 끝나면(검사 중) 목록·요약을 다시 받는다.
 * 2026-11-23부터 한 건 = 면 검사 1건(같은 면 연속 N장).
 */
@Composable
fun InspectionHistoryScreen(@Suppress("UNUSED_PARAMETER") vm: AppViewModel) {
    val ctx = LocalContext.current
    val settings = remember { DevSettings(ctx) }
    val api = remember { AiResultsApi(settings.aiUrl) }
    val recent by InspectionService.recentProducts.collectAsStateWithLifecycle()
    var period by remember { mutableStateOf(Period.TODAY) }
    var dayText by remember { mutableStateOf(LocalDate.now().toString()) }   // 날짜 지정 — 직접 입력
    var slot by remember { mutableStateOf<Int?>(null) }                      // 2시간 단위 시작 시각, null = 하루 전체
    var allStations by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf(Filter.ALL) }
    var incomplete by remember { mutableStateOf(false) }
    var searchId by remember { mutableStateOf("") }
    var items by remember { mutableStateOf<List<AiProduct>>(emptyList()) }
    var next by remember { mutableStateOf<String?>(null) }
    var summary by remember { mutableStateOf<AiSummary?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var open by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val station = settings.stationId.takeIf { !allStations && it.isNotBlank() }
    val day = parseDay(dayText)
    val range = queryRange(period, LocalDate.now(), day, slot)              // 날짜 지정인데 날짜가 틀리면 null — 조회하지 않는다

    suspend fun page(before: String?) {
        val q = range ?: run { items = emptyList(); next = null; error = null; return }
        loading = true
        val r = withContext(Dispatchers.IO) {
            runCatching { api.products(station, filter.feedback, filter.decision, PAGE, before, q.from, q.to, incomplete, q.fromHour, q.toHour) }
        }
        loading = false
        val reply = r.getOrNull()
        when {
            reply == null -> error = "서버 연결 실패 ${r.exceptionOrNull()?.message ?: ""}".trim()
            reply.code != 200 -> error = "이력 조회 실패 ${reply.code}"
            else -> {
                val pg = AiMessages.parseProducts(reply.body)
                items = if (before == null) pg.items else items + pg.items
                next = pg.nextBefore
                error = null
            }
        }
    }
    val newest = recent.firstOrNull()?.product?.productId
    LaunchedEffect(range, allStations, filter, incomplete, reload, newest) { page(null) }
    // 요약은 목록 필터(피드백·판정·판정 없음)와 무관 — 기간·스테이션만. 실패하면 요약 칸만 비운다(오류는 목록이 보인다)
    LaunchedEffect(range, allStations, reload, newest) {
        val q = range ?: run { summary = null; return@LaunchedEffect }
        summary = withContext(Dispatchers.IO) {
            runCatching {
                api.summary(station, q.from, q.to, q.fromHour, q.toHour).takeIf { it.code == 200 }?.let { AiMessages.parseSummary(it.body) }
            }.getOrNull()
        }
    }

    Chips(Period.entries.map { it to it.label }, period) { period = it }
    if (period == Period.DAY) OutlinedTextField(
        value = dayText, onValueChange = { dayText = it }, label = { Text("날짜 (예: ${LocalDate.now()})") }, singleLine = true,
        isError = day == null,
        supportingText = { if (day == null) Text("2026-12-08 또는 20261208 형식으로 넣으세요") },
        modifier = Modifier.fillMaxWidth(),
    )
    // 시각 — 하루짜리 기간(오늘·어제·날짜 지정)만. 고르지 않으면 하루 전체
    if (period.singleDay) Chips(listOf<Pair<Int?, String>>(null to "하루 전체") + SLOTS.map { it to slotLabel(it) }, slot) { slot = it }
    Chips(listOf(false to "이 스테이션 (${settings.stationId.ifBlank { "미설정" }})", true to "전체 스테이션"), allStations) { allStations = it }
    summary?.let { s ->
        Column(
            Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(8.dp)).background(T.Surface)
                .border(1.dp, T.Line, RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Text(summaryLine(s), fontSize = 13.sp, color = if (s.fail > 0) T.Red else T.Ink, fontWeight = FontWeight.Bold)
            feedbackLine(s)?.let { Text(it, fontSize = 11.5.sp, color = T.Slate) }
        }
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = searchId, onValueChange = { searchId = it }, label = { Text("제품 ID로 열기") }, singleLine = true,
            modifier = Modifier.weight(1f),
        )
        Text("열기", fontSize = 14.sp, color = T.Purple, fontWeight = FontWeight.Bold,
             modifier = Modifier.clickable(enabled = searchId.isNotBlank()) { open = searchId.trim() }.padding(12.dp))
    }

    Chips(Filter.entries.map { it to it.label }, filter) { filter = it }
    Chips(listOf(false to "판정 있는 검사만", true to "판정 없는 검사 포함 (끊김·진행 중)"), incomplete) { incomplete = it }

    // 다시 조회 — 지금 조건(제목에 적힌 범위 · 스테이션 · 필터) 그대로 목록 첫 페이지와 위 요약을 다시 받는다.
    // 조건을 바꾸면 이미 자동으로 조회되므로, 그 사이 새로 쌓인 기록을 받을 때 쓴다(2026-12-08 필터 줄 끝 "새로 고침"에서 옮김)
    Row(verticalAlignment = Alignment.Bottom) {
        Box(Modifier.weight(1f)) { SectionTitle("검사 기록 (최신 순 · ${rangeLabel(period, day, slot)} · ${station ?: "전체 스테이션"})") }
        Text(if (loading) "조회 중…" else "↻ 다시 조회", fontSize = 13.sp, color = if (range != null && !loading) T.Purple else T.Muted,
             fontWeight = FontWeight.Bold,
             modifier = Modifier.clickable(enabled = range != null && !loading) { reload++ }.padding(start = 8.dp, top = 8.dp, bottom = 2.dp))
    }
    error?.let { NoteBox("조회 실패", "$it — AI 서버 주소(${settings.aiUrl})와 연결을 확인하세요.", T.Red, T.RedLight) }
    if (range == null) {
        NoteBox("날짜 확인", "날짜를 2026-12-08 또는 20261208 형식으로 넣으면 조회합니다.", T.Red, T.RedLight)
    } else if (items.isEmpty() && error == null) {
        NoteBox(if (loading) "불러오는 중" else "기록 없음",
                "이 조건의 검사가 없습니다. 기간을 넓히거나 전체 스테이션을 고르세요. 검사 탭에서 검사를 시작하면 면 검사가 끝날 때마다 여기에 추가됩니다.")
    } else {
        items.forEach { p -> HistoryRow(p, api, showStation = station == null) { open = p.productId } }
        if (next != null) Text(
            if (loading) "불러오는 중…" else "더 보기 ›", fontSize = 13.sp, color = T.Purple, fontWeight = FontWeight.Bold,
            modifier = Modifier.fillMaxWidth().clickable(enabled = !loading) { scope.launch { page(next) } }.padding(12.dp),
        )
    }
    open?.let { id -> ProductDialog(id, api, settings) { open = null; reload++ } }
}

/** 하나만 고르는 글자 칩 줄 — ● 고른 것 · ○ 나머지. 폭이 모자라면 다음 줄로 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <V> Chips(options: List<Pair<V, String>>, value: V, modifier: Modifier = Modifier, onPick: (V) -> Unit) {
    FlowRow(modifier.padding(vertical = 2.dp)) {
        options.forEach { (v, label) ->
            val on = v == value
            Text(
                (if (on) "● " else "○ ") + label, fontSize = 13.sp, color = if (on) T.Purple else T.Muted,
                modifier = Modifier.clickable { onPick(v) }.padding(end = 14.dp, top = 4.dp, bottom = 4.dp),
            )
        }
    }
}

/**
 * 제품 ID 복사(2026-12-08) — 클립보드에 넣는다. 안드로이드 13+ 는 시스템이 복사됐다고 알려 주므로 그 아래만 토스트.
 * 목록 행 안에서도 행 열기(상세)와 따로 눌린다.
 */
@Composable
private fun CopyIdButton(id: String) {
    val clipboard = LocalClipboardManager.current
    val ctx = LocalContext.current
    Text(
        "ID 복사", fontSize = 12.sp, color = T.Purple, fontWeight = FontWeight.Bold,
        modifier = Modifier.clickable {
            clipboard.setText(AnnotatedString(id))
            if (Build.VERSION.SDK_INT < 33) Toast.makeText(ctx, "제품 ID 복사됨 — $id", Toast.LENGTH_SHORT).show()
        }.padding(horizontal = 6.dp, vertical = 4.dp),
    )
}

/** 목록 필터 — 미입력·확인필요를 모아 몰아서 정리할 수 있게 */
private enum class Filter(val label: String, val feedback: List<String>?, val decision: String?) {
    ALL("전체", null, null),
    NOT_ENTERED("미입력", listOf("NOT_ENTERED"), null),
    UNSURE("확인필요", listOf("UNSURE"), null),
    FAIL("불합격", null, "FAIL"),
}

private const val PAGE = 50

@Composable
private fun HistoryRow(p: AiProduct, api: AiResultsApi, showStation: Boolean, onOpen: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(T.Surface)
            .border(1.dp, T.Line, RoundedCornerShape(8.dp))
            .clickable(onClick = onOpen)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        HistoryRowText(p, showStation)
        if (!p.pass && p.defectSeqs.isNotEmpty())
            DefectStrip(p.productId, p.defectSeqs, api, thumbWidth = 96.dp, modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun HistoryRowText(p: AiProduct, showStation: Boolean) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("${time(p.startedAt)}  ${if (showStation) "${p.stationId ?: "-"}  " else ""}${p.face?.let { "$it  " } ?: ""}${p.productId}", fontSize = 12.5.sp, color = T.Ink, fontWeight = FontWeight.Bold)
            Text(
                listOfNotNull(p.defectLabel, "프레임 ${p.frames}장 · 결함 ${p.defectFrames}장", if (p.complete) "모든 면" else null)
                    .joinToString(", "),
                fontSize = 11.sp, color = T.Muted,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("피드백 ${feedbackLabel(p.feedback)}", fontSize = 11.5.sp, fontWeight = FontWeight.Bold,
                     color = when (p.feedback) { "NOT_ENTERED" -> T.Amber; "UNSURE" -> T.Amber; "WRONG" -> T.Red; "CORRECT" -> T.Green; else -> T.Muted },
                     modifier = Modifier.padding(end = 10.dp))
                CopyIdButton(p.productId)
            }
        }
        ProductBadge(p)
    }
}

/** 제품 상세 — 정보 · 피드백 바꾸기 · 변경 기록 · 프레임 사진 넘겨 보기 · 결함 확대 */
@Composable
private fun ProductDialog(productId: String, api: AiResultsApi, settings: DevSettings, onDismiss: () -> Unit) {
    var product by remember { mutableStateOf<AiProduct?>(null) }
    var frames by remember { mutableStateOf<List<AiFrame>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var defects by remember { mutableStateOf<List<String>?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(productId) {
        withContext(Dispatchers.IO) {
            runCatching {
                val d = api.product(productId)
                if (d.code == 404) throw IllegalStateException("제품이 없습니다 — ID를 확인하세요")
                if (d.code != 200) throw IllegalStateException("제품 조회 실패 ${d.code}")
                val f = api.frames(productId, 0, MAX_FRAMES)
                AiMessages.parseProduct(d.body) to (if (f.code == 200) AiMessages.parseFrames(f.body).items else emptyList())
            }
        }.fold({ (p, fs) -> product = p; frames = fs }, { error = it.message ?: "서버 연결 실패" })
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(T.Bg).padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(productId, fontSize = 13.sp, color = T.Ink, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                CopyIdButton(productId)
                Text("닫기", fontSize = 15.sp, color = T.Purple, fontWeight = FontWeight.Bold,
                     modifier = Modifier.clickable(onClick = onDismiss).padding(8.dp))
            }
            val p = product
            when {
                p == null && error == null -> Text("불러오는 중…", color = T.Muted)
                p == null -> NoteBox("조회 실패", error ?: "", T.Red, T.RedLight)
                else -> Column(Modifier.verticalScroll(rememberScrollState())) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        p.face?.let { Text(it, fontSize = 15.sp, color = T.Ink, fontWeight = FontWeight.Bold, modifier = Modifier.padding(end = 8.dp)) }
                        ProductBadge(p)
                        Text("${time(p.startedAt)} ~ ${time(p.endedAt)}", fontSize = 12.sp, color = T.Slate, modifier = Modifier.padding(start = 10.dp))
                    }
                    Text(listOfNotNull(p.defectLabel, "프레임 ${p.frames}장 · 결함 ${p.defectFrames}장",
                                       "모드 ${if (p.feedbackMode == "manual") "수동" else "자동"}").joinToString(" · "),
                         fontSize = 12.sp, color = T.Slate, modifier = Modifier.padding(top = 4.dp))
                    facesLine(p)?.let { Text(it, fontSize = 12.sp, color = if (p.complete) T.Green else T.Muted, modifier = Modifier.padding(top = 2.dp)) }

                    SectionTitle("피드백 — 지금 ${feedbackLabel(p.feedback)}")
                    FeedbackButtons(p.feedback, enabled = !sending) { f ->
                        sending = true
                        scope.launch {
                            sendFeedback(api, p.productId, f, "history", settings.deviceLabel)
                                .fold({ product = it; error = null }, { error = it.message ?: "서버 연결 실패" })
                            sending = false
                        }
                    }
                    error?.let { Text(it, fontSize = 12.sp, color = T.Red, modifier = Modifier.padding(top = 4.dp)) }
                    if (p.feedbackLog.isNotEmpty()) {
                        SectionTitle("변경 기록")
                        p.feedbackLog.forEach { c ->
                            Text("${time(c.changedAt)}  ${feedbackLabel(c.before)} → ${feedbackLabel(c.after)}  " +
                                 "(${if (c.source == "live") "현장" else "이력"}${c.device?.let { " · $it" } ?: ""})",
                                 fontSize = 11.5.sp, color = T.Slate)
                        }
                    }
                    if (p.resultIds.isNotEmpty()) Text(
                        "결함 확대 보기 (${p.resultIds.size}장) ›", fontSize = 13.sp, color = T.Purple, fontWeight = FontWeight.Bold,
                        modifier = Modifier.clickable { defects = p.resultIds }.padding(vertical = 10.dp),
                    )
                    SectionTitle("프레임 사진 (${frames.size}장${if (p.frames > frames.size) " / 전체 ${p.frames}장" else ""})")
                    if (frames.isNotEmpty()) FrameBrowser(p.productId, frames, api)
                }
            }
        }
    }
    defects?.let { DefectDialog(it, settings.aiUrl) { defects = null } }
}

/** 프레임 사진 넘겨 보기 — 결함 프레임은 결함 상자를 그린 사진(overlay=1). 핀치 확대·끌어서 이동 */
@Composable
private fun FrameBrowser(productId: String, frames: List<AiFrame>, api: AiResultsApi) {
    var index by remember(productId) { mutableIntStateOf(0) }
    val f = frames[index.coerceAtMost(frames.lastIndex)]
    var image by remember(productId, f.seq) { mutableStateOf<ImageBitmap?>(null) }
    var note by remember(productId, f.seq) { mutableStateOf("불러오는 중…") }
    LaunchedEffect(productId, f.seq) {
        val bmp = withContext(Dispatchers.IO) {
            runCatching { api.frameJpeg(productId, f.seq, overlay = f.decision != "OK") }.getOrNull()
                ?.bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        }
        image = bmp?.asImageBitmap()
        if (bmp == null) note = "사진 없음"
    }
    Stepper("프레임 ${f.seq} · ${f.decision}${f.defectLabel?.let { " $it" } ?: ""} ·", index, frames.size) { index = it }
    Box(
        Modifier.fillMaxWidth().aspectRatio(4f / 3f).clip(RoundedCornerShape(8.dp)).background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        val img = image
        if (img == null) Text(note, color = Color.White.copy(alpha = 0.75f), fontSize = 12.sp)
        else key(productId, f.seq) {
            Zoomable(Modifier.fillMaxSize()) {
                Image(img, contentDescription = "프레임 ${f.seq}", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            }
        }
    }
}

/** 상세에서 한 번에 받는 프레임 수 — 서버 frames 목록 한 번 최대(500) */
private const val MAX_FRAMES = 500

/** 서버 ISO 시각(2026-11-06T10:12:03.120+09:00) → "11-06 10:12:03" */
private fun time(iso: String?): String = iso?.takeIf { it.length >= 19 }?.let { "${it.substring(5, 10)} ${it.substring(11, 19)}" } ?: "-"
