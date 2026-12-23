package kr.co.snail.tacitq.mobile.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** AI 서버 연결 — 응답 코드로 아는 설정 오류 · WebSocket 주소 */
class AiServerTest {

    @Test fun `연결 중 응답 코드로 설정 오류를 안다`() {
        assertTrue("/ws 가 없는 주소는 403·404", AiServer.wsHandshakeError(404, "http://x:8080")!!.contains("8000"))
        assertTrue(AiServer.wsHandshakeError(403, "http://x:8080") != null)
        assertNull(AiServer.wsHandshakeError(500, "http://x:8000"))
        assertTrue(AiServer.wsCloseError(4403)!!.contains("스테이션"))
        assertTrue(AiServer.wsCloseError(4422) != null)
        assertTrue("다른 폰에 밀려남 — 다시 연결하지 않는다", AiServer.wsCloseError(AiServer.REPLACED)!!.contains("다른 폰"))
        assertEquals(4409, AiServer.REPLACED)
        assertNull("4503 은 다시 연결", AiServer.wsCloseError(4503))
        assertNull(AiServer.wsCloseError(1000))
    }

    @Test fun `판정 서버 WebSocket 주소`() {
        assertEquals("ws://192.168.1.11:8000/ws?station=ST-02&mode=manual", AiServer.wsUrl("http://192.168.1.11:8000/", "ST-02", "manual"))
        assertEquals("wss://srv/ws?station=A+B&mode=auto", AiServer.wsUrl("https://srv", "A B", "auto"))
    }
}
