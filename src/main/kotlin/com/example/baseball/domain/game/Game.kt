package com.example.baseball.domain.game

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.Table
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.LocalDateTime

/**
 * 한 판의 숫자야구 게임 세션. 채팅방(botKey) 단위로 스코프된다 — 방 하나당 진행중 게임 하나.
 *
 * 상태 전이(승리/포기)는 외부에서 status 를 직접 바꾸지 않고 도메인 메서드로만 수행한다.
 * → 항상 finishedAt 이 함께 채워져 데이터 정합성이 깨지지 않는다.
 */
@Entity
@Table(
    name = "game",
    indexes = [Index(name = "idx_game_bot_key_status", columnList = "bot_key, status")],
)
class Game(
    @Column(nullable = false)
    val botKey: String,

    @Column(nullable = false)
    val answer: String,

    @Column(name = "game_difficulty", nullable = false)
    @Enumerated(EnumType.STRING)
    val gameDifficulty: GameDifficulty = GameDifficulty.NORMAL,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    @Column(nullable = false)
    var tries: Int = 0
        protected set

    @Column(nullable = false)
    var score: Int = (100 * gameDifficulty.multiplier()).toInt();

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var status: GameStatus = GameStatus.PLAYING
        protected set

    @Column(nullable = false, updatable = false)
    val createdAt: LocalDateTime = LocalDateTime.now()

    var finishedAt: LocalDateTime? = null
        protected set

    // VARCHAR 로 고정: Hibernate 기본값(MySQL 네이티브 enum)이면 값을 하나 추가할 때마다 prod ALTER 가 필요하다.
    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(length = 20)
    var endReason: GameEndReason? = null
        protected set

    val isPlaying: Boolean get() = status == GameStatus.PLAYING

    fun recordTry() {
        check(isPlaying) { "이미 종료된 게임입니다." }
        tries++
    }

    fun win() {
        finish(GameStatus.WON, GameEndReason.WON)
    }

    fun giveUp() {
        finish(GameStatus.GIVEUP, GameEndReason.USER_GIVEUP)
    }

    /** 같은 방에서 새 게임이 시작돼 밀려남. status 는 기존 지표와의 호환을 위해 GIVEUP 그대로 둔다. */
    fun replace() {
        finish(GameStatus.GIVEUP, GameEndReason.REPLACED)
    }

    private fun finish(next: GameStatus, reason: GameEndReason) {
        check(isPlaying) { "이미 종료된 게임입니다." }
        status = next
        endReason = reason
        finishedAt = LocalDateTime.now()
    }
}
