package kr.co.snail.tacitq.mobile.hmd

/**
 * 폰 ↔ HMD BLE 쪽지 규격 번호 — HMD 앱 `protocol/Wire.kt` PROTOCOL 과 같아야 한다. 안드로이드를 모른다(단위 시험 대상).
 *
 * 쪽지 종류·필드 이름·뜻을 바꾸면 양쪽을 함께 올린다(있으면 쓰고 없어도 되는 필드 추가는 올리지 않아도 된다).
 * 폰은 BLE 가 붙을 때마다 HELLO `proto` 를 읽어 비교하고, 다르면 알림 창·M-01·M-07·통신 로그로 알린다(검사는 막지 않는다).
 * 규격표: 설계서 3장 "BLE 쪽지 규격". 2 = 2026-12-02(SHOW 의 gesture_window·window_id 삭제, HELLO proto·app·hmd_name·hmd_id).
 */
object HmdProtocol {
    const val VERSION = 2

    /** 맞으면 null, 다르거나 번호가 없으면(옛 HMD 앱 = 1) 알릴 문구 */
    fun mismatch(h: HmdHello): String? {
        val hmd = h.proto ?: 1
        if (hmd == VERSION) return null
        val app = h.app?.let { " (HMD 앱 $it)" } ?: if (h.proto == null) " (규격 번호가 없는 옛 HMD 앱)" else ""
        return "쪽지 규격이 다릅니다 — HMD $hmd · 폰 $VERSION$app. " +
            if (hmd < VERSION) "HMD 앱을 업데이트하세요" else "폰 앱을 업데이트하세요"
    }

    /** M-01·M-07 "쪽지 규격" 한 줄 — 앱 버전은 [versions] 에 따로(2026-12-08) */
    fun text(h: HmdHello?): String = when {
        h == null -> "-"
        mismatch(h) == null -> "$VERSION"
        else -> "HMD ${h.proto ?: 1} ≠ 폰 $VERSION — 앱 업데이트 필요"
    }

    /**
     * M-01·M-07 "앱 버전" 한 줄(2026-12-08) — "폰 0.3.0(4) · HMD 0.5.1(7)". 폰은 [phone](BuildConfig), HMD 는 BLE HELLO `app`
     * (붙기 전이면 [hmdPending], 버전이 없는 옛 HMD 앱이면 "알 수 없음").
     */
    fun versions(phone: String, h: HmdHello?, hmdPending: String = "-"): String =
        "폰 $phone · HMD " + when {
            h == null -> hmdPending
            h.app == null -> "알 수 없음 (옛 HMD 앱)"
            else -> h.app
        }
}
