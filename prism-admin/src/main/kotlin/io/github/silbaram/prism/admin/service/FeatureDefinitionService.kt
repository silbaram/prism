package io.github.silbaram.prism.admin.service

import io.github.silbaram.prism.core.model.FeatureField
import io.github.silbaram.prism.core.model.FeatureSettings
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.FeatureDefinitionEntity
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.FeatureDefinitionRepository
import org.springframework.data.domain.Sort
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
class FeatureDefinitionService(private val features: FeatureDefinitionRepository) {
    @Transactional(readOnly = true)
    fun list(): List<FeatureDefinitionEntity> = features.findAll(Sort.by("key"))

    @Transactional(readOnly = true)
    fun definition(key: String): FeatureDefinitionEntity {
        require(FeatureSettings.validKey(key)) { "기능 키 형식을 확인하세요." }
        return features.findById(key).orElseThrow { IllegalArgumentException("등록된 기능을 선택하세요.") }
    }

    @Transactional(readOnly = true)
    fun fields(key: String): Map<String, FeatureField> = FeatureSettings.fields(definition(key).parametersJson)

    @Transactional
    fun register(key: String, description: String, parameters: String) {
        require(FeatureSettings.validKey(key)) { "기능 키는 소문자로 시작하고 영문 소문자, 숫자와 구분자(., _, -)를 사용하세요." }
        require(description.isNotBlank() && description.length <= 255) { "설명은 1–255자로 입력하세요." }
        FeatureSettings.fields(parameters)
        require(!features.existsById(key)) { "이미 등록된 기능 키입니다." }
        // Persist, rather than merge, a new key so concurrent requests cannot replace an existing schema.
        features.insert(key, description, parameters)
    }
}
