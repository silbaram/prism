package io.github.silbaram.prism.infrastructure.persistence.jpa.entities

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Version
import jakarta.persistence.Table

@Entity
@Table(name = "feature_definitions")
class FeatureDefinitionEntity(
    @Id
    @Column(name = "feature_key", length = 100)
    val key: String,
    @Column(nullable = false)
    val description: String,
    @Column(name = "parameters_json", nullable = false, columnDefinition = "TEXT")
    val parametersJson: String,
    @Column(name = "live_settings_json", columnDefinition = "TEXT")
    var liveSettingsJson: String? = null,
    @Column(name = "live_experiment_id")
    var liveExperimentId: Long? = null,
    @Version @Column(name = "release_version", nullable = false)
    var releaseVersion: Long = 0
)
