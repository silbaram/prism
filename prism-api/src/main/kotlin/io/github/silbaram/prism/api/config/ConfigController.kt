package io.github.silbaram.prism.api.config

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.github.benmanes.caffeine.cache.Caffeine
import io.github.silbaram.prism.common.rest.dto.config.*
import io.github.silbaram.prism.core.model.FeatureSettings
import io.github.silbaram.prism.core.model.validateExperimentIdentities
import io.github.silbaram.prism.core.model.validateVariantWeights
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.ExperimentStatus
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.FeatureDefinitionRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.repository.PopulationPolicyRepository
import io.github.silbaram.prism.infrastructure.persistence.jpa.entities.layerAllocation
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import java.util.HexFormat
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.request.WebRequest
import java.security.MessageDigest
import java.time.Duration
import org.slf4j.LoggerFactory

@Service
class ConfigSnapshotLoader(private val experiments: ExperimentRepository, private val policies: PopulationPolicyRepository,
                           private val features: FeatureDefinitionRepository,
                           private val changes: io.github.silbaram.prism.infrastructure.persistence.jpa.repository.ExperimentChangeRepository) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val mapper = jacksonObjectMapper()
    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    fun load(): ConfigResponse {
        val revision = changes.latestRevision()
        val storedPolicy = policies.findById(1).orElseThrow()
        val policy = storedPolicy.toDomain()
        val holdout = HoldoutConfig(policy.key, policy.basisPoints, storedPolicy.holdoutBasisPoints != null)
        val definitions = experiments.findAllByStatus(ExperimentStatus.ACTIVE).sortedBy { it.key }.mapNotNull { entity ->
            val feature = entity.featureKey
            // Isolate malformed definitions so other experiments stay available.
            try {
                validateExperimentIdentities(entity.key, entity.variants.map { it.name })
                validateVariantWeights(entity.variants.map { it.weight })
                require(entity.trafficAllocation in 0..100)
                require(entity.startsAt == null || entity.endsAt == null || entity.startsAt!! < entity.endsAt!!)
                val layer = entity.layerAllocation()
                require(feature == null || FeatureSettings.validKey(feature))
                val variants = entity.variants.map {
                    val settings = if (feature == null) null else FeatureSettings.readValues(requireNotNull(it.settingsJson))
                    VariantConfig(it.name, it.weight, settings)
                }
                ExperimentConfig(entity.key, entity.status.name, variants,
                    entity.targetingRules.map { it.expression }, entity.goalEventName, entity.trafficAllocation,
                    entity.startsAt?.toInstant(java.time.ZoneOffset.UTC)?.toString(),
                    entity.endsAt?.toInstant(java.time.ZoneOffset.UTC)?.toString(),
                    layer?.let { LayerConfig(it.key, it.start, it.end) }, entity.stickyBucketing, feature)
            } catch (exception: IllegalArgumentException) {
                logger.warn("Excluding invalid active experiment: id={}, reason={}", entity.id, exception.message)
                null
            }
        }
        val liveFeatures = buildMap {
            for (release in features.liveSettings()) {
                try {
                    put(release.key, FeatureSettings.readValues(release.settings))
                } catch (_: IllegalArgumentException) {
                    logger.warn("Excluding invalid live settings for feature {}", release.key)
                }
            }
        }
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(mapper.writeValueAsBytes(listOf(holdout, definitions, liveFeatures)))
            .let(HexFormat.of()::formatHex)
        return ConfigResponse(hash, definitions, holdout, revision, liveFeatures)
    }
}

@Service
class ConfigService(
    private val loader: ConfigSnapshotLoader,
    @Value("\${prism.config.cache-ttl:PT5S}") ttl: Duration
) {
    init { require(!ttl.isNegative && !ttl.isZero) { "Config cache TTL must be positive" } }
    private val snapshots = Caffeine.newBuilder().expireAfterWrite(ttl).build<Unit, ConfigResponse> { loader.load() }

    fun snapshot(): ConfigResponse = snapshots.get(Unit)
    fun invalidate() = snapshots.invalidateAll()
}

internal fun ConfigResponse.entityTag() = "\"${revision}-${version}\""

@RestController
class ConfigController(private val configs: ConfigService) {
    @GetMapping("/v1/config")
    fun config(request: WebRequest): ResponseEntity<ConfigResponse> {
        val snapshot = configs.snapshot()
        val etag = snapshot.entityTag()
        if (request.checkNotModified(etag)) return ResponseEntity.status(304).eTag(etag).build()
        return ResponseEntity.ok().eTag(etag).header("Cache-Control", "no-cache").body(snapshot)
    }
}
