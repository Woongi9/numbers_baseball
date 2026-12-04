package com.example.baseball.domain.user

import jakarta.persistence.*
import java.time.LocalDate

@Entity
@Table(
    name = "users",
    // 전역 식별자(appUserId)는 유저당 1행이어야 한다. getOrCreate 동시성(중복 INSERT)의 DB 최종 방어선.
    uniqueConstraints = [UniqueConstraint(name = "uk_users_app_user_id", columnNames = ["app_user_id"])],
    // 상위 백분위(PLAN 9-P): COUNT(scores > ?) 를 인덱스 범위 스캔으로 처리해 테이블 접근을 피한다.
    indexes = [Index(name = "idx_users_score", columnList = "scores")],
)
class User (
    @Column(name = "app_user_id", nullable = false)
    var appUserId: String,
    ) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null

    // score 합산은 매달 초에 초기화
    @Column(name = "scores")
    var score: Int = 0;

    // KST 기준 날짜. prod 는 ddl-auto: validate 라 컬럼 추가는 수동 ALTER(streak_v1 실험 문서 3-2).
    @Column(name = "last_started_on")
    var lastStartedOn: LocalDate? = null
        private set

    @Column(name = "streak_days", nullable = false)
    var streakDays: Int = 0
        private set

    /** @return 오늘 첫 시작이면 true. 같은 날 두 번째부터는 아무것도 바꾸지 않아 UPDATE 가 안 생긴다. */
    fun recordStart(today: LocalDate): Boolean {
        if (lastStartedOn == today) return false
        streakDays = if (lastStartedOn == today.minusDays(1)) streakDays + 1 else 1
        lastStartedOn = today
        return true
    }
}
