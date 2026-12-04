-- Immutable engine results; the latest job result remains compatible with existing DLP APIs.
ALTER TABLE dlp_scans ADD COLUMN run_generation BIGINT NOT NULL DEFAULT 0,
                      ADD COLUMN engine_run_id VARCHAR(36) NULL;
ALTER TABLE files_versions ADD COLUMN text_complete BOOLEAN NULL;
ALTER TABLE version_diffs ADD COLUMN source_text_complete BOOLEAN NULL;
CREATE TABLE inspection_runs (
    run_id VARCHAR(36) NOT NULL PRIMARY KEY,
    scan_id BIGINT UNSIGNED NULL,
    content_id VARCHAR(100) NOT NULL,
    owner_uid VARCHAR(190) NULL,
    text_sha256 CHAR(64) NOT NULL,
    scope VARCHAR(8) NOT NULL,
    decision_source VARCHAR(16) NOT NULL,
    details_json LONGTEXT NOT NULL,
    created_at BIGINT NOT NULL,
    INDEX ix_inspection_scan (scan_id,created_at),
    INDEX ix_inspection_owner (owner_uid,created_at),
    CONSTRAINT fk_inspection_scan FOREIGN KEY (scan_id) REFERENCES dlp_scans(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
