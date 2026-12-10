package io.github.silbaram.prism.infrastructure.persistence.jpa.repository

import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.FeatureDefinitionEntity
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query

interface LiveFeatureSettings {
    val key: String
    val settings: String
}

interface FeatureDefinitionRepository : JpaRepository<FeatureDefinitionEntity, String> {
    @Query("SELECT f.key AS key, f.liveSettingsJson AS settings FROM FeatureDefinitionEntity f WHERE f.liveSettingsJson IS NOT NULL ORDER BY f.key")
    fun liveSettings(): List<LiveFeatureSettings>

    @Modifying
    @Query(value = "INSERT INTO feature_definitions (feature_key, description, parameters_json, release_version) VALUES (:key, :description, :parameters, 0)", nativeQuery = true)
    fun insert(key: String, description: String, parameters: String): Int
}
