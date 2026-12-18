package io.github.silbaram.prism.core.model

/** Only the service renders these slots. No selectors, styles or HTML cross the feature boundary. */
enum class VisualSlot(
    val id: String,
    val label: String,
    val sample: Any,
    val limit: Int = 0,
    val choices: List<String> = emptyList()
) {
    HEADING("heading", "제목", "주문 요약", 48),
    DESCRIPTION("description", "설명", "배송지와 결제 금액을 확인해 주세요.", 120),
    BUTTON("button", "버튼 문구", "모의 결제", 32),
    BANNER("banner", "배너 문구", "첫 주문 혜택을 확인하세요", 64),
    SHOW_BANNER("showBanner", "배너 표시", true),
    TONE("tone", "버튼 색상", "indigo", choices = listOf("indigo", "teal", "orange")),
    SIZE("size", "버튼 크기", "medium", choices = listOf("small", "medium", "large")),
    LAYOUT("layout", "레이아웃", "standard", choices = listOf("standard", "compact", "wide"));

    fun validate(value: Any) {
        when {
            this == SHOW_BANNER -> require(value is Boolean) { "배너 표시는 참·거짓으로 지정하세요." }
            choices.isNotEmpty() -> require(value in choices) { "$label 항목은 ${choices.joinToString()} 중에서 선택하세요." }
            else -> require(value is String && value.isNotBlank() && value.length <= limit &&
                !unsafe.containsMatchIn(value)) { "$label 항목은 태그와 제어 문자 없이 1–${limit}자로 입력하세요." }
        }
    }

    companion object {
        private val unsafe = Regex("""[<>\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]""")
    }
}
