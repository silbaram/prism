CREATE TABLE IF NOT EXISTS prism_installation (
    id INT PRIMARY KEY,
    stage VARCHAR(16) NOT NULL,
    installation_id VARCHAR(64) NOT NULL,
    project_key VARCHAR(32) NOT NULL,
    CONSTRAINT ck_installation_singleton CHECK (id = 1)
);

CREATE TABLE IF NOT EXISTS project_teams (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(80) NOT NULL UNIQUE,
    team_role VARCHAR(16) NOT NULL,
    version BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS project_members (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    username VARCHAR(100) NOT NULL UNIQUE,
    password_hash VARCHAR(60) NOT NULL,
    team_id BIGINT NOT NULL,
    enabled BOOLEAN NOT NULL,
    version BIGINT NOT NULL,
    FOREIGN KEY (team_id) REFERENCES project_teams(id)
);

CREATE TABLE IF NOT EXISTS project_access_log (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    actor VARCHAR(100) NOT NULL,
    description VARCHAR(512) NOT NULL,
    changed_at TIMESTAMP(6) NOT NULL
);

CREATE TABLE IF NOT EXISTS experiment_layers (
    layer_key VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin PRIMARY KEY,
    description VARCHAR(255) NOT NULL
);

CREATE TABLE IF NOT EXISTS feature_definitions (
    feature_key VARCHAR(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin PRIMARY KEY,
    description VARCHAR(255) NOT NULL,
    parameters_json TEXT NOT NULL,
    live_settings_json TEXT NULL,
    live_experiment_id BIGINT NULL,
    release_version BIGINT NOT NULL DEFAULT 0
);

-- MySQL 8.0.19+. Identity strings use exact, case-sensitive, NO PAD comparisons.
-- 1. 실험 테이블
CREATE TABLE IF NOT EXISTS experiments (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    experiment_key VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL UNIQUE,
    description VARCHAR(255) NOT NULL,
    goal_event_name VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL
        CHECK (REGEXP_LIKE(goal_event_name, '[^[:space:]]')),
    status VARCHAR(50) NOT NULL,
    edit_version BIGINT NOT NULL DEFAULT 0,
    release_decision VARCHAR(16) NULL,
    adopted_variant VARCHAR(255) NULL,
    previous_live_settings TEXT NULL,
    previous_live_experiment_id BIGINT NULL,
    configuration_locked BOOLEAN NOT NULL DEFAULT FALSE,
    layer_key VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    layer_start INT NULL,
    layer_end INT NULL,
    sticky_bucketing BOOLEAN NOT NULL DEFAULT FALSE,
    feature_key VARCHAR(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    reserved_feature_key VARCHAR(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin
        GENERATED ALWAYS AS (CASE WHEN status IN ('ACTIVE', 'SCHEDULED') THEN feature_key ELSE NULL END) STORED,
    CONSTRAINT fk_experiment_feature FOREIGN KEY (feature_key) REFERENCES feature_definitions(feature_key),
    CONSTRAINT uq_reserved_feature UNIQUE (reserved_feature_key),
    INDEX idx_experiment_feature_status (feature_key, status),
    INDEX idx_experiment_layer (layer_key, layer_start, layer_end),
    CONSTRAINT fk_experiment_layer FOREIGN KEY (layer_key) REFERENCES experiment_layers(layer_key),
    traffic_allocation INT NOT NULL DEFAULT 100,
    guardrail_minutes INT NULL,
    guardrail_steps VARCHAR(64) NULL,
    guardrail_stage_at DATETIME(6) NULL,
    starts_at TIMESTAMP(6) NULL,
    ends_at TIMESTAMP(6) NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_experiment_key (experiment_key),
    INDEX idx_status (status),
    INDEX idx_experiment_schedule (status, starts_at, ends_at)
);

CREATE TABLE IF NOT EXISTS experiment_implementation_checks (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    experiment_id BIGINT NOT NULL UNIQUE,
    implemented BOOLEAN NOT NULL,
    fallback_verified BOOLEAN NOT NULL,
    updated_by VARCHAR(255) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    version BIGINT NOT NULL,
    CONSTRAINT fk_implementation_experiment FOREIGN KEY (experiment_id) REFERENCES experiments(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS population_policy (
    id BIGINT PRIMARY KEY,
    holdout_key VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    holdout_basis_points INT NULL
);
INSERT IGNORE INTO population_policy (id, holdout_key, holdout_basis_points) VALUES (1, 'global-v1', NULL);

CREATE TABLE IF NOT EXISTS experiment_identities (
    account_hash VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    user_id VARCHAR(43) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE
);

CREATE TABLE IF NOT EXISTS sticky_assignments (
    id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin PRIMARY KEY,
    experiment_key VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    user_id VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    variant VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL
);

-- 2. 변형 테이블
CREATE TABLE IF NOT EXISTS variants (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    weight INT NOT NULL,
    settings_json TEXT NULL,
    experiment_id BIGINT NOT NULL,
    FOREIGN KEY (experiment_id) REFERENCES experiments(id) ON DELETE CASCADE,
    INDEX idx_experiment_id (experiment_id)
);

-- 3. 타겟팅 규칙 테이블
CREATE TABLE IF NOT EXISTS targeting_rules (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    rule_expression TEXT NOT NULL,
    experiment_id BIGINT,
    FOREIGN KEY (experiment_id) REFERENCES experiments(id) ON DELETE CASCADE,
    INDEX idx_experiment_id (experiment_id)
);

-- 4. 노출 로그 테이블
CREATE TABLE IF NOT EXISTS log_impression (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    experiment_key VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    variant VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    user_id VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    received_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    timestamp TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    event_id VARCHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    UNIQUE INDEX uk_impression_event_id (event_id),
    INDEX idx_experiment_time (experiment_key, timestamp),
    INDEX idx_user_experiment (user_id, experiment_key, id),
    INDEX idx_user_experiment_occurred (user_id, experiment_key, timestamp, event_id, id),
    INDEX idx_impression_journey (experiment_key, user_id, variant(191), timestamp, id)
);

-- 5. 전환 로그 테이블
CREATE TABLE IF NOT EXISTS experiment_page_views (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    impression_id BIGINT NOT NULL,
    experiment_key VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    variant VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    user_id VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    session_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    occurred_at DATETIME(6) NOT NULL,
    path VARCHAR(512) NOT NULL,
    entry_path VARCHAR(512) NULL,
    referrer_host VARCHAR(253) NULL,
    utm_source VARCHAR(120) NULL,
    utm_medium VARCHAR(120) NULL,
    utm_campaign VARCHAR(120) NULL,
    INDEX idx_page_view_window (experiment_key, occurred_at, id),
    INDEX idx_page_view_user_window (experiment_key, user_id, occurred_at, id),
    CONSTRAINT fk_page_view_impression FOREIGN KEY (impression_id) REFERENCES log_impression(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS log_conversion (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    experiment_key VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    variant VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    user_id VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    impression_id BIGINT NOT NULL,
    event_name VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    received_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    timestamp TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    event_id VARCHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    amount_minor BIGINT NULL,
    currency VARCHAR(3) NULL,
    item_count INT NULL,
    refunded_minor BIGINT NOT NULL DEFAULT 0,
    UNIQUE INDEX uk_conversion_event_id (event_id),
    INDEX idx_business_events (experiment_key, user_id, timestamp),
    INDEX idx_experiment_key (experiment_key),
    CONSTRAINT fk_conversion_impression FOREIGN KEY (impression_id) REFERENCES log_impression(id),
    INDEX idx_variant (variant),
    INDEX idx_user_id (user_id),
    INDEX idx_conversion_received (experiment_key, received_at),
    INDEX idx_conversion_goal (experiment_key, event_name, variant),
    INDEX idx_conversion_event_name (event_name),
    INDEX idx_conversion_journey (experiment_key, user_id, variant(191), timestamp, id)
);

CREATE TABLE IF NOT EXISTS revenue_refund (
    event_id VARCHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin PRIMARY KEY,
    purchase_id BIGINT NOT NULL,
    amount_minor BIGINT NOT NULL,
    occurred_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT fk_refund_purchase FOREIGN KEY (purchase_id) REFERENCES log_conversion(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS event_definitions (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    event_name VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    description VARCHAR(1000) NOT NULL,
    UNIQUE INDEX uk_event_definition_name (event_name)
);

CREATE TABLE IF NOT EXISTS experiment_qa_assignments (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    experiment_id BIGINT NOT NULL,
    user_id VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    variant VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    UNIQUE INDEX uk_qa_assignment_user (experiment_id, user_id),
    INDEX idx_qa_assignment_experiment (experiment_id, id),
    CONSTRAINT fk_qa_assignment_experiment FOREIGN KEY (experiment_id) REFERENCES experiments(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS experiment_qa_exposures (
    id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    assignment_id BIGINT NOT NULL,
    assignment_version BIGINT NOT NULL,
    variant_id BIGINT NOT NULL,
    goal_event_name VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    exposed_at DATETIME(6) NOT NULL,
    converted_at DATETIME(6) NULL,
    INDEX idx_qa_exposure_assignment (assignment_id, assignment_version, exposed_at),
    CONSTRAINT fk_qa_exposure_assignment FOREIGN KEY (assignment_id) REFERENCES experiment_qa_assignments(id) ON DELETE CASCADE,
    CONSTRAINT fk_qa_exposure_variant FOREIGN KEY (variant_id) REFERENCES variants(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS saved_funnels (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    experiment_id BIGINT NOT NULL,
    name VARCHAR(120) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    description VARCHAR(1000) NOT NULL,
    steps_json LONGTEXT NOT NULL,
    window_hours INT NOT NULL,
    period_mode VARCHAR(16) NOT NULL,
    from_at DATETIME(6) NULL,
    until_at DATETIME(6) NULL,
    created_at TIMESTAMP(6) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    UNIQUE INDEX uk_saved_funnel_name (experiment_id, name),
    INDEX idx_saved_funnel_experiment (experiment_id, id),
    CONSTRAINT fk_saved_funnel_experiment FOREIGN KEY (experiment_id) REFERENCES experiments(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS event_receipts (
    event_id VARCHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin PRIMARY KEY,
    payload_hash VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    config_version VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL
);

CREATE TABLE IF NOT EXISTS experiment_changes (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    experiment_id BIGINT NOT NULL,
    experiment_key VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    action VARCHAR(32) NOT NULL,
    before_snapshot LONGTEXT NULL,
    after_snapshot LONGTEXT NULL,
    changed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    actor VARCHAR(255) NOT NULL CHECK (REGEXP_LIKE(actor, '[^[:space:]]')),
    INDEX idx_experiment_changes (experiment_id, id)
);

CREATE TABLE IF NOT EXISTS experiment_guardrails (
    experiment_id BIGINT NOT NULL,
    event_name VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    PRIMARY KEY (experiment_id, event_name),
    CONSTRAINT fk_guardrail_experiment FOREIGN KEY (experiment_id) REFERENCES experiments(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS guardrail_rules (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    experiment_id BIGINT NOT NULL,
    event_name VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    control_variant VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    minimum_users BIGINT NOT NULL,
    threshold_points DECIMAL(5,2) NOT NULL,
    recipient VARCHAR(120) NOT NULL,
    enabled BOOLEAN NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    UNIQUE (experiment_id, event_name),
    FOREIGN KEY (experiment_id) REFERENCES experiments(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS guardrail_alerts (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    rule_id BIGINT NOT NULL,
    variant VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    control_variant VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    control_users BIGINT NOT NULL,
    control_exposed BIGINT NOT NULL,
    variant_users BIGINT NOT NULL,
    variant_exposed BIGINT NOT NULL,
    threshold_points DECIMAL(5,2) NOT NULL,
    minimum_users BIGINT NOT NULL,
    recipient VARCHAR(120) NOT NULL,
    opened_at DATETIME(6) NOT NULL,
    stage_since DATETIME(6) NULL,
    closed_at DATETIME(6) NULL,
    close_reason VARCHAR(30) NULL,
    delivered_at DATETIME(6) NULL,
    next_attempt_at DATETIME(6) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    open_variant VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin
        GENERATED ALWAYS AS (CASE WHEN closed_at IS NULL THEN variant ELSE NULL END) STORED,
    CONSTRAINT uk_guardrail_open_variant UNIQUE (rule_id, open_variant),
    INDEX idx_guardrail_open (rule_id, closed_at),
    INDEX idx_guardrail_delivery (delivered_at, next_attempt_at, id),
    FOREIGN KEY (rule_id) REFERENCES guardrail_rules(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS pipeline_inbox (
    id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin PRIMARY KEY,
    event_id VARCHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    payload LONGTEXT NOT NULL,
    status VARCHAR(16) NOT NULL,
    attempts INT NOT NULL,
    retry_at TIMESTAMP(6) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    INDEX idx_pipeline_pending_age (status, created_at),
    INDEX idx_pipeline_due (status, retry_at, id)
);
CREATE TABLE IF NOT EXISTS pipeline_outbox (
    id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin PRIMARY KEY,
    kind VARCHAR(16) NOT NULL,
    payload LONGTEXT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    INDEX idx_pipeline_outbox_created (created_at)
);
CREATE TABLE IF NOT EXISTS targeting_attributes (
    attribute_name VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin PRIMARY KEY,
    value_type VARCHAR(16) NOT NULL,
    description VARCHAR(1000) NOT NULL
);
CREATE TABLE IF NOT EXISTS population_exposures (
    event_id VARCHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin PRIMARY KEY,
    cohort_key VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    user_id VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    variant VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    occurred_at TIMESTAMP(6) NOT NULL,
    INDEX idx_population_exposures (cohort_key, variant, user_id)
);
CREATE TABLE IF NOT EXISTS population_conversions (
    event_id VARCHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin PRIMARY KEY,
    cohort_key VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    user_id VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    variant VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    event_name VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    exposure_event_id VARCHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    occurred_at TIMESTAMP(6) NOT NULL,
    INDEX idx_population_outcomes (cohort_key, variant, user_id),
    CONSTRAINT fk_population_exposure FOREIGN KEY (exposure_event_id) REFERENCES population_exposures(event_id)
);

CREATE TABLE IF NOT EXISTS analysis_plans (
    experiment_id BIGINT PRIMARY KEY,
    control_variant VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    outcome_hours INT NOT NULL,
    lateness_hours INT NOT NULL,
    segments_json TEXT NOT NULL,
    cuped_enabled BOOLEAN NOT NULL,
    baseline_cutoff TIMESTAMP(6) NULL,
    baseline_metric VARCHAR(255) NULL,
    sample_design_json TEXT NULL,
    primary_metric VARCHAR(32) NOT NULL DEFAULT 'CONVERSION_RATE',
    metric_direction VARCHAR(16) NOT NULL DEFAULT 'INCREASE',
    revenue_currency VARCHAR(3) NULL,
    metric_name VARCHAR(60) NULL,
    metric_numerator VARCHAR(24) NULL,
    metric_denominator VARCHAR(24) NULL,
    metric_version INT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT fk_analysis_plan_experiment FOREIGN KEY (experiment_id) REFERENCES experiments(id)
);
CREATE TABLE IF NOT EXISTS analysis_observations (
    id VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin PRIMARY KEY,
    experiment_id BIGINT NOT NULL,
    user_id VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    variant VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    exposure_id BIGINT NOT NULL,
    exposed_at TIMESTAMP(6) NOT NULL,
    outcome_ends_at TIMESTAMP(6) NOT NULL,
    matures_at TIMESTAMP(6) NOT NULL,
    segments_json TEXT NOT NULL,
    baseline_value DOUBLE NULL,
    invalid_reason VARCHAR(64) NULL,
    outcome_value BIGINT NULL,
    outcome_denominator BIGINT NULL,
    finalized_at TIMESTAMP(6) NULL,
    finalization_retry_at TIMESTAMP(6) NULL,
    finalization_attempts INT NOT NULL DEFAULT 0,
    CONSTRAINT fk_analysis_observation_plan FOREIGN KEY (experiment_id) REFERENCES analysis_plans(experiment_id),
    CONSTRAINT fk_analysis_observation_exposure FOREIGN KEY (exposure_id) REFERENCES log_impression(id),
    UNIQUE INDEX uk_analysis_user (experiment_id, user_id),
    INDEX idx_analysis_maturity (finalized_at, matures_at, id),
    INDEX idx_analysis_samples (experiment_id, id)
);

CREATE TABLE IF NOT EXISTS experiment_approval (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    experiment_id BIGINT NOT NULL,
    experiment_key VARCHAR(255) NOT NULL,
    edit_version BIGINT NOT NULL,
    action VARCHAR(20) NOT NULL,
    allocation INT NULL,
    variant_id BIGINT NULL,
    release_version BIGINT NULL,
    reason VARCHAR(500) NULL,
    evidence LONGTEXT NULL,
    summary TEXT NOT NULL,
    requested_by VARCHAR(100) NOT NULL,
    requested_at DATETIME(6) NOT NULL,
    state VARCHAR(20) NOT NULL,
    decided_by VARCHAR(100) NULL,
    comment VARCHAR(500) NULL,
    decided_at DATETIME(6) NULL,
    version BIGINT NOT NULL,
    INDEX idx_approval_queue (state, id),
    INDEX idx_experiment_approval (experiment_id, state)
);

-- Only failed references. Successful retries are reconciled by receipt and payload hash.
CREATE TABLE IF NOT EXISTS attribution_failures (
    payload_hash VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin PRIMARY KEY,
    event_id VARCHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    experiment_key VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    variant VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    missing BOOLEAN NOT NULL,
    detected_at TIMESTAMP(6) NOT NULL,
    INDEX idx_attribution_window (experiment_key, detected_at),
    INDEX idx_attribution_expiry (detected_at)
);

CREATE TABLE IF NOT EXISTS quality_alerts (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    experiment_id BIGINT NOT NULL,
    recipient VARCHAR(120) NOT NULL,
    summary TEXT NOT NULL,
    opened_at TIMESTAMP(6) NOT NULL,
    closed_at TIMESTAMP(6) NULL,
    close_reason VARCHAR(40) NULL,
    next_attempt_at TIMESTAMP(6) NOT NULL,
    delivered_at TIMESTAMP(6) NULL,
    attempts INT NOT NULL DEFAULT 0,
    FOREIGN KEY (experiment_id) REFERENCES experiments(id) ON DELETE CASCADE,
    INDEX idx_quality_open (experiment_id, closed_at),
    INDEX idx_quality_delivery (delivered_at, next_attempt_at, id)
);

-- Normalized order ledger. Raw files, filenames and customer fields are never stored.
CREATE TABLE IF NOT EXISTS ledger_batches (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    experiment_id BIGINT NOT NULL,
    digest VARCHAR(64) NOT NULL,
    submitted_at TIMESTAMP(6) NOT NULL,
    submitted_by VARCHAR(100) NOT NULL,
    requested_at TIMESTAMP(6) NULL,
    requested_by VARCHAR(100) NULL,
    UNIQUE (experiment_id, digest),
    INDEX idx_ledger_history (experiment_id, id),
    FOREIGN KEY (experiment_id) REFERENCES experiments(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS ledger_entries (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    batch_id BIGINT NOT NULL,
    line_number INT NOT NULL,
    event_id VARCHAR(36) NOT NULL,
    exposure_id VARCHAR(36) NOT NULL,
    purchase_id VARCHAR(36) NULL,
    occurred_at TIMESTAMP(6) NOT NULL,
    amount_minor BIGINT NOT NULL,
    currency VARCHAR(3) NOT NULL,
    item_count INT NULL,
    state VARCHAR(16) NOT NULL,
    attempts INT NOT NULL,
    retry_at TIMESTAMP(6) NULL,
    UNIQUE (batch_id, event_id),
    INDEX idx_ledger_pending (batch_id, state),
    INDEX idx_ledger_due (state, retry_at, id),
    FOREIGN KEY (batch_id) REFERENCES ledger_batches(id) ON DELETE CASCADE
);
