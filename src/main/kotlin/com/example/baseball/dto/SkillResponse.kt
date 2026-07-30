package com.example.baseball.dto

import com.fasterxml.jackson.annotation.JsonInclude

/**
 * 카카오 오픈빌더 스킬 응답 (version 2.0).
 *
 * outputs[] 안에 simpleText 또는 basicCard 중 하나가 담긴다.
 * - simpleText 응답:
 *   { "version": "2.0", "template": { "outputs": [ { "simpleText": { "text": "..." } } ] } }
 * - basicCard 응답(썸네일 + title/description + buttons):
 *   { "version": "2.0", "template": { "outputs": [ { "basicCard": { ... } } ] } }
 *
 * NON_NULL: 사용하지 않는 필드(예: simpleText 응답의 basicCard)를 직렬화에서 제외해야
 * 카카오가 `"basicCard": null` 같은 값을 스펙 위반으로 거부하지 않는다.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class SkillResponse(
    val version: String,
    val template: Template,
    // 오픈채팅 멘션(@닉네임)용. simpleText 안의 "{{#mentions.userN}}" 자리표시자를 카카오가
    // 여기 등록된 botUserKey의 실제 닉네임 멘션으로 치환한다. 멘션이 없으면 직렬화에서 제외(NON_NULL).
    val extra: Extra? = null,
) {
    data class Template(
        val outputs: List<Output>,
    )

    /** 응답 부가 정보. 지금은 멘션만 담는다. */
    data class Extra(
        val mentions: Map<String, Mention>,
    )

    /**
     * 멘션 대상 한 명. text의 "{{#mentions.<키>}}"가 이 멘션으로 치환된다.
     * type="botUserKey" 이면 id 는 해당 채팅방의 botUserKey(=오픈채팅 사용자 키)다.
     */
    data class Mention(
        val type: String,
        val id: String,
    )

    /** outputs 원소. simpleText / basicCard / textCard 중 하나만 채운다. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    data class Output(
        val simpleText: SimpleText? = null,
        val basicCard: BasicCard? = null,
        val textCard: TextCard? = null,
    )

    data class SimpleText(
        val text: String,
    )

    /**
     * 텍스트 카드. 썸네일 없이 title/description + 버튼만 필요할 때 사용(예: 포기 응답).
     * title/description 중 최소 하나 필수. 단일형은 합쳐 최대 400자.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    data class TextCard(
        val title: String? = null,
        val description: String? = null,
        val buttons: List<Button>? = null,
    ) {
        init {
            require(title != null || description != null) { "title/description 중 최소 하나는 필요합니다." }
            title?.let { require(it.length <= BasicCard.TITLE_MAX) { "title은 ${BasicCard.TITLE_MAX}자 이하여야 합니다." } }
            description?.let { require(it.length <= DESC_MAX) { "description은 ${DESC_MAX}자 이하여야 합니다." } }
            buttons?.let { require(it.size <= BasicCard.BUTTON_MAX) { "buttons는 최대 ${BasicCard.BUTTON_MAX}개입니다." } }
        }

        companion object {
            const val DESC_MAX = 400 // 단일형 title+description 합산 상한(간단히 description 단독 상한으로 검증)
        }
    }

    /**
     * 카카오 BasicCard. 썸네일은 필수, title/description/buttons는 선택.
     * 규격 위반을 "생성 시점"에 차단한다(fail-fast) — 잘못된 카드가 카카오로 나가 렌더 실패하는 것보다,
     * 서버에서 먼저 터뜨려 테스트·로그로 관측하는 편이 안전하다.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    data class BasicCard(
        val thumbnail: Thumbnail,
        val title: String? = null,
        val description: String? = null,
        val buttons: List<Button>? = null,
        // "horizontal"이면 버튼을 가로로 정렬(한 줄 최대 2개), "vertical"이면 세로(최대 5개). null이면 카카오 기본(vertical).
        val buttonLayout: String? = null,
    ) {
        init {
            title?.let {
                require(it.length <= TITLE_MAX) { "title은 ${TITLE_MAX}자 이하여야 합니다(현재 ${it.length})." }
            }
            description?.let {
                require(it.length <= DESC_MAX) { "description은 ${DESC_MAX}자 이하여야 합니다(현재 ${it.length})." }
            }
            buttons?.let {
                require(it.size <= BUTTON_MAX) { "buttons는 최대 ${BUTTON_MAX}개입니다(현재 ${it.size})." }
            }
        }

        companion object {
            const val TITLE_MAX = 50
            const val DESC_MAX = 230
            const val BUTTON_MAX = 3 // 세로 레이아웃 기준 최대 3개
        }
    }

    /**
     * 썸네일. width/height를 안 주면 카카오가 1:1 프레임에 넣어, 2:1 이미지엔 위아래 여백(레터박스)이 생긴다.
     * 단일 카드는 2:1(800×400) 또는 1:1(800×800)만 지원 — 실제 이미지 비율과 맞춰서 넣는다.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    data class Thumbnail(
        val imageUrl: String,
        val altText: String? = null,
        val width: Int? = null,
        val height: Int? = null,
    )

    /**
     * 카드 버튼. action에 따라 필요한 필드가 다르다.
     * - "message" : messageText (해당 문구를 사용자가 입력한 것처럼 재발화)
     * - "block"   : blockId    (특정 블록 호출)
     * - "webLink" : webLinkUrl
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    data class Button(
        val label: String,
        val action: String,
        val messageText: String? = null,
        val blockId: String? = null,
        val webLinkUrl: String? = null,
    ) {
        companion object {
            /** '메시지' 버튼: 누르면 messageText를 사용자가 입력한 것처럼 재발화한다. */
            fun message(label: String, messageText: String): Button =
                Button(label = label, action = "message", messageText = messageText)

            /**
             * 오픈채팅 멘션 프리필용 버튼. 누르면 입력창에 "@봇 "만 채워지고 유저가 곧바로 숫자를 이어 친다.
             *
             * `action = "mention"` 은 그 용도로 만들어진 액션이라 messageText 가 필요 없다.
             * 예전엔 `action = "message"` + messageText 로 흉내냈는데, messageText 를 비우면 카카오가
             * "값 없음"으로 보고 버튼 label("제출")을 대신 프리필해 "@봇 제출"이 노출됐다. 제로폭 공백을
             * 넣어 우회하던 건 그 시절 얘기다 — "mention" 액션엔 그 문제가 없다.
             */
            fun mentionPrefill(label: String): Button =
                Button(label = label, action = "mention")

            /**
             * 안내/막다른 응답 공용 버튼: 멘션(오픈채팅 프리필) + 게임 규칙 재발화.
             * "도움말"은 카카오 기본 블록(예약)이라 재발화 문구로 쓰지 않고 "게임 규칙"(스킬 카드로 라우팅)을 쓴다.
             */
            fun guideButtons(mentionLabel: String = "멘션"): List<Button> =
                listOf(mentionPrefill(mentionLabel), message("게임 규칙", "게임 규칙"))
        }
    }

    companion object {
        /** 단순 텍스트 응답 한 개를 만드는 팩토리. */
        fun text(message: String): SkillResponse =
            SkillResponse(
                version = "2.0",
                template = Template(listOf(Output(simpleText = SimpleText(message)))),
            )

        /**
         * 멘션이 포함된 텍스트 응답 팩토리.
         * message 안의 "{{#mentions.<키>}}" 자리표시자와 mentions 맵의 키가 대응해야 한다.
         * mentions 가 비면 일반 text 응답과 동일(extra 생략)하다.
         */
        fun textWithMentions(message: String, mentions: Map<String, Mention>): SkillResponse =
            SkillResponse(
                version = "2.0",
                template = Template(listOf(Output(simpleText = SimpleText(message)))),
                extra = if (mentions.isEmpty()) null else Extra(mentions),
            )

        /** BasicCard 응답 한 개를 만드는 팩토리. */
        fun card(card: BasicCard): SkillResponse =
            SkillResponse(
                version = "2.0",
                template = Template(listOf(Output(basicCard = card))),
            )

        /** TextCard(썸네일 없는 버튼 카드) 응답 한 개를 만드는 팩토리. */
        fun textCard(card: TextCard): SkillResponse =
            SkillResponse(
                version = "2.0",
                template = Template(listOf(Output(textCard = card))),
            )
    }
}
