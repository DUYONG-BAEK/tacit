package kr.co.snail.tacitq.mobile.service

import org.junit.Assert.assertEquals
import org.junit.Test

/** 폰 알림줄 — 실제 연결 상태로 만들고, 다시 붙으면 바로 '정상'으로 돌아온다(2026-12-04: '육안 검사 모드'가 풀리지 않던 문제). */
class StatusLineTest {

    private fun line(edge: Boolean = true, config: Boolean = false, ble: Boolean = true, video: Boolean = true, running: Boolean = true) =
        statusLine(running, "ST-02", 37, edge, config, ble, video)

    @Test fun `검사 전에는 대기 중`() = assertEquals("검사 대기 중", line(running = false))

    @Test fun `모두 붙어 있으면 정상`() = assertEquals("ST-02 · 37건 · 정상", line())

    @Test fun `끊긴 것을 모두 보인다`() =
        assertEquals("ST-02 · 37건 · 끊김: HMD 화면, HMD 영상, AI 서버", line(edge = false, ble = false, video = false))

    @Test fun `HMD 가 다시 붙으면 정상으로 돌아온다`() {
        assertEquals("ST-02 · 37건 · 끊김: HMD 화면", line(ble = false))
        assertEquals("ST-02 · 37건 · 정상", line(ble = true))
    }

    @Test fun `AI 서버 설정 오류는 끊김과 따로`() =
        assertEquals("ST-02 · 37건 · AI 서버 설정 오류 · 끊김: HMD 영상", line(edge = false, config = true, video = false))
}
