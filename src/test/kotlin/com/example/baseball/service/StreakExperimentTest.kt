package com.example.baseball.service

import com.example.baseball.domain.user.User
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@DisplayName("streak_v1 - 해시 배정과 연속 기록")
class StreakExperimentTest {

    private fun group(id: String) = Experiment.group(Experiment.STREAK_V1, id)

    @Test
    @DisplayName("배정: 같은 입력은 항상 같은 그룹이고, Python hashlib 재현값과 일치한다")
    fun deterministicAndMatchesPython() {
        // python3 -c "import hashlib; h=hashlib.sha256(b'streak_v1:user-4').digest(); print(int.from_bytes(h[:8],'big')%100<50)"
        val expected = mapOf("user-1" to "B", "user-2" to "B", "user-3" to "B", "user-4" to "A")
        expected.forEach { (id, g) ->
            assertEquals(g, group(id))
            assertEquals(group(id), group(id))
        }
    }

    @Test
    @DisplayName("배정: 10만 명 중 B 비율이 49~51%")
    fun balanced() {
        val b = (0 until 100_000).count { group("user-$it") == "B" }
        assertTrue(b in 49_000..51_000, "B=$b")
    }

    @Test
    @DisplayName("배정: 10만 회 평균 50µs 미만")
    fun cheap() {
        repeat(20_000) { group("warm-$it") }
        val n = 100_000
        val start = System.nanoTime()
        repeat(n) { group("user-$it") }
        val avgMicros = (System.nanoTime() - start) / n / 1_000.0
        assertTrue(avgMicros < 50, "avg=${avgMicros}µs")
    }

    @Test
    @DisplayName("연속 기록: 어제 이어서 +1, 같은 날 재시작은 변화 없음, 하루 건너뛰면 1로 리셋")
    fun recordStart() {
        val day = LocalDate.of(2026, 12, 1)
        val user = User(appUserId = "u")

        assertTrue(user.recordStart(day))
        assertEquals(1, user.streakDays)

        assertFalse(user.recordStart(day))
        assertEquals(1, user.streakDays)

        assertTrue(user.recordStart(day.plusDays(1)))
        assertEquals(2, user.streakDays)

        assertTrue(user.recordStart(day.plusDays(3)))
        assertEquals(1, user.streakDays)
        assertEquals(day.plusDays(3), user.lastStartedOn)
    }
}
