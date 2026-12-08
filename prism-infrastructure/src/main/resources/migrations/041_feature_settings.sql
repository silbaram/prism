CREATE TABLE feature_definitions (
    feature_key VARCHAR(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin PRIMARY KEY,
    description VARCHAR(255) NOT NULL,
    parameters_json TEXT NOT NULL
);

ALTER TABLE experiments
    ADD COLUMN feature_key VARCHAR(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    ADD COLUMN reserved_feature_key VARCHAR(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin
        GENERATED ALWAYS AS (CASE WHEN status IN ('ACTIVE', 'SCHEDULED') THEN feature_key ELSE NULL END) STORED,
    ADD CONSTRAINT fk_experiment_feature FOREIGN KEY (feature_key) REFERENCES feature_definitions(feature_key),
    ADD CONSTRAINT uq_reserved_feature UNIQUE (reserved_feature_key),
    ADD INDEX idx_experiment_feature_status (feature_key, status);

ALTER TABLE variants ADD COLUMN settings_json TEXT NULL;
