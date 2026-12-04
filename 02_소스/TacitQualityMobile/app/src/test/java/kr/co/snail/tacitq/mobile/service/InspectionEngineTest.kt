package kr.co.snail.tacitq.mobile.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kr.co.snail.tacitq.mobile.core.AppState
import kr.co.snail.tacitq.mobile.core.Event
import kr.co.snail.tacitq.mobile.core.Mode
import kr.co.snail.tacitq.mobile.core.Profile
import kr.co.snail.tacitq.mobile.core.ShowCommand
import kr.co.snail.tacitq.mobile.model.Verdict
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections
import java.util.concurrent.Executors

/**
 * 서비스 엔진 단위 시험 — 개발가이드 §2 "완료 확인". 실제 멀티스레드로 노트북에서 검증한다.
 *
 * 핵심: 서로 다른 스레드에서 밀어넣어도 (1) 유실이 없고 (2) 처리 순서가 섞이지 않는다.
 * 덤으로 상태 기계(C3) → 화면(C4)·상태 스냅샷 배선이 실제로 도는지 확인한다.
 */
class InspectionEngineTest {

    /** 스레드 안전하게 이펙트를 기록하는 가짜 싱크. */
    private class RecordingSinks : EffectSinks {
        val shows = Collections.synchronizedList(mutableListOf<ShowCommand>())
        val snapshots = Collections.synchronizedList(mutableListOf<AppState>())
        val vibrates = Collections.synchronizedList(mutableListOf<Int>())
        override suspend fun show(cmd: ShowCommand) { shows += cmd }
        override fun vibrate(times: Int) { vibrates += times }
        override suspend fun snapshot(state: AppState) { snapshots += state }
    }

    private class Harness(initial: AppState) {
        private val stateExec = Executors.newSingleThreadExecutor()
        private val effectExec = Executors.newFixedThreadPool(4)
        private val stateScope = CoroutineScope(stateExec.asCoroutineDispatcher())
        private val effectScope = CoroutineScope(effectExec.asCoroutineDispatcher())
        val sinks = RecordingSinks()
        val engine = InspectionEngine(sinks, initial, stateScope, effectScope).also { it.start() }
        fun close() {
            engine.close(); stateScope.cancel(); effectScope.cancel()
            stateExec.shutdownNow(); effectExec.shutdownNow()
        }
    }

    private fun running() = Harness(AppState(mode = Mode.RUNNING, station = "ST-02"))

    private fun judge(seq: Long, id: String, v: Verdict, agree: Double = 1.0) = Event.JudgeResult(
        seq = seq, partId = id, verdict = v, severity = if (v == Verdict.FAIL) "CRITICAL" else null,
        confidence = 0.95, agreeRate = agree, evidence = "찍힘", frameRef = null, bbox = null,
        capturedEndAt = 1_000, arrivedAt = 1_400,
    )

    private fun waitUntil(timeoutMs: Long = 3_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > end) fail("조건 미충족(타임아웃 ${timeoutMs}ms)")
            Thread.sleep(2)
        }
    }

    /** 완료 확인 ② — 서로 다른 스레드 8개에서 1000건을 밀어넣어도 하나도 유실되지 않는다(이벤트마다 상태 스냅샷 1번). */
    @Test fun `여러 스레드에서 밀어넣어도 유실 없이 모두 처리된다`() {
        val h = running()
        try {
            val threads = 8; val per = 125
            (0 until threads).map {
                Thread { repeat(per) { h.engine.send(Event.EdgeRecovered) } }
            }.onEach { it.start() }.forEach { it.join() }

            waitUntil { h.sinks.snapshots.size == threads * per }
            assertEquals("유실 0건", threads * per, h.sinks.snapshots.size)
        } finally { h.close() }
    }

    /** 완료 확인 ① — 한 스레드가 보낸 순서 그대로 처리된다(채널 FIFO + 단일 소비자). 순서가 섞이면 R06 이 판정을 버려 건수가 모자란다. */
    @Test fun `이벤트는 보낸 순서대로 처리된다`() {
        val h = running()
        try {
            (1..100).forEach { h.engine.send(judge(it.toLong(), "idx-$it", Verdict.PASS)) }
            waitUntil { h.sinks.snapshots.size == 100 }
            assertEquals((1..100).toList(), h.sinks.snapshots.map { it.doneCount })
        } finally { h.close() }
    }

    /** 배선 — AI 서버 제품 구간 1건이 엔진을 거쳐 건수에 들어간다. 판정 화면·진동은 없다(2026-11-03). 폰 기록은 없다(2026-12-04). */
    @Test fun `제품 구간 1건이 엔진을 거쳐 건수에 들어간다`() {
        val h = running()
        try {
            h.engine.send(Event.ShiftStarted("ST-02", Profile()))
            h.engine.send(judge(1, "ST-02-1000", Verdict.FAIL).copy(aiDecision = "NG", defectLabel = "칩찍힘",
                resultIds = listOf("r-2", "r-1"), frames = 12, defectFrames = 3))
            waitUntil { h.sinks.snapshots.size == 2 }
            val last = h.sinks.snapshots.last()
            assertEquals("ST-02" to 1, last.station to last.doneCount)
            assertEquals(Verdict.FAIL, last.parts["ST-02-1000"]!!.verdict)
            Thread.sleep(50)
            assertTrue("진동 없음", h.sinks.vibrates.isEmpty())
            assertTrue("판정 화면 없음", h.sinks.shows.none { it.screen == "H-02" || it.screen == "H-03" })
        } finally { h.close() }
    }
}
