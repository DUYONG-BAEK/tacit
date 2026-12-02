package kr.co.snail.tacitq.hmd

import kotlinx.serialization.json.Json
import kr.co.snail.tacitq.hmd.protocol.Downlink
import kr.co.snail.tacitq.hmd.protocol.Wire
import org.junit.Assert.assertEquals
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

/** HMD 쪽: 폰 쪽지 해석 · ACK·HELLO 만들기 */
class ProtocolSamplesTest {
    private fun same(expected: String, actual: ByteArray) =
        assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(actual.decodeToString()))

    private fun parse(s: String) = Wire.parse(s.encodeToByteArray())

    @Test fun `규격 번호`() = assertEquals(2, Wire.PROTOCOL)

    @Test fun `폰 쪽지를 해석한다`() {
        val show = (parse(ProtocolSamples.SHOW) as Downlink.Show).wire
        assertEquals(listOf("H-01", 7L, 0L, mapOf("part_no" to "ST-02")), listOf(show.screen, show.seq, show.ttlMs, show.fields))
        val overlay = (parse(ProtocolSamples.OVERLAY) as Downlink.Show).wire
        assertEquals("OVERLAY", overlay.screen); assertEquals("true", overlay.fields["on"])
        assertEquals(Downlink.Ping(3), parse(ProtocolSamples.PING))
        assertEquals(Downlink.Hint("상면 검사 중", "INFO"), parse(ProtocolSamples.HINT))
        assertEquals(Downlink.Live("NG", "칩찍힘", listOf(listOf(450, 450, 550, 550))), parse(ProtocolSamples.LIVE))
        assertEquals(Downlink.Live(null), parse(ProtocolSamples.LIVE_CLEAR))
        assertEquals(Downlink.Result("FAIL", "칩찍힘", "상면"), parse(ProtocolSamples.RESULT))
    }

    @Test fun `ACK·HELLO 를 견본대로 만든다`() {
        same(ProtocolSamples.ACK, Wire.ack(7, 1_700_000_000_000))
        same(ProtocolSamples.HELLO, Wire.hello("http://192.168.0.5:8080", "정상 1440×1080", 87, false, "HMD-1", "a1b2c3d4e5f60718", "0.3.0(3)"))
    }
}
