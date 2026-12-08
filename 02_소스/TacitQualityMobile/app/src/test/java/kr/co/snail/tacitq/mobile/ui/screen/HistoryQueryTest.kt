package kr.co.snail.tacitq.mobile.ui.screen

import kr.co.snail.tacitq.mobile.ai.AiSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

/** M-05 조회 조건·요약 문구 — 서버 /products·/summary 에 넘기는 날짜와 화면 문구 */
class HistoryQueryTest {
    private val today = LocalDate.of(2026, 12, 4)

    @Test fun `기간은 오늘을 포함한 날짜 범위 - 전체는 조건 없음`() {
        assertEquals("2026-12-04" to "2026-12-04", Period.TODAY.range(today))
        assertEquals("2026-12-03" to "2026-12-03", Period.YESTERDAY.range(today))
        assertEquals("2026-11-28" to "2026-12-04", Period.WEEK.range(today))
        assertEquals("2026-11-05" to "2026-12-04", Period.MONTH.range(today))
        assertEquals(null to null, Period.ALL.range(today))
    }

    @Test fun `월이 바뀌는 어제`() {
        assertEquals("2026-11-30" to "2026-11-30", Period.YESTERDAY.range(LocalDate.of(2026, 12, 1)))
    }

    @Test fun `날짜 지정은 입력한 날짜 하루 - 틀리면 조회하지 않는다`() {
        val d = LocalDate.of(2026, 11, 20)
        assertEquals(QueryRange("2026-11-20", "2026-11-20"), queryRange(Period.DAY, today, d, null))
        assertNull(queryRange(Period.DAY, today, null, null))
        assertEquals(QueryRange("2026-12-04", "2026-12-04"), queryRange(Period.TODAY, today, null, null))   // 날짜 칸은 날짜 지정만 쓴다
    }

    @Test fun `2시간 단위 시각은 하루짜리 기간에서만 - 7일 30일 전체는 무시`() {
        assertEquals(QueryRange("2026-12-04", "2026-12-04", 8, 10), queryRange(Period.TODAY, today, null, 8))
        assertEquals(QueryRange("2026-12-03", "2026-12-03", 22, 24), queryRange(Period.YESTERDAY, today, null, 22))
        assertEquals(QueryRange("2026-11-20", "2026-11-20", 0, 2), queryRange(Period.DAY, today, LocalDate.of(2026, 11, 20), 0))
        assertEquals(QueryRange("2026-11-28", "2026-12-04"), queryRange(Period.WEEK, today, null, 8))
        assertEquals(QueryRange(null, null), queryRange(Period.ALL, today, null, 8))
    }

    @Test fun `시각 칸은 12개 - 0시부터 22시까지`() {
        assertEquals(12, SLOTS.size)
        assertEquals("00–02시", slotLabel(SLOTS.first())); assertEquals("22–24시", slotLabel(SLOTS.last()))
    }

    @Test fun `날짜 입력 - 두 형식 · 틀린 날짜`() {
        assertEquals(LocalDate.of(2026, 12, 8), parseDay(" 2026-12-08 "))
        assertEquals(LocalDate.of(2026, 12, 8), parseDay("20261208"))
        assertNull(parseDay("2026-13-01")); assertNull(parseDay("12-08")); assertNull(parseDay(""))
    }

    @Test fun `목록 제목의 범위`() {
        assertEquals("오늘", rangeLabel(Period.TODAY, null, null))
        assertEquals("어제 08–10시", rangeLabel(Period.YESTERDAY, null, 8))
        assertEquals("11-20 22–24시", rangeLabel(Period.DAY, LocalDate.of(2026, 11, 20), 22))
        assertEquals("7일", rangeLabel(Period.WEEK, null, 8))
        assertEquals("날짜 없음", rangeLabel(Period.DAY, null, null))
    }

    @Test fun `요약 문구 - 불합격률과 판정 없음`() {
        val s = AiSummary(37, 34, 3, 3.0 / 37, 1, mapOf("NOT_ENTERED" to 5, "UNSURE" to 1, "WRONG" to 0, "CORRECT" to 2, "NONE" to 29))
        assertEquals("37건 · 합격 34 · 불합격 3 (8.1%) · 판정 없음 1", summaryLine(s))
        assertEquals("미입력 5 · 확인필요 1 · 맞음 2", feedbackLine(s))
    }

    @Test fun `0건이면 불합격률 없이 - 확인 상태 줄 없음`() {
        val s = AiSummary(0, 0, 0, null, 0, emptyMap())
        assertEquals("0건 · 합격 0 · 불합격 0", summaryLine(s))
        assertNull(feedbackLine(s))
    }
}
