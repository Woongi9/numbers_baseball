package com.example.baseball.domain.game

/**
 * 게임이 끝난 이유. status 만으로는 직접 포기와 시작 충돌 강제 교체가 둘 다 GIVEUP 이라 구분되지 않는다.
 * 컬럼 도입(2026-12) 이전에 끝난 게임은 NULL 이다.
 */
enum class GameEndReason {
    WON,
    USER_GIVEUP,
    REPLACED,
    OTHER, // 위 셋이 아닌 종료(FAILED 등). 지금은 이 값을 만드는 경로가 없다.
}
