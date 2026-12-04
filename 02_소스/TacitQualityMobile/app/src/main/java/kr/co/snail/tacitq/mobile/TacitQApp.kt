package kr.co.snail.tacitq.mobile

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Process
import kr.co.snail.tacitq.mobile.log.CommLog
import java.io.File

class TacitQApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // 통신 로그 파일(files/logs) — 앱이 죽었다 다시 떠도 직전 로그가 남고, 비정상 종료 스택도 남는다
        CommLog.init(File(filesDir, "logs"), "앱 시작 — ${BuildConfig.VERSION_NAME} · 빌드 ${BuildConfig.BUILD_TIME} · pid ${Process.myPid()}")
        CommLog.installCrashLog()
        // 옛 폰 기록(Room tacitq.db — 검사 이력·전송 큐) — 2026-12-04 삭제. 읽는 곳도 보내는 곳도 없이 쌓이기만 했다(기록은 서버).
        // 업데이트한 폰에 남은 파일을 지운다(없으면 아무것도 안 함)
        deleteDatabase("tacitq.db")
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_RELAY, getString(R.string.channel_relay),
                NotificationManager.IMPORTANCE_LOW)
        )
    }
    companion object { const val CHANNEL_RELAY = "relay" }
}
