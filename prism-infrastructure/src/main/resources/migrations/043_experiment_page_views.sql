CREATE TABLE experiment_page_views (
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
