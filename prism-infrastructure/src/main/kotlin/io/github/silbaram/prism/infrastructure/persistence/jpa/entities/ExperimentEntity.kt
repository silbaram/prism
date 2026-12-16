package io.github.silbaram.prism.infrastructure.persistence.jpa.entities

import jakarta.persistence.*
import org.hibernate.annotations.BatchSize
import java.time.LocalDateTime

@Entity
@Table(name = "experiments")
class ExperimentEntity(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "experiment_key", nullable = false, unique = true)
    var key: String,

    @Column(nullable = false)
    var description: String,

    @Column(name = "goal_event_name", nullable = false)
    var goalEventName: String,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var status: ExperimentStatus = ExperimentStatus.DRAFT,

    @BatchSize(size = 64)
    @OneToMany(mappedBy = "experiment", cascade = [CascadeType.ALL], orphanRemoval = true, fetch = FetchType.LAZY)
    @OrderBy("id ASC")
    var variants: MutableList<VariantEntity> = mutableListOf(),

    @BatchSize(size = 64)
    @OneToMany(mappedBy = "experiment", cascade = [CascadeType.ALL], orphanRemoval = true, fetch = FetchType.LAZY)
    @OrderBy("id ASC")
    var targetingRules: MutableList<TargetingRuleEntity> = mutableListOf(),

    @Column(nullable = false)
    var createdAt: LocalDateTime = LocalDateTime.now(),

    var updatedAt: LocalDateTime = LocalDateTime.now(),

    @Column(name = "configuration_locked", nullable = false)
    var configurationLocked: Boolean = false,
    @Column(name = "traffic_allocation", nullable = false)
    var trafficAllocation: Int = 100,
    @Convert(converter = UtcLogTimestampConverter::class)
    @Column(name = "starts_at")
    var startsAt: LocalDateTime? = null,
    @Convert(converter = UtcLogTimestampConverter::class)
    @Column(name = "ends_at")
    var endsAt: LocalDateTime? = null,
    @ElementCollection
    @CollectionTable(name = "experiment_guardrails", joinColumns = [JoinColumn(name = "experiment_id")])
    @Column(name = "event_name", nullable = false)
    var guardrailEventNames: MutableSet<String> = linkedSetOf(),
    @Column(name = "layer_key") var layerKey: String? = null,
    @Column(name = "layer_start") var layerStart: Int? = null,
    @Column(name = "layer_end") var layerEnd: Int? = null,
    @Column(name = "sticky_bucketing", nullable = false) var stickyBucketing: Boolean = false,
    @Column(name = "feature_key", length = 100) var featureKey: String? = null,
    @Version @Column(name = "edit_version", nullable = false)
    var editVersion: Long = 0,
    @Enumerated(EnumType.STRING)
    @Column(name = "release_decision", length = 16)
    var releaseDecision: ReleaseDecision? = null,
    @Column(name = "adopted_variant")
    var adoptedVariant: String? = null,
    @Column(name = "previous_live_settings", columnDefinition = "TEXT")
    var previousLiveSettings: String? = null,
    @Column(name = "previous_live_experiment_id")
    var previousLiveExperimentId: Long? = null,
    @Embedded var automation: GuardrailAutomation? = null
) {
    fun addVariant(variant: VariantEntity) {
        variants.add(variant)
        variant.experiment = this
    }

    fun addTargetingRule(rule: TargetingRuleEntity) {
        targetingRules.add(rule)
        rule.experiment = this
    }
}

enum class ReleaseDecision(val label: String) {
    ADOPT("변형 채택"), KEEP("기존값 유지"), DEFER("판단 보류"), ROLLBACK("이전 운영값 복구")
}

enum class ExperimentStatus {
    DRAFT, SCHEDULED, ACTIVE, PAUSED, ENDED
}
