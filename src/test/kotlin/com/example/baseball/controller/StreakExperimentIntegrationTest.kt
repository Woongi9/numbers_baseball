package com.example.baseball.controller

import com.example.baseball.domain.game.GameRepository
import com.example.baseball.domain.game.GameStatus
import com.example.baseball.domain.user.BotUser
import com.example.baseball.domain.user.BotUserRepository
import com.example.baseball.domain.user.User
import com.example.baseball.domain.user.UserRepository
import com.example.baseball.service.Experiment
import jakarta.persistence.EntityManagerFactory
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.hibernate.SessionFactory
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.assertEquals

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(
    properties = [
        "experiment.streak-v1.enabled=true",
        "spring.jpa.properties.hibernate.generate_statistics=true",
    ],
)
@DisplayName("streak_v1 - 쿼리 수와 표시 분기 (실험 ON)")
class StreakExperimentIntegrationTest @Autowired constructor(
    private val mockMvc: MockMvc,
    private val gameRepository: GameRepository,
    private val userRepository: UserRepository,
    private val botUserRepository: BotUserRepository,
    entityManagerFactory: EntityManagerFactory,
) {
    private val stats = entityManagerFactory.unwrap(SessionFactory::class.java).statistics
    private val userStats get() = stats.getEntityStatistics(User::class.java.name)

    private fun play(utterance: String, userId: String) =
        mockMvc.post("/skill/play") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"userRequest":{"utterance":"$utterance","user":{"id":"$userId","properties":{"appUserId":"app-$userId","botUserKey":"$userId"}},"chat":{"properties":{"botGroupKey":"bot-$userId"}}}}"""
        }

    private fun userIn(group: String, prefix: String) =
        generateSequence(0) { it + 1 }.map { "$prefix-$it" }
            .first { Experiment.group(Experiment.STREAK_V1, "app-$it") == group }

    @Test
    @DisplayName("쿼리 수: 그날 첫 시작은 UPDATE +1, 같은 날 두 번째 시작과 GUESS 는 +0")
    fun queryCount() {
        val userId = "qc-user"
        val user = User(appUserId = "app-$userId").apply {
            recordStart(LocalDate.now(ZoneId.of("Asia/Seoul")).minusDays(1))
        }
        botUserRepository.save(BotUser(user = userRepository.save(user), botUserKey = userId, botKey = "bot-$userId"))

        stats.clear()
        play("시작", userId)
        val firstStart = stats.prepareStatementCount
        assertEquals(1, userStats.updateCount)

        play("포기", userId)

        stats.clear()
        play("시작", userId)
        // 실험 전과 같은 4개: users·bot_users·진행중 game SELECT + game INSERT
        assertEquals(4, stats.prepareStatementCount)
        assertEquals(0, userStats.updateCount)
        assertEquals(firstStart, stats.prepareStatementCount + 1)

        val answer = gameRepository.findFirstByBotKeyAndStatusOrderByIdDesc("bot-$userId", GameStatus.PLAYING)!!.answer
        stats.clear()
        play(answer.reversed(), userId)
        // 실험 전과 같은 2개: game SELECT + tries UPDATE. users 는 건드리지 않는다.
        assertEquals(2, stats.prepareStatementCount)
        assertEquals(0, userStats.loadCount + userStats.updateCount)
    }

    @Test
    @DisplayName("표시: 처리군(B) 시작 응답 끝에 연속 플레이 줄이 붙는다")
    fun treatmentShowsStreak() {
        play("시작", userIn("B", "disp-b")).andExpect {
            status { isOk() }
            jsonPath("$.template.outputs[0].simpleText.text") {
                value(containsString("(예: 1234)\n🔥 오늘 1일째! 내일도 '시작'하면 2일 연속이에요."))
            }
        }
    }

    @Test
    @DisplayName("표시: 대조군(A) 시작 응답은 그대로다")
    fun controlUnchanged() {
        play("시작", userIn("A", "disp-a")).andExpect {
            status { isOk() }
            jsonPath("$.template.outputs[0].simpleText.text") { value(not(containsString("🔥"))) }
        }
    }
}
