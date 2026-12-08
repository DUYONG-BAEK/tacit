package kr.co.snail.tacitq.mobile.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 구간별 지연 — 폰이 넣은 k번째 장 ↔ 서버 inspect seq k */
class LatencyMeterTest {

    @Test fun `넣은 순서와 서버 순번으로 맞춰 구간 지연을 잰다`() {
        val m = LatencyMeter()
        m.reset()
        m.onPushed(capturedAt = 1_000, receivedAt = 1_100)       // seq 1
        m.onPushed(capturedAt = 1_125, receivedAt = 1_245)       // seq 2
        m.onInspect(seq = 1, now = 1_400)                         // 판정 300 · HMD 100
        m.onInspect(seq = 2, now = 1_745)                         // 판정 500 · HMD 120
        val s = m.take()!!
        assertEquals(2, s.samples)
        assertEquals(400L, s.judgeAvgMs)
        assertEquals(500L, s.judgeMaxMs)
        assertEquals(110L, s.hmdAvgMs)
        assertEquals(120L, s.hmdMaxMs)
        assertEquals(0, s.unmatched)
        assertNull("꺼내면 비운다", m.take())
    }

    @Test fun `서버가 건너뛴 순번은 그 장으로 맞춘다`() {
        val m = LatencyMeter()
        repeat(3) { m.onPushed(capturedAt = it * 100L, receivedAt = it * 100L + 50) }
        m.onInspect(seq = 3, now = 600)                           // seq 1·2 는 서버가 건너뜀 — 3번째 장(폰 수신 250)
        assertEquals(350L, m.take()!!.judgeAvgMs)
    }

    @Test fun `넣은 기록이 없는 순번은 따로 센다`() {
        val m = LatencyMeter(keep = 2)
        repeat(3) { m.onPushed(capturedAt = 0, receivedAt = 0) }  // seq 1 은 밀려남
        m.onInspect(seq = 1, now = 10)
        m.onInspect(seq = 9, now = 10)
        val s = m.take()!!
        assertEquals(0, s.samples)
        assertEquals(2, s.unmatched)
        assertTrue(s.line().contains("맞출 수 없는 순번 2개"))
    }

    @Test fun `새 연결이면 순번을 1부터 다시 센다`() {
        val m = LatencyMeter()
        m.onPushed(capturedAt = 0, receivedAt = 0)
        m.onPushed(capturedAt = 0, receivedAt = 0)
        m.reset()
        m.onPushed(capturedAt = 0, receivedAt = 5_000)
        m.onInspect(seq = 1, now = 5_200)
        assertEquals(200L, m.take()!!.judgeAvgMs)
    }
}
