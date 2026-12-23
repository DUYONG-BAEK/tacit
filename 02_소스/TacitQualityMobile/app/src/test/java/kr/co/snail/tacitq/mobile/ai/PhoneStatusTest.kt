package kr.co.snail.tacitq.mobile.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kr.co.snail.tacitq.mobile.hmd.HmdHello
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** 폰 상태 메시지 — server/API.md §3.6 모양 그대로 */
class PhoneStatusTest {

    private val base = PhoneStatus(
        phoneApp = "0.3.0(4)", device = "SM-X-abc123", station = "ST-02", mode = "manual", liveMarks = true,
        hmdBle = "HMD 연결됨", hmdConnected = true, hmdPeer = "HMD-1(AA:BB)", hmdVideo = true,
        hmd = HmdHello("http://10.0.0.2:8080", "정상", 12, false, "HMD-1", "a1b2c3d4", 2, "0.3.0(3)"),
        protocolMismatch = null, hudScreen = "H-01", hudFields = mapOf("part_no" to "ST-02"),
        hint = "상면 검사 중" to "INFO", overlay = null, result = PhoneStatus.Result("FAIL", "찍힘", "상면"),
        alerts = listOf("알림"),
    )

    @Test fun 서버가_읽는_모양() {
        val o = Json.parseToJsonElement(base.json(received = 120, sent = 118)).jsonObject
        assertEquals("status", o["type"]!!.jsonPrimitive.content)
        assertEquals(PhoneStatus.VERSION.toString(), o["v"]!!.jsonPrimitive.content)
        val hmd = o["hmd"]!!.jsonObject
        assertEquals("a1b2c3d4", hmd["id"]!!.jsonPrimitive.content)               // 서버가 products.hmd_id 로 남긴다
        assertEquals("12", hmd["battery"]!!.jsonPrimitive.content)
        assertEquals("true", hmd["battery_low"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, hmd["protocol_mismatch"])
        assertEquals("manual", o["settings"]!!.jsonObject["mode"]!!.jsonPrimitive.content)
        val hud = o["hud"]!!.jsonObject
        assertEquals("ST-02", hud["fields"]!!.jsonObject["part_no"]!!.jsonPrimitive.content)
        assertEquals("INFO", hud["hint"]!!.jsonObject["tone"]!!.jsonPrimitive.content)
        assertEquals("찍힘", hud["result"]!!.jsonObject["label"]!!.jsonPrimitive.content)
        assertEquals("118", o["link"]!!.jsonObject["sent"]!!.jsonPrimitive.content)
        assertEquals("알림", o["alerts"]!!.jsonArray.single().jsonPrimitive.content)
    }

    @Test fun HMD_를_아직_모르면_null() {
        val s = base.copy(hmd = null, hmdConnected = false, hmdPeer = null, hint = null, result = null, hudScreen = null, hudFields = emptyMap())
        val o = Json.parseToJsonElement(s.json(0, 0)).jsonObject
        val hmd = o["hmd"]!!.jsonObject
        assertEquals(JsonNull, hmd["id"]); assertEquals(JsonNull, hmd["battery"]); assertEquals(JsonNull, hmd["peer"])
        assertEquals("false", hmd["battery_low"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, o["hud"]!!.jsonObject["hint"]); assertEquals(JsonNull, o["hud"]!!.jsonObject["result"])
    }

    @Test fun 영상_장수는_바뀜_비교에_들지_않는다() {
        assertEquals(base, base.copy())                                          // 같은 값이면 5초마다만 보낸다
        assertNotEquals(base.json(1, 1), base.json(2, 2))
        assertNotEquals(base, base.copy(hmdVideo = false))
    }
}
