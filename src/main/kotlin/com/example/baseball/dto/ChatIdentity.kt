package com.example.baseball.dto

import com.example.baseball.common.TraceKeys
import org.slf4j.LoggerFactory
import org.slf4j.MDC

/**
 * appUserId 는 현재 botUserKey 로 임시 폴백되므로([from] 참고) 이 예외는 실사용 경로에서 던져지지 않는다.
 * 비즈니스 인증 완료 후 폴백을 걷어내면(PLAN.md "appUserId 임시 폴백 → 정식 전환" 참고) 다시 던져질 자리라
 * 핸들러(SkillExceptionHandler)·fromOrNull 처리는 남겨둔다.
 */
class MissingAppUserIdException :
    RuntimeException("카카오 appUserId 가 요청에 없습니다. 채널 앱키 연동을 확인하세요.")

/** 요청에서 뽑아낸 세 식별자의 non-null 확정본. 폴백 규칙은 [from] 한 곳에만 존재한다. */
data class ChatIdentity(
    val appUserId: String,
    val botUserKey: String,
    val botKey: String,
) {
    companion object {
        private val log = LoggerFactory.getLogger(ChatIdentity::class.java)

        fun from(request: SkillRequest): ChatIdentity {
            val user = request.userRequest.user
            val botUserKey = user.properties?.botUserKey ?: fallback("botUserKey", user.id)
            // temp: 비즈니스 인증 전이라 appUserId 가 안 온다. 단일 봇이라 botUserKey 가 사실상
            // 안정적 전역 키다. 인증 완료 후 UserService 가 임시행을 진짜 appUserId 로 개명한다.
            // 계획: PLAN.md "appUserId 임시 폴백 → 정식 전환" 참고.
            val appUserId = user.properties?.appUserId ?: botUserKey
            val botKey = request.userRequest.chat?.properties?.botGroupKey
                ?: fallback("botKey", botUserKey)

            return ChatIdentity(appUserId = appUserId, botUserKey = botUserKey, botKey = botKey)
        }

        /** 로깅 aspect 전용. aspect 안에서 예외가 나면 요청 자체가 죽으므로 여기서만 삼킨다. */
        fun fromOrNull(request: SkillRequest): ChatIdentity? =
            try {
                from(request)
            } catch (e: MissingAppUserIdException) {
                null
            }

        private fun fallback(field: String, value: String): String {
            log.warn("evt=identity_fallback field={} traceId={}", field, MDC.get(TraceKeys.TRACE_ID))
            return value
        }
    }
}
