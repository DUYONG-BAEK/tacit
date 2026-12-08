package kr.co.snail.tacitq.mobile.core

/**
 * 랜덤 표본 추출(R02) — 결정적(deterministic)이어야 한다.
 * reduce() 가 "같은 입력이면 같은 출력"을 보장하려면 표본 판정이 partId 만의 함수여야 한다.
 * 난수를 쓰면 같은 판정이 시험에서 재현되지 않는다.
 */
object Sampler {
    fun hit(ratePct: Double, partId: String): Boolean {
        if (ratePct <= 0.0) return false
        val bucket = (((partId.hashCode() % 10000) + 10000) % 10000) / 100.0  // 0.00 ~ 99.99
        return bucket < ratePct
    }
}
