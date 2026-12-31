CREATE TABLE IF NOT EXISTS study_setting (
    id      BIGINT       NOT NULL PRIMARY KEY,
    name    VARCHAR(100) NOT NULL,
    version BIGINT       NOT NULL
) ENGINE = InnoDB;
