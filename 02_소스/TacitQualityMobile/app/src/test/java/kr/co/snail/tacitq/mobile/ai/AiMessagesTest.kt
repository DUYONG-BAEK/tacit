package kr.co.snail.tacitq.mobile.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** AI 서버 메시지 해석 — 2026-11-03 규격 §3·§4.1 예시 그대로. */
class AiMessagesTest {

    @Test fun `searching 은 reason 이 있든 없든 해석한다`() {
        assertEquals(AiMsg.Searching("no_product"), AiMessages.parse("""{ "state": "searching", "reason": "no_product" }"""))
        assertEquals(AiMsg.Searching(null), AiMessages.parse("""{"state":"searching"}"""))
    }

    @Test fun `inspect NG 예시를 모두 읽는다`() {
        val m = AiMessages.parse("""
            {
              "state": "inspect", "seq": 30, "frame_size": [1920, 1080],
              "decision": "NG", "defect_label": "칩찍힘", "score": 0.72, "threshold": 0.25,
              "products": [ { "label": "상면", "conf": 0.91, "box": [402.0, 130.5, 1510.2, 1002.8] } ],
              "detections": [ { "label": "칩찍힘", "conf": 0.72, "box": [1102.7, 977.6, 1109.7, 984.0] } ],
              "result_id": "c311ab4b00e5-000030",
              "overlay_url": "/results/c311ab4b00e5-000030/overlay"
            }""")
        assertEquals(
            AiMsg.Inspect(
                seq = 30, frameW = 1920, frameH = 1080, decision = "NG", defectLabel = "칩찍힘",
                score = 0.72, threshold = 0.25,
                products = listOf(AiBox("상면", 0.91, listOf(402.0, 130.5, 1510.2, 1002.8))),
                detections = listOf(AiBox("칩찍힘", 0.72, listOf(1102.7, 977.6, 1109.7, 984.0))),
                resultId = "c311ab4b00e5-000030", overlayUrl = "/results/c311ab4b00e5-000030/overlay",
            ),
            m,
        )
    }

    @Test fun `inspect OK 는 결함 없음 result_id 없음`() {
        val m = AiMessages.parse("""{"state":"inspect","seq":29,"frame_size":[1920,1080],"decision":"OK",
            "defect_label":null,"score":0,"threshold":0.25,
            "products":[{"label":"엣지","conf":0.8,"box":[1,2,3,4]}],"detections":[],"result_id":null,"overlay_url":null}""")
        m as AiMsg.Inspect
        assertEquals("OK", m.decision)
        assertNull(m.defectLabel); assertNull(m.resultId); assertNull(m.overlayUrl)
        assertEquals(0.0, m.score, 0.0)
        assertTrue(m.detections.isEmpty())
        assertEquals(listOf(1.0, 2.0, 3.0, 4.0), m.products.single().box)
    }

    @Test fun `모르는 필드는 무시하고 모르는 state 와 깨진 글은 Unknown`() {
        val m = AiMessages.parse("""{"state":"inspect","seq":1,"frame_size":[640,480],"decision":"NG","score":0.26,
            "threshold":0.25,"products":[],"detections":[{"label":"이물찍힘","conf":0.26,"box":[1,1,2,2],"새필드":1}],
            "result_id":"x","overlay_url":"/results/x/overlay","새필드":{"a":1}}""")
        assertEquals("NG", (m as AiMsg.Inspect).decision)
        assertTrue(AiMessages.parse("""{"state":"hold","collected":3}""") is AiMsg.Unknown)     // 이전 규격
        assertTrue(AiMessages.parse("깨진 글") is AiMsg.Unknown)
        assertTrue(AiMessages.parse("""{"state":"inspect","seq":1}""") is AiMsg.Unknown)       // frame_size·decision 없음
    }

    @Test fun `결과 조회 응답은 detections 와 frame_size 를 읽는다`() {
        val v = AiMessages.parseResult("""{"result_id":"c311ab4b00e5-000030","station_id":"ST-02","status":"done",
            "decision":"NG","defect_label":"칩찍힘","score":0.72,"scores":[0.72],"threshold":0.25,
            "detections":[{"label":"칩찍힘","conf":0.72,"box":[1102.7,977.6,1109.7,984.0]}],
            "frame_size":[1920,1080],"overlay_url":"/results/c311ab4b00e5-000030/overlay",
            "captured_at":"2026-11-03T15:04:47.691+09:00","result_at":"2026-11-03T15:04:47.691+09:00","alert":null}""")
        assertEquals("c311ab4b00e5-000030", v.resultId)
        assertEquals("NG", v.decision)
        assertEquals(1920 to 1080, v.frameW to v.frameH)
        assertEquals("칩찍힘", v.detections.single().label)
        assertEquals("/results/c311ab4b00e5-000030/overlay", v.overlayUrl)
    }

    @Test fun `inspect 면 검사 필드 - 없으면 기본값`() {
        val m = AiMessages.parse("""{"state":"inspect","seq":3,"frame_size":[1920,1440],"decision":"OK","defect_label":null,
            "score":0,"threshold":0.4,"products":[],"detections":[],"result_id":null,"overlay_url":null,
            "product_id":"abc-p0002","face":"상면","count":3,"rx_at":1762390000123}""") as AiMsg.Inspect
        assertEquals("abc-p0002", m.productId)
        assertEquals("상면", m.face); assertEquals(3, m.count)
        assertEquals(1762390000123L, m.rxAt)
        val old = AiMessages.parse("""{"state":"inspect","seq":3,"frame_size":[1920,1080],"decision":"OK","defect_label":null,
            "score":0,"threshold":0.4,"products":[],"detections":[],"result_id":null,"overlay_url":null}""") as AiMsg.Inspect
        assertEquals(null, old.productId); assertEquals(null, old.face); assertEquals(0, old.count); assertEquals(null, old.rxAt)
    }

    @Test fun `면 검사 product_end 를 읽는다`() {
        val m = AiMessages.parse("""{"state":"product_end","product_id":"c311-p0008","face":"하면비닐","started_at":"a","ended_at":"b",
            "end_reason":"done","decision":"FAIL","ai_decision":"NG","defect_label":"비닐찍힘","frames":5,"defect_frames":1,
            "best_seq":42,"best_result_id":null,"result_ids":[],"threshold":0.25,"feedback_mode":"auto","feedback":"NONE"}""") as AiMsg.ProductEnd
        val p = m.product
        assertEquals("하면비닐", p.face); assertEquals(42L, p.bestSeq); assertEquals("done", p.endReason)
        assertEquals(false, p.pass); assertEquals(5, p.frames); assertEquals(null, p.bestResultId)
    }

    @Test fun `결함 프레임 목록 defect_seqs 를 읽는다 — 없으면 빈 목록`() {
        val m = AiMessages.parse("""{"state":"product_end","product_id":"c311-p0009","face":"상면","end_reason":"done",
            "decision":"FAIL","ai_decision":"NG","defect_label":"칩찍힘","frames":8,"defect_frames":3,"best_seq":105,
            "defect_seqs":[101,103,105],"best_result_id":null,"result_ids":[],"threshold":0.3}""") as AiMsg.ProductEnd
        assertEquals(listOf(101L, 103L, 105L), m.product.defectSeqs)
        val page = AiMessages.parseProducts("""{"items":[{"product_id":"a","decision":"FAIL","defect_seqs":[7,9]},
            {"product_id":"b","decision":"FAIL"}],"next_before":null}""")
        assertEquals(listOf(7L, 9L), page.items[0].defectSeqs)
        assertEquals(emptyList<Long>(), page.items[1].defectSeqs)   // 옛 서버·옛 기록
    }

    @Test fun `product_end 를 읽는다`() {
        val m = AiMessages.parse("""{"state":"product_end","product_id":"c311-p0007","started_at":"2026-11-06T10:12:03.120+09:00",
            "ended_at":"2026-11-06T10:12:09.870+09:00","end_reason":"gap","decision":"FAIL","ai_decision":"NG","defect_label":"칩찍힘",
            "frames":61,"defect_frames":7,"faces":{"상면":30,"엣지":22,"하면비닐":9},"faces_seen":["상면","엣지","하면비닐"],
            "complete":true,"best_result_id":"c311-000123","result_ids":["c311-000123","c311-000131"],"threshold":0.4,
            "feedback_mode":"manual","feedback":"NOT_ENTERED"}""") as AiMsg.ProductEnd
        val p = m.product
        assertEquals("c311-p0007", p.productId); assertEquals("FAIL", p.decision); assertEquals(false, p.pass)
        assertEquals("NG", p.aiDecision); assertEquals(61, p.frames); assertEquals(7, p.defectFrames)
        assertEquals(true, p.complete); assertEquals("c311-000123", p.bestResultId)
        assertEquals(listOf("c311-000123", "c311-000131"), p.resultIds)
        assertEquals("manual", p.feedbackMode); assertEquals("NOT_ENTERED", p.feedback)
    }

    @Test fun `제품 목록·상세·프레임·저장소 응답`() {
        val page = AiMessages.parseProducts("""{"items":[{"product_id":"a-p0002","station_id":"ST-02","started_at":"x","ended_at":null,
            "decision":null,"ai_decision":null,"defect_label":null,"frames":0,"defect_frames":0,"complete":false,"best_result_id":null,
            "feedback_mode":"auto","feedback":"NONE","feedback_at":null}],"next_before":"a-p0002"}""")
        assertEquals("a-p0002", page.nextBefore); assertEquals(null, page.items.single().decision); assertEquals("NONE", page.items.single().feedback)
        val d = AiMessages.parseProduct("""{"product_id":"a-p0001","decision":"PASS","feedback":"WRONG","feedback_log":[
            {"before":"NOT_ENTERED","after":"UNSURE","source":"live","device":"SM-1","changed_at":"t1"},
            {"before":"UNSURE","after":"WRONG","source":"history","device":null,"changed_at":"t2"}]}""")
        assertEquals(true, d.pass)
        assertEquals(listOf("UNSURE", "WRONG"), d.feedbackLog.map { it.after }); assertEquals(null, d.feedbackLog[1].device)
        val f = AiMessages.parseFrames("""{"items":[{"seq":12,"ts":"t","decision":"NG","score":0.8,"defect_label":"칩찍힘",
            "products":[],"detections":[{"label":"칩찍힘","conf":0.8,"box":[1,2,3,4]}],"frame_size":[1920,1440],"result_id":"r","has_image":true}],"total":61}""")
        assertEquals(61, f.total); assertEquals(12L, f.items.single().seq); assertEquals(1440, f.items.single().frameH); assertTrue(f.items.single().hasImage)
        val s = AiMessages.parseStorage("""{"measured_at":null,"disk_total_bytes":2000,"disk_used_bytes":500,"disk_free_bytes":1500,
            "data_bytes":null,"per_day_bytes":[]}""")
        assertEquals(1500L, s.diskFree); assertTrue(s.data.isEmpty())
        val s2 = AiMessages.parseStorage("""{"measured_at":"t","disk_total_bytes":1,"disk_used_bytes":1,"disk_free_bytes":0,
            "data_bytes":{"product_frames":312122,"logs":7},"per_day_bytes":[{"date":"2026-11-06","bytes":338031}]}""")
        assertEquals(312122L, s2.data["product_frames"]); assertEquals(listOf("2026-11-06" to 338031L), s2.perDay)
    }

    @Test fun `요약 응답 - 0건이면 불합격률 null`() {
        val s = AiMessages.parseSummary("""{"total":5,"pass":2,"fail":3,"fail_rate":0.6,"incomplete":1,
            "feedback":{"CORRECT":1,"WRONG":1,"UNSURE":1,"NOT_ENTERED":1,"NONE":1}}""")
        assertEquals(listOf(5, 2, 3, 1), listOf(s.total, s.pass, s.fail, s.incomplete))
        assertEquals(0.6, s.failRate!!, 1e-9); assertEquals(1, s.feedback["NOT_ENTERED"])
        val e = AiMessages.parseSummary("""{"total":0,"pass":0,"fail":0,"fail_rate":null,"incomplete":0,"feedback":{}}""")
        assertNull(e.failRate); assertTrue(e.feedback.isEmpty())
    }

    @Test fun 통계와_면_결함_이름() {
        val s = AiMessages.parseStats("""{"summary":{"total":4,"pass":2,"fail":2,"fail_rate":0.5,"incomplete":0,
            "feedback":{"NONE":4}},
            "faces":[{"face":"상면","total":3,"pass":1,"fail":2},{"face":null,"total":1,"pass":1,"fail":0}],
            "defects":[{"label":"스크래치","count":2,"faces":{"상면":1,"-":1}}],
            "series":[{"t":"2026-12-08 08","total":4,"fail":2}],
            "stations":[{"station_id":"ST-01","total":4,"fail":2}]}""")
        assertEquals(0.5, s.summary.failRate!!, 1e-9)
        assertEquals(listOf("상면", null), s.faces.map { it.face }); assertEquals(2, s.faces[0].fail)
        assertEquals(mapOf("상면" to 1, "-" to 1), s.defects.single().faces)
        assertEquals("2026-12-08 08", s.series.single().t); assertEquals("ST-01", s.stations.single().stationId)
        val c = AiMessages.parseClasses("""{"faces":["엣지","상면","하면비닐"],"defects":["칩찍힘","크랙"]}""")
        assertEquals(listOf("엣지", "상면", "하면비닐"), c.faces); assertEquals(listOf("칩찍힘", "크랙"), c.defects)
    }

    @Test fun 다른_화면에서_바뀐_피드백() {
        assertEquals(AiMsg.Feedback("abc-p0002", "WRONG", "2026-12-23T10:00:00.000+09:00"),
            AiMessages.parse("""{"state":"feedback","product_id":"abc-p0002","feedback":"WRONG","feedback_at":"2026-12-23T10:00:00.000+09:00"}"""))
        assertEquals(AiMsg.Feedback("p", "CORRECT", null), AiMessages.parse("""{"state":"feedback","product_id":"p","feedback":"CORRECT","feedback_at":null}"""))
        assertTrue("필수 값이 없으면 모르는 메시지", AiMessages.parse("""{"state":"feedback","product_id":"p"}""") is AiMsg.Unknown)
    }
}
