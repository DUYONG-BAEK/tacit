package kr.co.snail.tacitq.mobile.hmd

import kotlinx.serialization.json.Json
import kr.co.snail.tacitq.mobile.ai.AiBox
import kr.co.snail.tacitq.mobile.ai.LiveMark
import kr.co.snail.tacitq.mobile.core.Profile
import kr.co.snail.tacitq.mobile.core.Screens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 쪽지 규격 2 견본 — **HMD 앱 `ProtocolSamplesTest.kt` 와 모바일 앱 `ProtocolSamplesTest.kt` 의 이 블록은 글자 하나까지 같아야 한다**
 * (두 앱이 따로 빌드되므로 한 벌을 두 곳에 둔다). 보내는 쪽은 "만든 쪽지 = 견본", 받는 쪽은 "견본을 제대로 해석"을 확인한다.
 * 규격을 바꾸면 이 블록을 양쪽에서 같이 고치고, 쪽지 종류·필드 이름·뜻이 바뀌면 규격 번호(HMD Wire.PROTOCOL = 모바일 HmdProtocol.VERSION)를 올린다.
 * 규격표: 설계서 3장 "BLE 쪽지 규격".
 */
object ProtocolSamples {
    /** 폰 → HMD */
    const val SHOW = """{"cmd":"SHOW","screen":"H-01","seq":7,"ttl_ms":0,"vibrate":0,"fields":{"part_no":"ST-02"}}"""
    const val OVERLAY = """{"cmd":"SHOW","screen":"OVERLAY","seq":8,"ttl_ms":0,"vibrate":0,"fields":{"type":"NET","text":"서버 지연 · 검사 계속","on":"true"}}"""
    const val PING = """{"cmd":"PING","seq":3}"""
    const val HINT = """{"cmd":"HINT","text":"상면 검사 중","tone":"INFO"}"""
    const val LIVE = """{"cmd":"LIVE","d":"NG","l":"칩찍힘","b":[[450,450,550,550]]}"""
    const val LIVE_CLEAR = """{"cmd":"LIVE","d":null}"""
    const val RESULT = """{"cmd":"RESULT","d":"FAIL","l":"칩찍힘","f":"상면"}"""

    /** HMD → 폰 */
    const val ACK = """{"type":"ACK","seq":7,"rendered_at":1700000000000}"""
    const val HELLO = """{"type":"HELLO","proto":2,"app":"0.3.0(3)","video_url":"http://192.168.0.5:8080","camera":"정상 1440×1080","battery":87,"charging":false,"hmd_name":"HMD-1","hmd_id":"a1b2c3d4e5f60718"}"""
}

/** 모바일 쪽: 폰 쪽지 만들기 · ACK·HELLO 해석 */
class ProtocolSamplesTest {
    private val encoder = Json { encodeDefaults = true }                  // HmdRenderer 와 같은 설정

    private fun same(expected: String, actual: ByteArray) = same(expected, actual.decodeToString())
    private fun same(expected: String, actual: String) =
        assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(actual))

    @Test fun `규격 번호`() = assertEquals(2, HmdProtocol.VERSION)

    @Test fun `폰 쪽지를 견본대로 만든다`() {
        same(ProtocolSamples.SHOW, encoder.encodeToString(ShowWire.serializer(), Screens.guide("ST-02", 0, Profile()).toWire(7)))
        same(ProtocolSamples.OVERLAY, encoder.encodeToString(ShowWire.serializer(), Screens.overlay("서버 지연 · 검사 계속").toWire(8)))
        same(ProtocolSamples.PING, PingWire.encode(3))
        same(ProtocolSamples.HINT, HintWire.encode("상면 검사 중", "INFO"))
        // 서버 상자(2000×1200 픽셀) → 영상 기준 0~1000
        val mark = LiveMark("NG", "칩찍힘", listOf(AiBox("칩찍힘", 0.9, listOf(900.0, 540.0, 1100.0, 660.0))), 2000, 1200)
        same(ProtocolSamples.LIVE, LiveWire.encode(mark, marks = true))
        same(ProtocolSamples.LIVE_CLEAR, LiveWire.encode(LiveMark.CLEAR, marks = true))
        same(ProtocolSamples.RESULT, ResultWire.encode("FAIL", "칩찍힘", "상면"))
    }

    @Test fun `HMD 쪽지를 해석한다`() {
        assertEquals(7L, AckWire.seq(ProtocolSamples.ACK.encodeToByteArray()))
        assertNull("ACK 가 아니면 null", AckWire.seq(ProtocolSamples.HELLO.encodeToByteArray()))
        val h = HmdHello.parse(ProtocolSamples.HELLO.encodeToByteArray())!!
        assertEquals(HmdHello("http://192.168.0.5:8080", "정상 1440×1080", 87, false, "HMD-1", "a1b2c3d4e5f60718", 2, "0.3.0(3)"), h)
        assertNull("규격이 같으면 알리지 않는다", HmdProtocol.mismatch(h))
    }
}
