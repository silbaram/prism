package io.github.silbaram.prism.core.model

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper

data class FeatureField(
    val defaultValue: Any,
    val options: List<String> = emptyList(),
    @get:com.fasterxml.jackson.annotation.JsonIgnore val visual: VisualSlot? = null
)

/** Small, flat configuration values supported by both service code and the Admin editor. */
object FeatureSettings {
    const val MAX_JSON_LENGTH = 16_384
    private val featureKey = Regex("[a-z][a-z0-9]*(?:[._-][a-z0-9]+)*")
    private val parameterKey = Regex("[A-Za-z][A-Za-z0-9_]{0,39}")
    private val mapper = ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    fun validKey(key: String): Boolean = key.length <= 100 && featureKey.matches(key)

    fun compatible(settings: Map<String, Any>, defaults: Map<String, Any>): Boolean =
        settings.keys == defaults.keys && settings.all { (key, value) ->
            (value is String || value is Boolean || value is Int) && defaults[key]?.javaClass == value.javaClass
        }

    fun validDefaults(values: Map<String, *>): Boolean =
        values.size in 1..20 && values.all { (key, value) ->
            parameterKey.matches(key) && (value is Boolean || value is Int || value is String && value.length <= 500)
        }

    fun fields(json: String): Map<String, FeatureField> {
        val root = readObject(json)
        require(root.size() in 1..20) { "기능 설정 항목은 1–20개로 등록하세요." }
        val assigned = mutableSetOf<VisualSlot>()
        return root.properties().asSequence().associate { (name, field) ->
            require(parameterKey.matches(name) && field.isObject && field.fieldNames().asSequence().all { it in setOf("default", "options", "visual") }) {
                "설정 이름과 default, options, visual 형식을 확인하세요."
            }
            val default = scalar(field.path("default"))
            val options = field.get("options")?.let { values ->
                require(default is String && values.isArray && values.size() in 1..20 &&
                    values.all { it.isTextual && it.textValue().length <= 500 }) { "options에는 문자열 선택지를 1–20개 지정하세요." }
                values.map(JsonNode::textValue).also {
                    require(it.distinct().size == it.size && default in it) { "선택지는 서로 달라야 하며 기본값을 포함해야 합니다." }
                }
            }.orEmpty()
            val visual = field.get("visual")?.let { node ->
                val slot = VisualSlot.entries.find { it.id == node.textValue() }
                    ?: throw IllegalArgumentException("지원하지 않는 화면 요소입니다.")
                require(assigned.add(slot)) { "화면 요소 ‘${slot.label}’은 한 번만 연결하세요." }
                require(slot.choices.isEmpty() || options.isNotEmpty()) { "화면 요소 ‘${slot.label}’의 선택지를 등록하세요." }
                slot.validate(default)
                options.forEach(slot::validate)
                slot
            }
            name to FeatureField(default, options, visual)
        }
    }

    fun resolve(fields: Map<String, FeatureField>, overrides: String): Map<String, Any> {
        val values = if (overrides.isBlank()) null else readObject(overrides)
        require(values == null || values.fieldNames().asSequence().all(fields::containsKey)) {
            "등록되지 않은 기능 설정 항목이 있습니다."
        }
        return fields.mapValues { (name, field) ->
            val value = values?.get(name)?.let(::scalar) ?: field.defaultValue
            require(value.javaClass == field.defaultValue.javaClass && (field.options.isEmpty() || value in field.options)) {
                "설정 ‘$name’의 자료형 또는 허용 값을 확인하세요."
            }
            field.visual?.validate(value)
            value
        }
    }

    fun readValues(json: String): Map<String, Any> {
        val root = readObject(json)
        require(root.size() in 1..20 && root.fieldNames().asSequence().all(parameterKey::matches)) {
            "기능 설정 항목을 확인하세요."
        }
        return root.properties().asSequence().associate { (name, value) -> name to scalar(value) }
    }

    fun write(values: Map<String, Any>): String = mapper.writeValueAsString(values)

    private fun readObject(json: String): JsonNode {
        require(json.length <= MAX_JSON_LENGTH) { "기능 설정은 ${MAX_JSON_LENGTH}자 이하여야 합니다." }
        val node = try { mapper.readTree(json) }
            catch (_: JsonProcessingException) { throw IllegalArgumentException("기능 설정은 중복 이름이 없는 JSON 객체로 입력하세요.") }
        require(node != null && node.isObject) { "기능 설정은 JSON 객체로 입력하세요." }
        return node
    }

    private fun scalar(node: JsonNode): Any = when {
        node.isBoolean -> node.booleanValue()
        node.isIntegralNumber && node.canConvertToInt() -> node.intValue()
        node.isTextual && node.textValue().length <= 500 -> node.textValue()
        else -> throw IllegalArgumentException("설정값은 문자열(최대 500자), 참·거짓 또는 32비트 정수여야 합니다.")
    }
}
