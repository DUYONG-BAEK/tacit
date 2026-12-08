package kr.co.snail.tacitq.mobile.ui.screen

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kr.co.snail.tacitq.mobile.ai.AiMessages
import kr.co.snail.tacitq.mobile.ai.AiResultsApi
import kr.co.snail.tacitq.mobile.ai.AiStats
import kr.co.snail.tacitq.mobile.ai.Feedback
import kr.co.snail.tacitq.mobile.relay.DevSettings
import kr.co.snail.tacitq.mobile.service.InspectionService
import kr.co.snail.tacitq.mobile.ui.components.NoteBox
import kr.co.snail.tacitq.mobile.ui.components.SectionTitle
import kr.co.snail.tacitq.mobile.ui.theme.T
import kr.co.snail.tacitq.mobile.vm.AppViewModel
import kr.co.snail.tacitq.mobile.vm.Screen
import java.time.LocalDate
import java.util.Locale

/**
 * M-08 검사 통계(2026-12-08) — AI 서버 `GET /stats`. 조건(기간·날짜·시각·스테이션·면)은 이력 탭과 같이 쓴다([HistoryCond]).
 * 모두 **면 검사 1건** 단위(제품 수가 아니다), 판정이 있는 검사만 센다.
 *  - 요약: 검사 건수 · 불합격률 · 애매 판정 · 판정 없음(끊김)
 *  - 면별: 상면 · 하면비닐 · 엣지의 건수와 불합격률
 *  - 결함 종류: 불합격 검사의 결함 종류(검사마다 하나), 많은 순 — 누르면 그 종류로 이력을 연다
 *  - 추이: 하루는 2시간, 7일·30일은 하루, 전체는 한 달 단위 합격·불합격 건수(막대를 누르면 값, 표로도 본다)
 *  - 작업자 확인: AI 판정을 맞음·틀림으로 확인한 것 중 틀림 비율, 미입력·확인필요
 *  - 스테이션별: 전체 스테이션을 골랐고 둘 이상일 때
 * 새 검사가 끝나면(검사 중) 다시 받는다.
 */
@Composable
fun StatsScreen(vm: AppViewModel) {
    val ctx = LocalContext.current
    val settings = remember { DevSettings(ctx) }
    val api = remember { AiResultsApi(settings.aiUrl) }
    val recent by InspectionService.recentProducts.collectAsStateWithLifecycle()
    val cond by vm.historyCond.collectAsStateWithLifecycle()
    val classes = rememberClasses(api)
    var stats by remember { mutableStateOf<AiStats?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    val station = settings.stationId.takeIf { !cond.allStations && it.isNotBlank() }
    val day = parseDay(cond.dayText)
    val range = queryRange(cond.period, LocalDate.now(), day, cond.slot)
    val bucket = bucketFor(cond.period, cond.slot)
    val newest = recent.firstOrNull()?.product?.productId

    LaunchedEffect(range, station, cond.face, bucket, reload, newest) {
        val q = range ?: run { stats = null; error = null; return@LaunchedEffect }
        loading = true
        val r = withContext(Dispatchers.IO) {
            runCatching { api.stats(station, q.from, q.to, q.fromHour, q.toHour, cond.face, bucket ?: "day") }
        }
        loading = false
        val reply = r.getOrNull()
        when {
            reply == null -> error = "서버 연결 실패 ${r.exceptionOrNull()?.message ?: ""}".trim()
            reply.code == 404 -> error = "서버에 통계 기능이 없습니다(2026-12-08 판정 서버·게이트웨이 배포 필요)"
            reply.code != 200 -> error = "통계 조회 실패 ${reply.code}"
            else -> { stats = AiMessages.parseStats(reply.body); error = null }
        }
    }

    val faces = faceOptions(classes?.faces.orEmpty())
    ScopePicker(cond, settings.stationId, faces) { vm.historyCond.value = it }

    Row(verticalAlignment = Alignment.Bottom) {
        Box(Modifier.weight(1f)) {
            SectionTitle("검사 통계 (" + listOfNotNull("면 검사 기준", rangeLabel(cond.period, day, cond.slot), station ?: "전체 스테이션", cond.face)
                .joinToString(" · ") + ")")
        }
        Text(if (loading) "조회 중…" else "↻ 다시 조회", fontSize = 13.sp, color = if (range != null && !loading) T.Purple else T.Muted,
             fontWeight = FontWeight.Bold,
             modifier = Modifier.clickable(enabled = range != null && !loading) { reload++ }.padding(start = 8.dp, top = 8.dp, bottom = 2.dp))
    }
    error?.let { NoteBox("조회 실패", "$it — AI 서버 주소(${settings.aiUrl})와 연결을 확인하세요.", T.Red, T.RedLight) }
    if (range == null) {
        NoteBox("날짜 확인", "날짜를 2026-12-08 또는 20261208 형식으로 넣으면 조회합니다.", T.Red, T.RedLight); return
    }
    val st = stats ?: run { if (error == null) NoteBox("불러오는 중", "통계를 받고 있습니다."); return }
    val s = st.summary
    if (s.total == 0) {
        NoteBox("기록 없음", "이 조건의 검사가 없습니다. 기간을 넓히거나 전체 스테이션·전체 면을 고르세요." +
                (if (s.incomplete > 0) " (판정 없는 검사 ${s.incomplete}건)" else ""))
        return
    }

    // 요약 — 숫자 자체가 답이라 막대 대신 칸
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StatTile("검사", "${s.total}건", "합격 ${s.pass} · 불합격 ${s.fail}", Modifier.weight(1f))
        StatTile("불합격률", pct(s.fail, s.total), "불합격 ${s.fail}건", Modifier.weight(1f))
    }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StatTile("애매 판정", "${s.review}건", "AI 판정 REVIEW · ${pct(s.review, s.total)}", Modifier.weight(1f))
        StatTile("판정 없음", "${s.incomplete}건", "끊긴 검사 (위 건수에 없음)", Modifier.weight(1f))
    }

    // 면별 — 이름 · 건수 · 불합격률 막대(빈 칸은 같은 색 옅은 바탕)
    SectionTitle("면별")
    Card {
        val byFace = st.faces.associateBy { it.face }
        val order = (if (cond.face != null) listOf(cond.face) else faces) + st.faces.mapNotNull { it.face }.filter { it !in faces }
        order.forEach { f ->
            val c = byFace[f] ?: AiStats.FaceCount(f, 0, 0, 0)
            MeterRow(f ?: "-", "${c.total}건", c.fail, c.total, "불합격 ${c.fail} · ${pct(c.fail, c.total)}")
        }
        byFace[null]?.let { MeterRow("면 없음", "${it.total}건", it.fail, it.total, "불합격 ${it.fail} · ${pct(it.fail, it.total)}") }
    }

    // 결함 종류 — 많은 순 막대(한 색), 끝에 건수. 누르면 이력(그 종류)
    SectionTitle("결함 종류 (불합격 ${s.fail}건)")
    if (st.defects.isEmpty()) NoteBox("불합격 없음", "이 조건에는 불합격 검사가 없습니다.")
    else Card {
        val max = st.defects.maxOf { it.count }
        st.defects.forEach { d ->
            DefectBarRow(d, max, s.fail, showFaces = cond.face == null, onOpen = d.label?.let { label ->
                { vm.historyCond.value = cond.copy(defect = label); vm.go(Screen.M05) }
            })
        }
        Text("종류를 누르면 그 결함의 검사 기록(이력 탭)을 엽니다. 검사마다 가장 나쁜 결함 하나로 셉니다.", fontSize = 11.sp, color = T.Muted,
             modifier = Modifier.padding(top = 6.dp))
    }

    // 추이 — 하루 안의 2시간 하나를 골랐으면 칸이 하나라 뺀다
    if (bucket != null) {
        SectionTitle("추이 (" + when (bucket) { "hour2" -> "2시간"; "day" -> "하루"; else -> "한 달" } + " 단위)")
        Card { TrendChart(fillSeries(st.series, bucket, range), bucket) }
    }

    // 작업자 확인 — 수동 확인 모드에서 작업자가 넣은 피드백
    SectionTitle("작업자 확인")
    val correct = s.feedback[Feedback.CORRECT.code] ?: 0
    val wrong = s.feedback[Feedback.WRONG.code] ?: 0
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StatTile("AI 판정 틀림", wrongRate(s)?.let { String.format(Locale.ROOT, "%.1f%%", it * 100) } ?: "-",
                 "확인한 ${correct + wrong}건 중 틀림 $wrong", Modifier.weight(1f))
        StatTile("확인 남음", "${(s.feedback[Feedback.NOT_ENTERED.code] ?: 0) + (s.feedback[Feedback.UNSURE.code] ?: 0)}건",
                 "미입력 ${s.feedback[Feedback.NOT_ENTERED.code] ?: 0} · 확인필요 ${s.feedback[Feedback.UNSURE.code] ?: 0}", Modifier.weight(1f))
    }
    Text("자동 확인 모드 검사(확인 안 받음 ${s.feedback["NONE"] ?: 0}건)는 넣지 않습니다.", fontSize = 11.sp, color = T.Muted,
         modifier = Modifier.padding(top = 4.dp))

    if (station == null && st.stations.size > 1) {
        SectionTitle("스테이션별")
        Card { st.stations.forEach { MeterRow(it.stationId, "${it.total}건", it.fail, it.total, "불합격 ${it.fail} · ${pct(it.fail, it.total)}") } }
    }
}

/** 흰 바탕 묶음 */
@Composable
private fun Card(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(8.dp)).background(T.Surface)
            .border(1.dp, T.Line, RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 10.dp),
        content = content,
    )
}

/** 숫자 칸 — 이름 · 값 · 덧붙임. 글자는 글자 색(데이터 색을 입히지 않는다) */
@Composable
private fun StatTile(label: String, value: String, sub: String, modifier: Modifier) {
    Column(
        modifier.clip(RoundedCornerShape(8.dp)).background(T.Surface).border(1.dp, T.Line, RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(label, fontSize = 12.sp, color = T.Muted)
        Text(value, fontSize = 22.sp, color = T.Ink, fontWeight = FontWeight.SemiBold)
        Text(sub, fontSize = 11.sp, color = T.Slate)
    }
}

/** 이름 · 건수 / 불합격률 막대(8dp, 둥근 끝 — 빈 칸은 같은 계열 옅은 색) · 불합격 수와 비율 */
@Composable
private fun MeterRow(name: String, count: String, fail: Int, total: Int, figure: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(name, fontSize = 13.sp, color = T.Ink, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Text(count, fontSize = 13.sp, color = T.Ink)
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
            Box(Modifier.weight(1f).height(8.dp).clip(RoundedCornerShape(4.dp)).background(T.RedLight)) {
                if (total > 0 && fail > 0)
                    Box(Modifier.fillMaxWidth(fail.toFloat() / total).fillMaxHeight().clip(RoundedCornerShape(4.dp)).background(T.Red))
            }
            Text(figure, fontSize = 11.5.sp, color = T.Slate, modifier = Modifier.padding(start = 10.dp))
        }
    }
}

/** 결함 종류 한 줄 — 이름 · 막대(한 색, 왼쪽 기준선, 오른쪽 끝만 둥글게) · 건수. 아래에 비율과 면별 나눔 */
@Composable
private fun DefectBarRow(d: AiStats.DefectCount, max: Int, fails: Int, showFaces: Boolean, onOpen: (() -> Unit)?) {
    Column(
        Modifier.fillMaxWidth().then(if (onOpen != null) Modifier.clickable(onClick = onOpen) else Modifier).padding(vertical = 5.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(d.label ?: "이름 없음", fontSize = 13.sp, color = T.Ink, fontWeight = FontWeight.Bold, modifier = Modifier.width(84.dp))
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.fillMaxWidth((d.count.toFloat() / max * 0.82f).coerceAtLeast(0.02f)).height(14.dp)
                        .clip(RoundedCornerShape(topEnd = 4.dp, bottomEnd = 4.dp)).background(T.Purple),
                )
                Text("${d.count}", fontSize = 12.sp, color = T.Ink, modifier = Modifier.padding(start = 6.dp))
            }
            if (onOpen != null) Text("›", fontSize = 15.sp, color = T.Muted, modifier = Modifier.padding(start = 4.dp))
        }
        val faces = if (showFaces) d.faces.entries.sortedByDescending { it.value }.joinToString(" · ") { "${it.key} ${it.value}" } else ""
        Text(listOf("불합격의 ${pct(d.count, fails)}", faces).filter { it.isNotEmpty() }.joinToString("  ·  "),
             fontSize = 11.sp, color = T.Slate, modifier = Modifier.padding(start = 84.dp, top = 2.dp))
    }
}

private val PASS_GRAY = Color(0xFFC3CAD4)   // 강조형 — 불합격(빨강)이 요점, 합격은 회색 바탕

/**
 * 추이 막대 — 칸마다 합격(아래, 회색)·불합격(위, 빨강)을 쌓는다(단위가 같은 건수라 축 하나). 막대 폭은 24dp 이하, 위끝만 둥글게,
 * 두 조각 사이 2dp 틈. 막대를 누르면 그 칸의 값을 아래에 띄우고, 표로도 본다.
 */
@Composable
private fun TrendChart(points: List<AiStats.SeriesPoint>, bucket: String) {
    var picked by remember(points) { mutableStateOf<Int?>(null) }
    var table by remember { mutableStateOf(false) }
    val max = points.maxOfOrNull { it.total } ?: 0
    Row(verticalAlignment = Alignment.CenterVertically) {
        Legend(PASS_GRAY, "합격"); Legend(T.Red, "불합격")
        Spacer(Modifier.weight(1f))
        Text(if (table) "그래프로 보기" else "표로 보기", fontSize = 12.sp, color = T.Purple, fontWeight = FontWeight.Bold,
             modifier = Modifier.clickable { table = !table }.padding(4.dp))
    }
    if (table) {
        Row(Modifier.padding(top = 6.dp)) { TableCell("칸", true); TableCell("검사", true); TableCell("불합격", true); TableCell("불합격률", true) }
        points.forEach { p ->
            Row { TableCell(seriesLabel(p.t, bucket)); TableCell("${p.total}"); TableCell("${p.fail}"); TableCell(pct(p.fail, p.total)) }
        }
        return
    }
    if (max == 0) { Text("이 기간에 검사가 없습니다.", fontSize = 12.sp, color = T.Muted, modifier = Modifier.padding(top = 8.dp)); return }
    Text("최대 ${max}건", fontSize = 11.sp, color = T.Muted, modifier = Modifier.padding(top = 6.dp))
    Canvas(
        Modifier.fillMaxWidth().height(140.dp).pointerInput(points) {
            detectTapGestures { o -> picked = (o.x / (size.width.toFloat() / points.size)).toInt().coerceIn(0, points.size - 1) }
        },
    ) {
        val slot = size.width / points.size
        val barW = minOf(24.dp.toPx(), slot * 0.7f)
        val gap = 2.dp.toPx()
        val r = 4.dp.toPx()
        drawLine(T.Line, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx())                    // 최대값 선
        drawLine(T.Line, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx())  // 기준선
        points.forEachIndexed { i, p ->
            if (p.total == 0) return@forEachIndexed
            val x = slot * i + (slot - barW) / 2
            val alpha = if (picked == null || picked == i) 1f else 0.45f
            val passH = size.height * (p.total - p.fail) / max
            val failH = size.height * p.fail / max
            val passTop = size.height - passH
            if (p.fail > 0) {
                val top = passTop - failH
                val bottom = if (passH > 0) passTop - gap else size.height
                if (bottom > top) drawTopRounded(Rect(x, top, x + barW, bottom), r, T.Red.copy(alpha = alpha))
                if (passH > 0) drawRect(PASS_GRAY.copy(alpha = alpha), Offset(x, passTop), androidx.compose.ui.geometry.Size(barW, passH))
            } else {
                drawTopRounded(Rect(x, passTop, x + barW, size.height), r, PASS_GRAY.copy(alpha = alpha))
            }
        }
    }
    // 칸 이름 — 처음 · 가운데 · 끝만(칸이 많으면 겹친다)
    Row(Modifier.fillMaxWidth().padding(top = 2.dp)) {
        listOf(0, points.size / 2, points.size - 1).distinct().forEachIndexed { k, i ->
            if (k > 0) Spacer(Modifier.weight(1f))
            Text(seriesLabel(points[i].t, bucket), fontSize = 10.5.sp, color = T.Muted)
        }
    }
    Text(
        picked?.let { i -> points[i].let { "${seriesLabel(it.t, bucket)} · 검사 ${it.total} · 불합격 ${it.fail} (${pct(it.fail, it.total)})" } }
            ?: "막대를 누르면 그 칸의 값이 보입니다.",
        fontSize = 12.sp, color = if (picked != null) T.Ink else T.Muted, fontWeight = if (picked != null) FontWeight.Bold else null,
        modifier = Modifier.padding(top = 6.dp),
    )
}

/** 위 두 모서리만 둥근 막대 — 아래(기준선 쪽)는 각지게. 막대가 낮으면 둥근 정도를 줄인다 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawTopRounded(rect: Rect, radius: Float, color: Color) {
    val c = CornerRadius(minOf(radius, rect.height, rect.width / 2))
    drawPath(Path().apply { addRoundRect(RoundRect(rect, topLeft = c, topRight = c, bottomRight = CornerRadius.Zero, bottomLeft = CornerRadius.Zero)) }, color)
}

@Composable
private fun Legend(color: Color, label: String) {
    Box(Modifier.size(10.dp).clip(RoundedCornerShape(2.dp)).background(color))
    Text(label, fontSize = 11.5.sp, color = T.Ink, modifier = Modifier.padding(start = 4.dp, end = 12.dp))
}

@Composable
private fun RowScope.TableCell(text: String, head: Boolean = false) {
    Text(text, fontSize = 12.sp, color = if (head) T.Muted else T.Ink, fontWeight = if (head) FontWeight.Bold else null,
         modifier = Modifier.weight(1f).padding(vertical = 2.dp))
}
