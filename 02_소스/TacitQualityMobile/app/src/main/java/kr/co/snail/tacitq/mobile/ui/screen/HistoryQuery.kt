package kr.co.snail.tacitq.mobile.ui.screen

import kr.co.snail.tacitq.mobile.ai.AiSummary
import kr.co.snail.tacitq.mobile.ai.Feedback
import java.time.LocalDate
import java.util.Locale

/** M-05 기간 — 검사 시작 날짜 범위. 서버 `/products`·`/summary` 의 from·to(둘 다 포함, 서버 시간대 기준) */
internal enum class Period(val label: String) {
    TODAY("오늘"), YESTERDAY("어제"), WEEK("7일"), MONTH("30일"), ALL("전체");

    /** from to to (yyyy-MM-dd). 전체면 둘 다 null */
    fun range(today: LocalDate): Pair<String?, String?> = when (this) {
        TODAY -> today to today
        YESTERDAY -> today.minusDays(1) to today.minusDays(1)
        WEEK -> today.minusDays(6) to today
        MONTH -> today.minusDays(29) to today
        ALL -> null to null
    }.let { (from, to) -> from?.toString() to to?.toString() }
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
