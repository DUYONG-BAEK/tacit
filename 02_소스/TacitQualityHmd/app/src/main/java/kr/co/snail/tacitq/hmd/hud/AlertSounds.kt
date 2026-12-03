package kr.co.snail.tacitq.hmd.hud

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.SystemClock
import kr.co.snail.tacitq.hmd.R

/**
 * 알림음 재생. 소리는 RealWear 520 에 깔린 안드로이드 기본 소리에서 골라 앱에 넣었다(res/raw — 펌웨어가 바뀌어도 그대로).
 * 불합격 = Alarm_Buzzer · 합격 = Helium · 시작/복구 = Sirrah · 멈춤 = F1_New_SMS (HMD 기본 알림음 Pixie Dust · 알람음 Cesium 과 겹치지 않음).
 *
 * 제품을 비추는 동안 면 검사 결과가 0.6~1초마다 온다(서버 같은 면 연속 5장 = 1건) — 바코드 스캐너처럼 합격은 짧은 "띵"(0.3초 안)이
 * 검사가 되고 있다는 신호가 된다. 부저(1.1초)는 앞 부저가 끝나기 전에는 다시 울리지 않는다(겹쳐 웅웅거리지 않게).
 *
 * 경보 용도(USAGE_ALARM)로 낸다 — HMD 버튼(볼륨 키)은 이 앱이 가로채므로 앱 안에서 미디어 볼륨을 바꿀 수 없다(폰 진동도 경보 용도).
 */
class AlertSounds(context: Context) {
    private var failUntil = 0L                    // 지금 울리는 부저가 끝나는 시각(elapsedRealtime)

    private val pool = SoundPool.Builder()
        .setMaxStreams(2)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build(),
        )
        .build()

    private val ids = mapOf(
        Cue.FAIL to pool.load(context, R.raw.sound_fail, 1),
        Cue.PASS to pool.load(context, R.raw.sound_pass, 1),
        Cue.START to pool.load(context, R.raw.sound_start, 1),
        Cue.STOP to pool.load(context, R.raw.sound_stop, 1),
    )

    fun play(cue: Cue) {
        if (cue == Cue.FAIL) {
            val now = SystemClock.elapsedRealtime()
            if (now < failUntil) return
            failUntil = now + FAIL_MS
        }
        ids[cue]?.let { pool.play(it, 1f, 1f, 1, 0, 1f) }
    }

    fun release() = pool.release()

    companion object {
        private const val FAIL_MS = 1_100L        // res/raw/sound_fail.ogg 길이
    }
}
