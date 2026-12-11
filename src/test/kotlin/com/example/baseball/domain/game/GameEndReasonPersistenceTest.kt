package com.example.baseball.domain.game

import jakarta.persistence.EntityManager
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.jdbc.core.JdbcTemplate
import kotlin.test.assertEquals

/** 분석 SQL 이 문자열로 읽으므로, 저장된 원시 값이 enum 이름 그대로인지 확인한다. */
@DataJpaTest
@DisplayName("game.end_reason 저장 값")
class GameEndReasonPersistenceTest @Autowired constructor(
    private val gameRepository: GameRepository,
    private val em: EntityManager,
    private val jdbc: JdbcTemplate,
) {
    private fun rawEndReason(id: Long?): String? =
        jdbc.queryForObject("select end_reason from game where id = ?", String::class.java, id)

    @Test
    @DisplayName("종료 경로별로 WON / USER_GIVEUP / REPLACED, 진행 중이면 NULL")
    fun storesReasonPerPath() {
        val won = gameRepository.save(Game(botKey = "b", answer = "1234")).apply { win() }
        val gaveUp = gameRepository.save(Game(botKey = "b", answer = "1234")).apply { giveUp() }
        val replaced = gameRepository.save(Game(botKey = "b", answer = "1234")).apply { replace() }
        val playing = gameRepository.save(Game(botKey = "b", answer = "1234"))
        em.flush()

        assertEquals("WON", rawEndReason(won.id))
        assertEquals("USER_GIVEUP", rawEndReason(gaveUp.id))
        assertEquals("REPLACED", rawEndReason(replaced.id))
        assertEquals(null, rawEndReason(playing.id))
        assertEquals(GameStatus.GIVEUP, replaced.status)
    }
}
