package com.example.baseball.controller

import com.example.baseball.dto.ChatIdentity
import com.example.baseball.dto.SkillRequest
import com.example.baseball.dto.SkillResponse
import com.example.baseball.service.GameService
import com.example.baseball.service.GuessOutcome
import com.example.baseball.service.Percentile
import com.example.baseball.service.RankTitle
import com.example.baseball.service.RankingService
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.beans.factory.annotation.Value
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

@Tag(name = "숫자야구 스킬", description = "카카오 오픈빌더 스킬 엔드포인트")
@RestController
class SkillController(
    private val gameService: GameService,
    private val rankingService: RankingService,
    // 썸네일 이미지 베이스 URL. 비어 있으면(로컬/테스트 기본값) BasicCard 대신 simpleText로 폴백한다.
    // prod에서만 실제 URL(https://numbers-baseball.com/images)을 주입해 카드로 노출한다.
    @Value("\${kakao.image-base-url:}") private val imageBaseUrl: String,
    // 안내(게임 규칙/예외) 응답의 멘션 버튼 라벨. 환경별로 다르게 노출한다(dev: 테스트용 문구, prod: 안내 문구).
    // 게임 진행 카드(시작/추측)의 멘션 버튼은 맥락상 "제출"로 고정한다.
    @Value("\${kakao.mention-button-label:멘션}") private val mentionButtonLabel: String,
) {
    /**
     * 썸네일 캐시버스터. 이미지 파일을 교체하면 이 값을 올린다.
     * URL이 고정(`start.png`)이면 Cloudflare·카카오 이미지 프록시가 옛 파일을 계속 서빙하므로,
     * `?v=N`으로 URL을 바꿔 전 캐시 계층을 강제 갱신한다(PLAN STEP 12 "파일명 버저닝" 대체).
     * ponytail: 전역 버전 1개 — 이미지 하나만 바꿔도 5종 URL이 다 바뀜(재요청). 이미지가 작고 드물게 바뀌어 무해.
     */
    private val imageVersion = "7"

    /**
     * 이미지 카드로 노출하는 3종 썸네일(확장자 포함). static/images/ 아래 실제 파일명과 일치해야 한다.
     * 전부 2:1(800×400) 실사이즈 — Thumbnail.width/height로 명시해 노출한다.
     * 진행중 추측(strike/ball/out)은 이미지 없이 TextCard로 응답한다.
     */
    private enum class ResultImage(val file: String) {
        START("start.png"),   // 새 게임 시작
        ANSWER("answer.png"), // 정답(승리)
        GIVEUP("giveup.png"), // 포기
    }

    /** 카드(BasicCard/TextCard) 노출 여부. 이미지 URL이 설정된 환경(prod/local)에서만 카드를 쓴다. */
    private val cardsEnabled: Boolean get() = imageBaseUrl.isNotBlank()

    /**
     * 발화에 섞여 들어오는 제로폭 문자군(U+200B/C/D, U+FEFF). 판정 전에 제거한다.
     * 이게 남으면 "​1234" 가 숫자 판정(all isDigit)을 통과하지 못해 추측이 조용히 안 먹힌다.
     */
    private val zeroWidthChars = Regex("[\\u200B\\u200C\\u200D\\uFEFF]")
    /**
     * 카카오 오픈빌더 스킬 엔드포인트.
     * 카카오 5초 타임아웃 안에 끝나야 하므로 무거운 작업은 두지 않는다.
     */
    @Operation(
        summary = "발화 처리",
        description = "utterance 에 '시작'/'새게임' → 새 게임, 서로 다른 숫자 → 추측, '포기' → 정답 공개. 그 외엔 게임 규칙.",
    )
    @PostMapping("/skill/play")
    fun play(@RequestBody request: SkillRequest): SkillResponse {
        val identity = ChatIdentity.from(request)
        val utterance = request.userRequest.utterance.replace(zeroWidthChars, "").trim()
        return handle(identity, utterance)
    }

    /**
     * utterance를 명령으로 분기한다.
     * 입력 규칙 위반·진행중 게임 없음 등은 예외로 던지고, SkillExceptionHandler 가 안내 메시지로 변환한다.
     * (예외를 여기서 삼키지 않아야 LogTraceAspect 가 실패를 관측할 수 있다 — 9-F 증상 4)
     *
     * 카드 전환 범위: START(시작)·승리·GIVEUP(포기)은 BasicCard(썸네일), 진행중 추측·HELP(게임 규칙)은 TextCard(썸네일 없음), RANKING은 simpleText.
     */
    private fun handle(identity: ChatIdentity, utterance: String): SkillResponse =
        when (SkillCommand.classify(utterance)) {
            SkillCommand.START -> {
                val outcome = gameService.startGame(identity)
                // 방 단위라 남의 게임을 끊을 수 있다. 무엇이 종료됐는지 밝히지 않으면 판이 갑자기 바뀐 것처럼 보인다.
                val text = buildString {
                    outcome.replacedAnswer?.let { appendLine("진행 중이던 게임(정답 $it)을 종료했어요.") }
                    append("새 게임을 시작했습니다. ${GameService.DIGITS}자리 숫자를 맞혀보세요. (예: 1234)")
                    outcome.streak?.takeIf { it.group == "B" }?.let { append("\n").append(streakLine(it.streakDays)) }
                }
                cardOrText(
                    image = ResultImage.START,
                    title = "⚾ 새 게임 시작",
                    description = text,
                    buttons = listOf(
                        SkillResponse.Button.message("포기", "포기"),
                        SkillResponse.Button.mentionPrefill("제출"),
                    ),
                    fallbackText = text,
                    // 새 게임 시작 카드만 [포기, 제출]을 한 줄에 가로로 노출한다.
                    buttonLayout = "horizontal",
                )
            }

            SkillCommand.GIVEUP -> {
                val answer = gameService.giveUp(identity)
                cardOrText(
                    image = ResultImage.GIVEUP,
                    title = "🏳️ 게임 포기",
                    description = "정답은 $answer 였습니다. 다시 도전해보세요!",
                    buttons = listOf(
                        SkillResponse.Button.message("게임 규칙", "게임 규칙"),
                        SkillResponse.Button.message("시작", "시작"),
                    ),
                    fallbackText = "게임을 포기했습니다. 정답은 $answer 였습니다. '시작'으로 다시 도전하세요.",
                )
            }

            SkillCommand.RANKING -> formatRanking(identity.botKey)

            SkillCommand.GUESS -> formatGuess(gameService.guess(identity, utterance))

            SkillCommand.HELP -> {
                val body = helpMessage()
                textCardOrText(
                    // "도움말"은 카카오 기본 블록(예약)이라 우리 카드 표기·발화엔 쓰지 않는다. 표기는 "게임 규칙"으로 통일한다.
                    title = "📕 숫자야구 게임 규칙",
                    description = body,
                    buttons = listOf(
                        SkillResponse.Button.message("시작", "시작"),
                        SkillResponse.Button.mentionPrefill(mentionButtonLabel),
                    ),
                    fallbackText = body,
                )
            }
        }

    /**
     * 추측 결과를 카드/텍스트로 변환한다.
     * - 승리: answer 썸네일 BasicCard + [랭킹, 시작]
     * - 진행중: 이미지 없는 TextCard(판정 문구) + [제출](오픈채팅 멘션 프리필용)
     * 폴백 문구는 기존 simpleText와 동일하게 유지(하위 호환·테스트 안정).
     */
    private fun formatGuess(outcome: GuessOutcome): SkillResponse {
        val r = outcome.result
        if (r.isWin) {
            val before = outcome.totalScore - outcome.gain   // 적립 전 누적 점수
            val headline = winHeadline(outcome.tries)
            val body = buildString {
                appendLine("정답 ${outcome.answer}, 맞혔어요! 🎉")
                appendLine("+${outcome.gain}점 ($before → ${outcome.totalScore})")
                // 표본이 충분할 때만(percentile != null) 상위% 줄을 노출한다(적으면 무의미해 생략).
                outcome.percentile?.let { appendLine(percentileLine(it)) }
                appendLine()
                append("'시작'으로 다시 도전하세요!")
            }
            return cardOrText(
                image = ResultImage.ANSWER,
                title = headline,
                description = body,
                buttons = listOf(
                    SkillResponse.Button.message("랭킹", "랭킹"),
                    SkillResponse.Button.message("시작", "시작"),
                ),
                fallbackText = "$headline\n$body",
            )
        }
        // 진행중: 이미지 없이 판정 문구(1S 2B 등)만 TextCard로 응답한다.
        val sb = when {
            r.isOut -> "OUT (0S 0B)"
            r.strike > 0 -> "${r.strike}S ${r.ball}B"
            else -> "0S ${r.ball}B"
        }
        return textCardOrText(
            title = sb,
            description = "${outcome.tries}번째 시도예요. '제출'을 눌러 다음 숫자를 입력하세요. (예: 7428)",
            buttons = listOf(SkillResponse.Button.mentionPrefill("제출")),
            // fallbackText는 기존 simpleText 문구("N번째 시도: ...")를 유지해 하위 호환/테스트 안정.
            fallbackText = "${outcome.tries}번째 시도: $sb",
        )
    }

    /**
     * 이미지 URL이 설정돼 있으면 BasicCard, 아니면 simpleText로 폴백한다(썸네일 필수라 미준비 시 응답 누락 방지).
     * title/description은 스펙 상한(50/230자) 내로 잘라 생성 시점 예외를 피한다.
     */
    private fun cardOrText(
        image: ResultImage,
        title: String,
        description: String,
        buttons: List<SkillResponse.Button>,
        fallbackText: String,
        // "horizontal"이면 버튼을 한 줄에 가로로 노출한다(기본 null=카카오 기본 세로).
        buttonLayout: String? = null,
    ): SkillResponse {
        if (!cardsEnabled) return SkillResponse.text(fallbackText)
        val card = SkillResponse.BasicCard(
            thumbnail = SkillResponse.Thumbnail(
                imageUrl = "${imageBaseUrl.trimEnd('/')}/${image.file}?v=$imageVersion",
                altText = title.take(SkillResponse.BasicCard.TITLE_MAX),
                // 썸네일 3종 전부 800×400(2:1) 실제 크기 → 명시해야 1:1 기본 프레임에 눌려 여백이 안 생긴다.
                width = 800,
                height = 400,
            ),
            title = title.take(SkillResponse.BasicCard.TITLE_MAX),
            description = description.take(SkillResponse.BasicCard.DESC_MAX),
            buttons = buttons.ifEmpty { null },
            buttonLayout = buttonLayout,
        )
        return SkillResponse.card(card)
    }

    /**
     * 썸네일 없는 TextCard(버튼 카드)로 변환한다. 카드 비활성(테스트/기본)이면 simpleText 폴백.
     * title/description은 스펙 상한(50/400자) 내로 잘라 생성 시점 예외를 피한다.
     */
    private fun textCardOrText(
        title: String,
        description: String,
        buttons: List<SkillResponse.Button>,
        fallbackText: String,
    ): SkillResponse {
        if (!cardsEnabled) return SkillResponse.text(fallbackText)
        val card = SkillResponse.TextCard(
            title = title.take(SkillResponse.BasicCard.TITLE_MAX),
            description = description.take(SkillResponse.TextCard.DESC_MAX),
            buttons = buttons.ifEmpty { null },
        )
        return SkillResponse.textCard(card)
    }

    private fun streakLine(days: Int): String =
        if (days <= 1) "🔥 오늘 1일째! 내일도 '시작'하면 2일 연속이에요."
        else "🔥 ${days}일 연속 플레이 중! 내일도 '시작'하면 ${days + 1}일째예요."

    /**
     * 정답 축하 연출(STEP-11). 시도 횟수가 적을수록 임팩트가 큰 문구를 준다(성취감·리텐션).
     * 모든 분기에 "정답" 키워드를 유지해, 승리 판정 여부를 문구로 확인하는 상위 로직/테스트가 안정적으로 매칭된다.
     */
    private fun winHeadline(tries: Int): String = when (tries) {
        1 -> "🎯 딱 한 번에 정답! 초구 만루홈런이에요! ⚾"
        in 2..3 -> "🎉 정답! ${tries}번 만에 시원한 홈런을 날렸어요! ⚾"
        else -> "🎉 정답! ${tries}번 만에 맞혔어요! ⚾"
    }

    /**
     * 상위 백분위 노출(STEP-11). 상위 30% 이내면 구간별 칭호(RankTitle)를, 그 밖이면 기본 메달 문구를 앞에 붙인다.
     * 백분위는 이미 계산된 Percentile 값을 재사용하고, 칭호는 topPercent 매핑만 얹는다(중복 계산 없음).
     */
    private fun percentileLine(p: Percentile): String {
        val badge = RankTitle.of(p.topPercent)?.let { "${it.emoji} ${it.label} · " } ?: "🏅 "
        return "${badge}\n이번 시즌 상위 ${p.topPercent}%"
    }

    /**
     * 봇(채팅방) 랭킹 TOP 10. 빈 랭킹은 안내 메시지로 변환.
     * 각 줄의 사용자 이름은 "{{#mentions.userN}}" 자리표시자로 두고, extra.mentions 에 botUserKey 를 등록해
     * 카카오가 실제 닉네임(@사용자) 멘션으로 치환하게 한다(STEP 12 배포 피드백 — 원시 키 노출 제거).
     */
    private fun formatRanking(botKey: String): SkillResponse {
        val ranking = rankingService.getBotRanking(botKey)
        if (ranking.isEmpty()) {
            return SkillResponse.text("아직 랭킹에 등록된 점수가 없습니다. 게임에서 정답을 맞히면 점수가 쌓여요.")
        }

        val mentions = LinkedHashMap<String, SkillResponse.Mention>()
        val text = buildString {
            appendLine("🏆 이 채팅방 랭킹 TOP ${ranking.size}")
            ranking.forEach { e ->
                val key = "user${e.rank}" // 텍스트 자리표시자 키와 mentions 맵 키가 대응해야 한다.
                mentions[key] = SkillResponse.Mention(type = "botUserKey", id = e.botUserKey)
                // 상위 30/20/10% 구간이면 RankTitle 이모지로 강조(구간 밖·표본 부족이면 빈 문자열).
                val badge = e.title?.let { "${it.emoji} " } ?: ""
                appendLine("${e.rank}위  $badge{{#mentions.$key}}  ${e.score}점")
            }
        }.trimEnd()
        return SkillResponse.textWithMentions(text, mentions)
    }

    /**
     * 게임 규칙: STRIKE/BALL/OUT 규칙 요약. 알 수 없는 발화(HELP fallback)도 이 메시지로 안내한다.
     * BaseballJudge 판정과 문구를 일치시킨다: STRIKE=자리+숫자, BALL=숫자만(자리 다름), OUT=0S 0B.
     * 자릿수는 GameService.DIGITS로 단일화, 예시 숫자는 이해용 고정 값(DIGITS=4 기준).
     */
    private fun helpMessage(): String {
        val n = GameService.DIGITS
        return """
            서로 다른 ${n}자리 숫자를 맞혀요.
            - STRIKE : 숫자·자리 모두 일치
            - BALL : 숫자만 맞고 자리 틀림
            - OUT : 맞는 숫자 없음 (0S 0B)
            예) 정답 1234 · 추측 1325 → 1S 2B
        """.trimIndent()
    }
}
