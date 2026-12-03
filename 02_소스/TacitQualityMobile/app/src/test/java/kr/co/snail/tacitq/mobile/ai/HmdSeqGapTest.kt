package kr.co.snail.tacitq.mobile.ai

import org.junit.Assert.assertEquals
import org.junit.Test

class HmdSeqGapTest {
    @Test fun `이어진 순번은 빠짐 없음`() {
        val g = HmdSeqGap()
        (1L..50L).forEach(g::on)
        assertEquals(0L, g.take())
    }

    @Test fun `건너뛴 순번만큼 센다 — take 하면 0부터`() {
        val g = HmdSeqGap()
        listOf(1L, 2L, 5L, 6L, 10L).forEach(g::on)
        assertEquals(5L, g.take())          // 3·4 · 7·8·9
        g.on(11L)
        assertEquals(0L, g.take())
    }

    @Test fun `첫 장 · 순번 없음(0) · HMD 재시작(순번 줄어듦)은 빠짐이 아니다`() {
        val g = HmdSeqGap()
        g.on(500L)                          // 연결 뒤 첫 장 — 앞을 모른다
        g.on(0L)                            // X-Seq 없는 파트
        g.on(501L)
        g.on(1L)                            // HMD 앱 재시작
        g.on(2L)
        assertEquals(0L, g.take())
    }
}
