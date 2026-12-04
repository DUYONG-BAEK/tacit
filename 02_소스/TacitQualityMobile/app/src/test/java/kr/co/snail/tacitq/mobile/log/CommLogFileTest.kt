package kr.co.snail.tacitq.mobile.log

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/** 통신 로그 파일 — 앱이 다시 떠도 직전 로그가 남고(창으로 되살림), 비정상 종료 스택이 남고, 최근 7일 파일만 둔다(2026-12-04). */
class CommLogFileTest {

    @get:Rule val tmp = TemporaryFolder()
    private lateinit var dir: File
    private val day = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.KOREA)

    @Before fun setUp() {
        dir = tmp.newFolder("logs")
        CommLog.clock = { day.parse("2026-12-04 10:00")!!.time }
        clearAll()
    }

    @After fun tearDown() {
        CommLog.stopFile()
        CommLog.clock = System::currentTimeMillis
        clearAll()
    }

    private fun clearAll() = CommLog.Ch.entries.forEach { CommLog.clear(it) }
    private fun texts(ch: CommLog.Ch) = CommLog.lines(ch).value.map { it.text }

    @Test fun `앱이 다시 떠도 직전 로그가 채널별로 되살아난다`() {
        CommLog.init(dir, "앱 시작 1")
        CommLog.i(CommLog.Ch.AI, "TacitQ.AiEdge", "AI 줄")
        CommLog.w(CommLog.Ch.HMD, "TacitQ.BLE", "HMD 줄\n둘째 줄")
        // 프로세스가 죽었다 다시 뜸 — 메모리는 비고 파일만 남는다
        CommLog.stopFile(); clearAll()
        CommLog.init(dir, "앱 시작 2")

        assertEquals(listOf("앱 시작 1", "AI 줄", "앱 시작 2"), texts(CommLog.Ch.AI))
        assertEquals(listOf("앱 시작 1", "HMD 줄 ⏎ 둘째 줄", "앱 시작 2"), texts(CommLog.Ch.HMD))
        val hmd = CommLog.lines(CommLog.Ch.HMD).value[1]
        assertEquals('W' to "TacitQ.BLE", hmd.level to hmd.tag)
        assertEquals(CommLog.clock(), hmd.at)
        assertEquals(listOf("comm-20261204.log"), CommLog.files().map { it.name })
    }

    @Test fun `비정상 종료 스택은 두 탭과 파일에 남는다`() {
        CommLog.init(dir, "앱 시작")
        CommLog.crash(Thread.currentThread(), IllegalStateException("터짐"))
        CommLog.stopFile(); clearAll()
        CommLog.init(dir, "앱 시작 2")
        CommLog.Ch.entries.forEach { ch ->
            val l = CommLog.lines(ch).value
            assertTrue(l.any { it.level == 'E' && it.text.startsWith("앱 비정상 종료") })
            assertTrue(l.any { it.level == 'E' && it.text.contains("IllegalStateException: 터짐") })
        }
    }

    @Test fun `날짜가 바뀌면 새 파일 · 최근 7개만 남긴다`() {
        (1..8).forEach { File(dir, "comm-202611%02d.log".format(it)).writeText("") }
        File(dir, "다른파일.txt").writeText("")
        CommLog.init(dir, "앱 시작")                              // 2026-12-04 파일을 열며 정리
        CommLog.clock = { day.parse("2026-12-05 00:01")!!.time }
        CommLog.i(CommLog.Ch.AI, "T", "다음 날")
        assertEquals((4..8).map { "comm-202611%02d.log".format(it) } + "comm-20261204.log" + "comm-20261205.log",
            CommLog.files().map { it.name })
        assertEquals(listOf("다음 날"), CommLog.files().last().readLines().map { it.split(' ', limit = 6)[5] })
        assertTrue(File(dir, "다른파일.txt").exists())
    }

    @Test fun `파일을 쓰지 않으면 메모리에만`() {
        CommLog.i(CommLog.Ch.AI, "T", "메모리")
        assertEquals(listOf("메모리"), texts(CommLog.Ch.AI))
        assertEquals(emptyList<File>(), CommLog.files())
    }
}
