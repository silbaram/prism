CREATE TABLE experiment_qa_exposures (
    id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    assignment_id BIGINT NOT NULL,
    assignment_version BIGINT NOT NULL,
    variant_id BIGINT NOT NULL,
    goal_event_name VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    exposed_at DATETIME(6) NOT NULL,
    converted_at DATETIME(6) NULL,
    INDEX idx_qa_exposure_assignment (assignment_id, assignment_version, exposed_at),
    CONSTRAINT fk_qa_exposure_assignment FOREIGN KEY (assignment_id) REFERENCES experiment_qa_assignments(id) ON DELETE CASCADE,
    CONSTRAINT fk_qa_exposure_variant FOREIGN KEY (variant_id) REFERENCES variants(id) ON DELETE CASCADE
);
