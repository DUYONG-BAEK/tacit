package kr.co.snail.tacitq.mobile.ai

import kr.co.snail.tacitq.mobile.ai.VideoTransport.Server
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 영상 전송 선택 — 서버 종류 판별 · 포트 실수 문구 · WebSocket 주소 */
class VideoTransportTest {

    @Test fun `openapi 제목으로 게이트웨이와 판정 서버를 가른다`() {
        assertEquals(Server.GATEWAY, VideoTransport.server("""{"openapi":"3.1.0","info":{"title":"A4 WebRTC gateway","version":"0.1.0"}}"""))
        assertEquals(Server.API, VideoTransport.server("""{"info":{"title":"Product defect inspection"}}"""))
        assertEquals(Server.UNKNOWN, VideoTransport.server("""{"info":{"title":"다른 서버"}}"""))
        assertEquals(Server.UNKNOWN, VideoTransport.server("<html>"))
    }

    @Test fun `고른 전송과 서버가 다르면 포트를 고치라는 문구`() {
        val jpegOnGateway = VideoTransport.mismatch(VideoTransport.JPEG, Server.GATEWAY, "http://192.168.1.11:8080")!!
        assertTrue(jpegOnGateway, jpegOnGateway.contains(":8080") && jpegOnGateway.contains("8000"))
        val webrtcOnApi = VideoTransport.mismatch(VideoTransport.COMPRESSED, Server.API, "http://192.168.1.11:8000")!!
        assertTrue(webrtcOnApi, webrtcOnApi.contains(":8000") && webrtcOnApi.contains("8080"))
        assertNull(VideoTransport.mismatch(VideoTransport.JPEG, Server.API, "http://x:8000"))
        assertNull(VideoTransport.mismatch(VideoTransport.COMPRESSED, Server.GATEWAY, "http://x:8080"))
        assertNull("모르면 막지 않는다", VideoTransport.mismatch(VideoTransport.JPEG, Server.UNKNOWN, "http://x:8080"))
    }

    @Test fun `연결 중 응답 코드로 포트 실수를 안다`() {
        assertTrue(VideoTransport.offerError(404, "http://x:8000")!!.contains("판정 서버"))
        assertTrue(VideoTransport.offerError(405, "http://x:8000") != null)
        assertNull(VideoTransport.offerError(503, "http://x:8080"))
        assertTrue("게이트웨이는 /ws 를 403 으로 거절", VideoTransport.wsHandshakeError(403, "http://x:8080")!!.contains("게이트웨이"))
        assertNull(VideoTransport.wsHandshakeError(500, "http://x:8080"))
        assertTrue(VideoTransport.wsCloseError(4403)!!.contains("스테이션"))
        assertTrue(VideoTransport.wsCloseError(4422) != null)
        assertNull("4503 은 다시 연결", VideoTransport.wsCloseError(4503))
        assertNull(VideoTransport.wsCloseError(1000))
    }

    @Test fun `판정 서버 WebSocket 주소`() {
        assertEquals("ws://192.168.1.11:8000/ws?station=ST-02&mode=manual", VideoTransport.wsUrl("http://192.168.1.11:8000/", "ST-02", "manual"))
        assertEquals("wss://srv/ws?station=A+B&mode=auto", VideoTransport.wsUrl("https://srv", "A B", "auto"))
    }
}
