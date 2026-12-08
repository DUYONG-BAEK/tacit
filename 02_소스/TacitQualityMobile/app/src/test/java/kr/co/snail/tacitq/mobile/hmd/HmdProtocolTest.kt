package kr.co.snail.tacitq.mobile.hmd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 쪽지 규격 번호 비교 — 연결할 때마다 HELLO proto 로 */
class HmdProtocolTest {
    @Test fun `같으면 알리지 않는다`() {
        assertNull(HmdProtocol.mismatch(HmdHello(null, proto = HmdProtocol.VERSION, app = "0.3.0(3)")))
        assertEquals("2", HmdProtocol.text(HmdHello(null, proto = 2, app = "0.3.0(3)")))       // 앱 버전은 versions 에 따로
    }

    @Test fun `옛 HMD 앱은 번호가 없어 1 로 보고 업데이트를 알린다`() {
        val m = HmdProtocol.mismatch(HmdHello("http://x:8080"))!!
        assertTrue(m, m.contains("HMD 1") && m.contains("HMD 앱을 업데이트") && m.contains("옛 HMD 앱"))
        assertEquals("HMD 1 ≠ 폰 2 — 앱 업데이트 필요", HmdProtocol.text(HmdHello(null)))
    }

    @Test fun `HMD 가 더 새것이면 폰 앱을 업데이트하라고 한다`() {
        assertTrue(HmdProtocol.mismatch(HmdHello(null, proto = 3, app = "0.4.0(4)"))!!.contains("폰 앱을 업데이트"))
    }

    @Test fun `HELLO 가 아직 없으면 줄표`() = assertEquals("-", HmdProtocol.text(null))

    @Test fun `앱 버전 - 폰과 HMD`() {
        assertEquals("폰 0.3.0(4) · HMD 0.5.1(7)", HmdProtocol.versions("0.3.0(4)", HmdHello(null, proto = 2, app = "0.5.1(7)")))
        assertEquals("폰 0.3.0(4) · HMD -", HmdProtocol.versions("0.3.0(4)", null))
        assertEquals("폰 0.3.0(4) · HMD 검사 시작 후", HmdProtocol.versions("0.3.0(4)", null, "검사 시작 후"))
        assertEquals("폰 0.3.0(4) · HMD 알 수 없음 (옛 HMD 앱)", HmdProtocol.versions("0.3.0(4)", HmdHello(null)))
    }
}
