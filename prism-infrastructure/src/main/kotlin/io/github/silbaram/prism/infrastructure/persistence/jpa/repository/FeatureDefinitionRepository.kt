package io.github.silbaram.prism.infrastructure.persistence.jpa.repository

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.FeatureDefinitionEntity
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query

interface FeatureDefinitionRepository : JpaRepository<FeatureDefinitionEntity, String> {
    @Modifying
    @Query(value = "INSERT INTO feature_definitions (feature_key, description, parameters_json) VALUES (:key, :description, :parameters)", nativeQuery = true)
    fun insert(key: String, description: String, parameters: String): Int
}
