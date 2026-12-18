CREATE TABLE emp_business_connection_state (
    tenant VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    connection_key VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    epoch BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (tenant, connection_key)
) ENGINE=InnoDB;

ALTER TABLE emp_write_request
    ADD COLUMN connection_key VARCHAR(63) CHARACTER SET ascii COLLATE ascii_bin,
    ADD COLUMN connection_epoch BIGINT NOT NULL DEFAULT 0;
