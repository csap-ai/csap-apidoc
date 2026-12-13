-- CSAP Apidoc 团队版 升级脚本:schema 版本 2 -> 3 (mysql)
-- 1.1 的库升到 1.6:只新增表。启动时 csap.team.database.create-tables=true 会自动执行本脚本并写 schema.version=3。
-- create-tables=false 时请先手工执行本脚本,再启动 1.6。
-- 由 server/generate-schema.sh 从 server/upgrade-3-template.sql 生成,不要手工修改。
-- 未在真实库验证的方言:dm、kingbase。

CREATE TABLE csap_team_doc_snapshot (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    env_key VARCHAR(32) NOT NULL,
    service VARCHAR(128) NOT NULL,
    content_hash VARCHAR(64) NOT NULL,
    doc_content LONGTEXT NOT NULL,
    doc_version VARCHAR(128),
    framework_version VARCHAR(64),
    prev_id BIGINT,
    change_count INT NOT NULL,
    breaking_count INT NOT NULL,
    warning_count INT NOT NULL,
    info_count INT NOT NULL,
    ignored_count INT NOT NULL,
    changes_json LONGTEXT,
    created_at BIGINT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE INDEX csap_team_doc_snapshot_svc ON csap_team_doc_snapshot (env_key, service, id);
CREATE INDEX csap_team_doc_snapshot_at ON csap_team_doc_snapshot (created_at);

CREATE TABLE csap_team_diff_ignore (
    service VARCHAR(128) NOT NULL PRIMARY KEY,
    rules_text LONGTEXT,
    updated_by VARCHAR(128),
    updated_at BIGINT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE csap_team_metric_minute (
    env_key VARCHAR(32) NOT NULL,
    service VARCHAR(128) NOT NULL,
    instance_key VARCHAR(192) NOT NULL,
    minute_at BIGINT NOT NULL,
    endpoint_hash VARCHAR(64) NOT NULL,
    method VARCHAR(16) NOT NULL,
    path VARCHAR(256) NOT NULL,
    req_count BIGINT NOT NULL,
    s4xx BIGINT NOT NULL,
    s5xx BIGINT NOT NULL,
    sum_us BIGINT NOT NULL,
    max_us BIGINT NOT NULL,
    hist LONGTEXT,
    PRIMARY KEY (env_key, service, instance_key, minute_at, endpoint_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE INDEX csap_team_metric_minute_svc ON csap_team_metric_minute (service, minute_at);
CREATE INDEX csap_team_metric_minute_at ON csap_team_metric_minute (minute_at);

CREATE TABLE csap_team_metric_hour (
    env_key VARCHAR(32) NOT NULL,
    service VARCHAR(128) NOT NULL,
    hour_at BIGINT NOT NULL,
    endpoint_hash VARCHAR(64) NOT NULL,
    method VARCHAR(16) NOT NULL,
    path VARCHAR(256) NOT NULL,
    req_count BIGINT NOT NULL,
    s4xx BIGINT NOT NULL,
    s5xx BIGINT NOT NULL,
    sum_us BIGINT NOT NULL,
    max_us BIGINT NOT NULL,
    hist LONGTEXT,
    PRIMARY KEY (env_key, service, hour_at, endpoint_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE INDEX csap_team_metric_hour_svc ON csap_team_metric_hour (service, hour_at);
CREATE INDEX csap_team_metric_hour_at ON csap_team_metric_hour (hour_at);

CREATE TABLE csap_team_metric_rule (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(128) NOT NULL,
    project_id BIGINT,
    service VARCHAR(128),
    env_key VARCHAR(32),
    metric VARCHAR(16) NOT NULL,
    threshold_value DOUBLE PRECISION NOT NULL,
    window_minutes INT NOT NULL,
    min_requests INT NOT NULL,
    enabled SMALLINT NOT NULL,
    created_by VARCHAR(128),
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE csap_team_metric_alert (
    rule_id BIGINT NOT NULL,
    env_key VARCHAR(32) NOT NULL,
    service VARCHAR(128) NOT NULL,
    endpoint_hash VARCHAR(64) NOT NULL,
    method VARCHAR(16) NOT NULL,
    path VARCHAR(256) NOT NULL,
    value_now DOUBLE PRECISION NOT NULL,
    since_at BIGINT NOT NULL,
    PRIMARY KEY (rule_id, env_key, service, endpoint_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
