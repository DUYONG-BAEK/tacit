package kr.co.snail.tacitq.hmd.hud

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import kr.co.snail.tacitq.hmd.R

/**
 * 알림음 재생. 소리는 RealWear 520 에 깔린 안드로이드 기본 소리에서 골라 앱에 넣었다(res/raw — 펌웨어가 바뀌어도 그대로).
 * 불합격 = Alarm_Buzzer · 합격 = Helium · 시작/복구 = Sirrah · 멈춤 = F1_New_SMS · 검사 중 = Alarm_Beep_02("삐빅" 0.25초, 2026-12-04)
 * (HMD 기본 알림음 Pixie Dust · 알람음 Cesium 과 겹치지 않음).
 *
 * 제품을 비추는 동안 면 검사 결과가 약 0.8초마다 온다(서버 같은 면 연속 8장 = 1건, 초당 10장 — 2026-12-03). 그 사이 0.4초마다 "삐빅"
 * ([InspectBeep]) — 바코드 스캐너처럼 "삐빅 삐빅 띵 삐빅 삐빅 부저". 불합격 부저(1.1초)는 불합격마다 울린다 — 연속 불합격이면 앞 부저와 겹칠 수 있다.
 * 동시에 3개까지(부저 둘 + 삐빅).
 *
 * 경보 용도(USAGE_ALARM)로 낸다(폰 진동도 경보 용도). 볼륨은 HMD 버튼(볼륨 키)으로 경보 볼륨을 바꾼다 — [adjustVolume].
 */
class AlertSounds(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val pool = SoundPool.Builder()
        .setMaxStreams(3)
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
        Cue.INSPECT to pool.load(context, R.raw.sound_inspect, 1),
    )

    fun play(cue: Cue) {
        ids[cue]?.let { pool.play(it, 1f, 1f, 1, 0, 1f) }
    }

    /**
     * 경보 볼륨 한 칸 올리기·내리기(HMD 전체 경보 볼륨 — 이 소리들이 이 볼륨으로 난다). 볼륨 막대를 띄우고 "삐빅"으로 바뀐 크기를 들려준다.
     * 안드로이드는 경보 볼륨을 0(무음)까지 내리지 않는다 — 알림음이 아예 꺼지지는 않는다.
     */
    fun adjustVolume(up: Boolean) {
        audio.adjustStreamVolume(
            AudioManager.STREAM_ALARM,
            if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
            AudioManager.FLAG_SHOW_UI,
        )
        play(Cue.INSPECT)
    }

    fun release() = pool.release()
}
