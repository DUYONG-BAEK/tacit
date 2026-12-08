package kr.co.snail.tacitq.mobile.ui.screen

import kr.co.snail.tacitq.mobile.ai.AiStats
import kr.co.snail.tacitq.mobile.ai.AiSummary
import kr.co.snail.tacitq.mobile.ai.Feedback
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/**
 * M-05 기간 — 검사 시작 날짜 범위. 서버 `/products`·`/summary` 의 from·to(둘 다 포함, 서버 시간대 기준).
 * [DAY] 날짜 지정(2026-12-08)은 입력한 날짜 하루 — [queryRange] 에서 정한다.
 */
internal enum class Period(val label: String) {
    TODAY("오늘"), YESTERDAY("어제"), WEEK("7일"), MONTH("30일"), ALL("전체"), DAY("날짜 지정");

    /** 하루짜리 기간 — 2시간 단위 시각을 고를 수 있다 */
    val singleDay: Boolean get() = this == TODAY || this == YESTERDAY || this == DAY

    /** from to to (yyyy-MM-dd). 전체면 둘 다 null. 날짜 지정은 [queryRange] 가 입력한 날짜로 바꾼다(여기서는 오늘) */
    fun range(today: LocalDate): Pair<String?, String?> = when (this) {
        TODAY, DAY -> today to today
        YESTERDAY -> today.minusDays(1) to today.minusDays(1)
        WEEK -> today.minusDays(6) to today
        MONTH -> today.minusDays(29) to today
        ALL -> null to null
    }.let { (from, to) -> from?.toString() to to?.toString() }
}

/** 시각 범위 — 2시간 단위 시작 시각 0·2·…·22 (2026-12-08). null 이면 하루 전체 */
internal const val SLOT_HOURS = 2
internal val SLOTS: List<Int> = (0 until 24 step SLOT_HOURS).toList()

/** "08–10시" */
internal fun slotLabel(start: Int): String = "%02d–%02d시".format(Locale.ROOT, start, start + SLOT_HOURS)

/** 서버로 보낼 조회 범위 — from·to(yyyy-MM-dd) · fromHour·toHour(그 날짜의 시각, 없으면 하루 전체) */
internal data class QueryRange(val from: String?, val to: String?, val fromHour: Int? = null, val toHour: Int? = null)

/**
 * 고른 기간 · 날짜 · 시각 → 서버 조회 범위. 날짜 지정인데 날짜가 틀렸으면 null(조회하지 않는다).
 * 시각([slot])은 하루짜리 기간에서만 쓴다 — 7일·30일·전체면 무시.
 */
internal fun queryRange(period: Period, today: LocalDate, day: LocalDate?, slot: Int?): QueryRange? {
    val (from, to) = when (period) {
        Period.DAY -> (day ?: return null).toString().let { it to it }
        else -> period.range(today)
    }
    val s = slot?.takeIf { period.singleDay }
    return QueryRange(from, to, s, s?.plus(SLOT_HOURS))
}

/** 날짜 직접 입력 — "2026-12-08" 또는 "20261208". 틀리면 null */
internal fun parseDay(text: String): LocalDate? {
    val t = text.trim()
    return listOf(DateTimeFormatter.ISO_LOCAL_DATE, DateTimeFormatter.BASIC_ISO_DATE).firstNotNullOfOrNull { f ->
        try { LocalDate.parse(t, f) } catch (e: DateTimeParseException) { null }
    }
}

/** 목록 제목의 범위 — "오늘" · "12-08" · "어제 08–10시" · "12-08 22–24시" */
internal fun rangeLabel(period: Period, day: LocalDate?, slot: Int?): String {
    val base = if (period == Period.DAY) day?.let { "%02d-%02d".format(Locale.ROOT, it.monthValue, it.dayOfMonth) } ?: "날짜 없음"
               else period.label
    return base + (slot?.takeIf { period.singleDay }?.let { " ${slotLabel(it)}" } ?: "")
}

/** 요약 첫 줄 — "37건 · 합격 34 · 불합격 3 (8.1%)" / 끊긴 검사가 있으면 " · 판정 없음 1" */
internal fun summaryLine(s: AiSummary): String =
    "${s.total}건 · 합격 ${s.pass} · 불합격 ${s.fail}" +
        (s.failRate?.let { " (${String.format(Locale.ROOT, "%.1f", it * 100)}%)" } ?: "") +
        (if (s.incomplete > 0) " · 판정 없음 ${s.incomplete}" else "")

/** 요약 둘째 줄 — 작업자 확인 상태. 0건인 상태는 뺀다 ("미입력 5 · 확인필요 1"). 모두 0이면 null */
internal fun feedbackLine(s: AiSummary): String? =
    listOf(Feedback.NOT_ENTERED, Feedback.UNSURE, Feedback.WRONG, Feedback.CORRECT)
        .mapNotNull { f -> s.feedback[f.code]?.takeIf { it > 0 }?.let { "${f.label} $it" } }
        .joinToString(" · ").ifEmpty { null }

/**
 * 이력(M-05)·통계(M-08) 조회 조건 — 두 탭이 같이 쓴다(2026-12-08). 통계에서 결함 종류를 누르면 [defect] 를 넣고 이력을 연다.
 * [face]·[defect] 가 null 이면 전체. [defect] 는 이력 목록에만 쓴다(통계·요약은 면까지만).
 */
internal data class HistoryCond(
    val period: Period = Period.TODAY,
    val dayText: String = LocalDate.now().toString(),
    val slot: Int? = null,
    val allStations: Boolean = false,
    val face: String? = null,
    val defect: String? = null,
)

/** 면 — 현장에서 부르는 순서. 서버 모델 이름(`GET /classes`)이 이 밖의 면을 주면 뒤에 붙인다 */
internal val FACES = listOf("상면", "하면비닐", "엣지")

/** 면 고르기 순서 — [FACES] 중 서버에 있는 것 먼저, 나머지는 서버 순서대로. 서버 목록이 없으면(조회 실패·옛 서버) [FACES] */
internal fun faceOptions(server: List<String>): List<String> =
    if (server.isEmpty()) FACES else FACES.filter { it in server } + server.filter { it !in FACES }

/**
 * 추이 칸 — 하루(시각 안 고름) 2시간 · 7일·30일 하루 · 전체 한 달. 하루 안의 2시간 하나를 골랐으면 칸이 하나뿐이라 추이를 그리지 않는다(null).
 */
internal fun bucketFor(period: Period, slot: Int?): String? = when {
    period.singleDay -> if (slot == null) "hour2" else null
    period == Period.ALL -> "month"
    else -> "day"
}

/** 서버 추이(검사가 있는 칸만)를 빈 칸 0 으로 채운다 — 하루는 2시간 12칸, 7일·30일은 날짜마다, 전체는 첫 달~마지막 달 */
internal fun fillSeries(points: List<AiStats.SeriesPoint>, bucket: String, q: QueryRange): List<AiStats.SeriesPoint> {
    val keys: List<String> = when (bucket) {
        "hour2" -> q.from?.let { d -> SLOTS.map { "$d %02d".format(Locale.ROOT, it) } } ?: return points
        "day" -> {
            val from = LocalDate.parse(q.from ?: return points); val to = LocalDate.parse(q.to ?: return points)
            generateSequence(from) { it.plusDays(1) }.takeWhile { !it.isAfter(to) }.map { it.toString() }.toList()
        }
        else -> {
            if (points.isEmpty()) return points
            val from = YearMonth.parse(points.first().t); val to = YearMonth.parse(points.last().t)
            generateSequence(from) { it.plusMonths(1) }.takeWhile { !it.isAfter(to) }.map { it.toString() }.toList()
        }
    }
    val byT = points.associateBy { it.t }
    return keys.map { byT[it] ?: AiStats.SeriesPoint(it, 0, 0) }
}

/** 추이 칸 이름 — 2시간 "08시" · 하루 "12-08" · 한 달 "2026-12" */
internal fun seriesLabel(t: String, bucket: String): String = when (bucket) {
    "hour2" -> t.substringAfter(' ') + "시"
    "day" -> t.substring(5)
    else -> t
}

/** 비율 "4.2%" — 분모가 0 이면 "-" */
internal fun pct(n: Int, of: Int): String = if (of == 0) "-" else String.format(Locale.ROOT, "%.1f%%", n * 100.0 / of)

/** AI 판정을 작업자가 틀림이라고 한 비율 — 맞음·틀림으로 확인한 것 중 틀림. 확인한 것이 없으면 null */
internal fun wrongRate(s: AiSummary): Double? {
    val correct = s.feedback[Feedback.CORRECT.code] ?: 0
    val wrong = s.feedback[Feedback.WRONG.code] ?: 0
    return if (correct + wrong == 0) null else wrong.toDouble() / (correct + wrong)
}
