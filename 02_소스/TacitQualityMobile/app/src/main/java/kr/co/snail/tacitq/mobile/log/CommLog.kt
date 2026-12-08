package kr.co.snail.tacitq.mobile.log

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 통신 로그 — 연결 문제를 앱 안에서 바로 확인하려고 남긴다(통신 로그 창). logcat 에도 그대로 쓴다.
 * 채널마다 최근 [KEEP] 줄을 메모리에 둔다(창에 보이는 것). 어느 스레드에서 불러도 된다.
 *
 * 2026-12-04 — 파일에도 남긴다([init] 뒤부터). 메모리만 쓰던 때는 앱이 죽거나(강제 종료·크래시·메모리 부족) 폰을 껐다 켜면
 * 로그가 모두 사라져, 정작 왜 죽었는지 볼 수 없었다.
 *  - 앱 전용 폴더 `files/logs/comm-yyyyMMdd.log` — 하루 한 파일, 최근 [KEEP_FILES]개만 둔다. 한 줄씩 바로 쓴다(프로세스가 죽어도 남음)
 *  - 줄: `yyyy-MM-dd HH:mm:ss.SSS 수준 채널 태그 내용` (채널 AI · HMD · APP). 줄바꿈은 " ⏎ " 로
 *  - 앱이 다시 뜨면([init]) 파일 끝에서 최근 줄을 창으로 되살린다 — 앱 시작 줄(APP)이 그 경계다
 *  - 앱 줄(APP: 앱 시작 · 비정상 종료 스택)은 두 탭에 모두 보인다
 *  - 창의 '화면 지우기'는 메모리만 비운다(파일은 남음). 파일은 '공유'로 보낸다
 */
object CommLog {
    enum class Ch(val label: String) { AI("모바일 ↔ AI 서버"), HMD("모바일 ↔ HMD") }

    data class Line(val at: Long, val level: Char, val tag: String, val text: String)

    /** 채널마다 창에 두는 줄 수 — 정상일 때 AI 채널은 5초 요약이 한 줄씩이라 약 80분 */
    const val KEEP = 1000
    /** 남겨 두는 날짜 파일 수 */
    const val KEEP_FILES = 7
    /** 앱이 다시 뜰 때 되살리려고 파일 끝에서 읽는 양 */
    private const val RESTORE_BYTES = 512 * 1024
    /** 비정상 종료 스택은 이 줄까지 */
    private const val CRASH_LINES = 60
    private const val TAG = "TacitQ.App"
    private const val APP = "APP"
    private val FILE_NAME = Regex("""comm-\d{8}\.log""")

    private val flows: Map<Ch, MutableStateFlow<List<Line>>> = Ch.entries.associateWith { MutableStateFlow(emptyList()) }

    /** 시험용 — 시각 */
    internal var clock: () -> Long = System::currentTimeMillis

    private val fileLock = Any()
    private var dir: File? = null
    private var out: FileOutputStream? = null
    private var outDay = ""

    fun lines(ch: Ch): StateFlow<List<Line>> = flows.getValue(ch)

    fun i(ch: Ch, tag: String, msg: String) = add(ch.name, listOf(ch), 'I', tag, msg)
    fun w(ch: Ch, tag: String, msg: String) = add(ch.name, listOf(ch), 'W', tag, msg)

    fun clear(ch: Ch) { flows.getValue(ch).value = emptyList() }

    /**
     * 파일 기록 시작 — Application.onCreate 에서 한 번. 파일 끝의 최근 줄을 창으로 되살리고 [startLine] 을 앱 줄로 남긴다.
     * 부르지 않으면(단위 시험) 메모리에만 남긴다.
     */
    fun init(logDir: File, startLine: String) {
        synchronized(fileLock) {
            closeFile()
            logDir.mkdirs()
            dir = logDir
            val restored = parse(tail(files(), RESTORE_BYTES.toLong()))
            Ch.entries.forEach { ch ->
                val old = restored.filter { (c, _) -> c == ch.name || c == APP }.map { it.second }
                flows.getValue(ch).update { (old + it).takeLast(KEEP) }
            }
        }
        add(APP, Ch.entries, 'I', TAG, startLine)
    }

    /** 남아 있는 로그 파일 — 오래된 것부터 */
    fun files(): List<File> =
        dir?.listFiles { f -> FILE_NAME.matches(f.name) }?.sortedBy { it.name } ?: emptyList()

    /**
     * 처리하지 못한 예외로 앱이 죽기 직전 — 스택을 앱 줄로 남긴 뒤 원래 처리기(안드로이드 기본: 앱 종료)에 넘긴다.
     * Application.onCreate 에서 [init] 다음에 부른다.
     */
    fun installCrashLog() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { crash(t, e) }
            prev?.uncaughtException(t, e)
        }
    }

    internal fun crash(thread: Thread, e: Throwable) {
        add(APP, Ch.entries, 'E', TAG, "앱 비정상 종료 — 스레드 ${thread.name}")
        e.stackTraceToString().lineSequence().filter { it.isNotBlank() }.take(CRASH_LINES)
            .forEach { add(APP, Ch.entries, 'E', TAG, it.trimEnd()) }
    }

    /** 복사·공유용 글 — 줄마다 "시:분:초.밀리초 수준 태그 내용" */
    fun format(lines: List<Line>): String {
        val f = SimpleDateFormat("HH:mm:ss.SSS", Locale.KOREA)
        return lines.joinToString("\n") { "${f.format(Date(it.at))} ${it.level} ${it.tag.removePrefix("TacitQ.")} ${it.text}" }
    }

    /** 시험용 — 파일 기록을 멈춘다(다시 [init] 할 수 있게) */
    internal fun stopFile() = synchronized(fileLock) { closeFile(); dir = null }

    private fun add(chCode: String, to: List<Ch>, level: Char, tag: String, msg: String) {
        runCatching {                                                    // 단위 시험(JVM)에는 Log 가 없다
            when (level) { 'E' -> Log.e(tag, msg); 'W' -> Log.w(tag, msg); else -> Log.i(tag, msg) }
        }
        val line = Line(clock(), level, tag, msg)
        to.forEach { ch -> flows.getValue(ch).update { (it + line).takeLast(KEEP) } }
        write(chCode, line)
    }

    private fun write(chCode: String, l: Line) = synchronized(fileLock) {
        val d = dir ?: return@synchronized
        runCatching {                                                    // 디스크가 차도 앱은 계속 돈다(logcat·창에는 남음)
            val day = SimpleDateFormat("yyyyMMdd", Locale.KOREA).format(Date(l.at))
            if (day != outDay || out == null) {
                closeFile()
                out = FileOutputStream(File(d, "comm-$day.log"), true)
                outDay = day
                files().dropLast(KEEP_FILES).forEach { it.delete() }
            }
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.KOREA).format(Date(l.at))
            out!!.write("$stamp ${l.level} $chCode ${l.tag} ${l.text.replace("\n", " ⏎ ")}\n".toByteArray(Charsets.UTF_8))
        }
    }

    private fun closeFile() {
        runCatching { out?.close() }
        out = null; outDay = ""
    }

    /** 파일들 끝에서 [max] 바이트까지의 줄 — 새 파일부터 거꾸로 읽고, 잘린 첫 줄은 버린다 */
    private fun tail(files: List<File>, max: Long): List<String> {
        val parts = ArrayList<List<String>>()
        var left = max
        for (f in files.asReversed()) {
            if (left <= 0) break
            val len = f.length()
            val from = (len - left).coerceAtLeast(0)
            val bytes = RandomAccessFile(f, "r").use { r -> r.seek(from); ByteArray((len - from).toInt()).also { r.readFully(it) } }
            val lines = String(bytes, Charsets.UTF_8).split('\n').filter { it.isNotEmpty() }
            parts.add(0, if (from > 0) lines.drop(1) else lines)
            left -= len - from
        }
        return parts.flatten()
    }

    /** 파일 줄 → (채널, 줄). 형식이 다른 줄은 건너뛴다 */
    private fun parse(lines: List<String>): List<Pair<String, Line>> {
        val f = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.KOREA)
        return lines.mapNotNull { s ->
            val p = s.split(' ', limit = 6)
            if (p.size < 5 || p[2].length != 1) return@mapNotNull null
            val at = runCatching { f.parse("${p[0]} ${p[1]}")?.time }.getOrNull() ?: return@mapNotNull null
            p[3] to Line(at, p[2][0], p[4], p.getOrElse(5) { "" })
        }
    }
}
