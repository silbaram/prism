package io.github.silbaram.prism.sdk

import io.github.silbaram.prism.common.rest.dto.config.*

internal const val SDK_TEST_KEY = "prism-test-api-key-0123456789abcdef"

internal fun testHoldout(key: String = "global-v1", basisPoints: Int = 0, configured: Boolean = false) =
    HoldoutConfig(key, basisPoints, configured)

internal fun testConfig(version: String, experiments: List<ExperimentConfig>, holdout: HoldoutConfig = testHoldout(),
                        revision: Long = 0) = ConfigResponse(version, experiments, holdout, revision, emptyMap())

internal fun testExperiment(key: String, status: String, variants: List<VariantConfig>, targetingRules: List<String> = emptyList(),
                            featureKey: String? = null, endsAt: String? = null, stickyBucketing: Boolean = false) =
    ExperimentConfig(key, status, variants, targetingRules, "purchase", 100, null, endsAt, null, stickyBucketing, featureKey)
