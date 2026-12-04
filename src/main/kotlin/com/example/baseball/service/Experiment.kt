package com.example.baseball.service

import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * A/B 배정. 저장소 없이 해시로만 정해져 분석 때 Python 으로 똑같이 재현된다:
 * `int.from_bytes(sha256(b"streak_v1:" + id).digest()[:8], "big") % 100 < 50` 이면 B.
 * 실험 이름을 솔트로 넣어 다음 실험의 배정이 이번 배정과 겹치지 않게 한다.
 */
object Experiment {
    const val STREAK_V1 = "streak_v1"

    fun group(experiment: String, appUserId: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("$experiment:$appUserId".toByteArray())
        val bucket = ByteBuffer.wrap(digest).long.toULong() % 100u
        return if (bucket < 50u) "B" else "A"
    }
}
