package io.github.silbaram.prism.starter

import io.github.silbaram.prism.sdk.PrismClient
import io.github.silbaram.prism.sdk.PrismClientOptions
import io.github.silbaram.prism.sdk.PrismExperimentClient
import io.github.silbaram.prism.core.targeting.JsonTargetingEvaluator
import io.github.silbaram.prism.core.targeting.TargetingEvaluator
import io.github.silbaram.prism.starter.aop.PrismExperimentAspect
import io.github.silbaram.prism.starter.aop.PrismTrackConversionAspect
import io.github.silbaram.prism.starter.aop.PrismTransactionLifecyclePostProcessor
import org.springframework.beans.factory.config.BeanPostProcessor
import io.github.silbaram.prism.starter.service.PrismConversionTracker
import io.github.silbaram.prism.starter.strategy.PrismStrategyResolver
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.EnableAspectJAutoProxy

@Configuration
@ConditionalOnClass(PrismClient::class)
@EnableConfigurationProperties(PrismProperties::class)
@EnableAspectJAutoProxy
class PrismAutoConfiguration(
    private val properties: PrismProperties
) {
    companion object {
        @Bean
        @JvmStatic
        @ConditionalOnBean(PrismExperimentClient::class)
        fun prismTransactionLifecyclePostProcessor(): BeanPostProcessor = PrismTransactionLifecyclePostProcessor()
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "prism.client", name = ["url"])
    fun prismClient(targetingEvaluator: TargetingEvaluator): PrismClient {
        require(!properties.requireDurableEvents ||
            properties.evaluationMode == io.github.silbaram.prism.sdk.EvaluationMode.REMOTE ||
            !properties.eventStoreDirectory.isNullOrBlank()) {
            "LOCAL durable delivery requires prism.client.event-store-directory on persistent storage"
        }
        return PrismClient(
            baseUrl = properties.url,
            timeout = properties.timeout,
            options = PrismClientOptions(
                evaluationMode = properties.evaluationMode,
                configSyncInterval = properties.configSyncInterval,
                initializationTimeout = properties.initializationTimeout,
                eventFlushInterval = properties.eventFlushInterval,
                eventBatchSize = properties.eventBatchSize,
                eventQueueCapacity = properties.eventQueueCapacity,
                exposureCacheMaximumSize = properties.exposureCacheMaximumSize,
                shutdownTimeout = properties.shutdownTimeout,
                flushTimeout = properties.flushTimeout,
                exposureDedupCapacity = properties.exposureDedupCapacity,
                apiKey = properties.apiKey,
                configStreaming = properties.configStreaming,
                targetingEvaluator = targetingEvaluator,
                maxConfigAge = properties.maxConfigAge,
                staleConfigPolicy = properties.staleConfigPolicy,
                eventStoreDirectory = properties.eventStoreDirectory?.let {
                    require(it.isNotBlank()) { "Event store directory cannot be blank" }
                    java.nio.file.Path.of(it)
                },
                stickyAssignmentStore = properties.stickyAssignmentsDirectory?.let {
                    io.github.silbaram.prism.sdk.FileStickyAssignmentStore(java.nio.file.Path.of(it))
                } ?: io.github.silbaram.prism.sdk.InMemoryStickyAssignmentStore()
            )
        )
    }

    @Bean
    @ConditionalOnMissingBean(TargetingEvaluator::class)
    fun prismTargetingEvaluator(): TargetingEvaluator = JsonTargetingEvaluator

    @Bean
    @ConditionalOnBean(PrismClient::class)
    @ConditionalOnMissingBean
    fun prismExperimentClient(prismClient: PrismClient): PrismExperimentClient {
        return PrismExperimentClient(prismClient, properties.assignmentCacheTtl, properties.assignmentCacheMaximumSize)
    }

    @Bean
    @ConditionalOnBean(PrismExperimentClient::class)
    @ConditionalOnMissingBean
    fun prismExperimentAspect(prismExperimentClient: PrismExperimentClient): PrismExperimentAspect {
        return PrismExperimentAspect(prismExperimentClient)
    }

    @Bean
    @ConditionalOnBean(PrismExperimentClient::class)
    @ConditionalOnMissingBean
    fun prismConversionTracker(prismExperimentClient: PrismExperimentClient): PrismConversionTracker {
        return PrismConversionTracker(prismExperimentClient)
    }

    @Bean
    @ConditionalOnBean(PrismExperimentClient::class)
    @ConditionalOnMissingBean
    fun prismTrackConversionAspect(prismExperimentClient: PrismExperimentClient): PrismTrackConversionAspect {
        return PrismTrackConversionAspect(prismExperimentClient)
    }

    @Bean
    @ConditionalOnBean(PrismExperimentClient::class)
    @ConditionalOnMissingBean
    fun prismStrategyResolver(
        applicationContext: ApplicationContext,
        prismExperimentClient: PrismExperimentClient
    ): PrismStrategyResolver {
        return PrismStrategyResolver(applicationContext, prismExperimentClient)
    }
}
