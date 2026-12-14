-- CSAP Apidoc 团队版 建表脚本 / schema for the team edition (mysql)
-- 团队版自己的表(schema 版本 3,含 1.1、1.6 的全部内容);开源数据库模式的三张表(rule / history / meta)由开源建表脚本创建。
-- 旧库依次执行 upgrade/2/{dialect}.sql(1 -> 2)、upgrade/3/{dialect}.sql(2 -> 3),分别由 upgrade-2-template.sql、upgrade-3-template.sql 生成。
-- 由 server/generate-schema.sh 从 server/schema-template.sql 生成,不要手工修改。
-- 未在真实库验证的方言:dm、kingbase(按开源版同样的类型约定编写)。

CREATE TABLE csap_team_setting (
    name VARCHAR(128) NOT NULL PRIMARY KEY,
    setting_value LONGTEXT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE csap_team_user (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    username VARCHAR(64) NOT NULL,
    display_name VARCHAR(128) NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    status VARCHAR(16) NOT NULL,
    org_role VARCHAR(16) NOT NULL,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE UNIQUE INDEX csap_team_user_name ON csap_team_user (username);

CREATE TABLE csap_team_project (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(128) NOT NULL,
    description VARCHAR(1000),
    require_approval SMALLINT NOT NULL,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE UNIQUE INDEX csap_team_project_name ON csap_team_project (name);

CREATE TABLE csap_team_project_service (
    service VARCHAR(128) NOT NULL PRIMARY KEY,
    project_id BIGINT,
    base_url VARCHAR(512),
    doc_path VARCHAR(256) NOT NULL,
    language VARCHAR(32),
    framework_version VARCHAR(64),
    source VARCHAR(16) NOT NULL,
    last_seen_at BIGINT,
    created_at BIGINT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE INDEX csap_team_project_service_pid ON csap_team_project_service (project_id);

CREATE TABLE csap_team_service_instance (
    service VARCHAR(128) NOT NULL,
    instance_id VARCHAR(128) NOT NULL,
    base_url VARCHAR(512) NOT NULL,
    last_seen_at BIGINT NOT NULL,
    PRIMARY KEY (service, instance_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE csap_team_member (
    project_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    role VARCHAR(16) NOT NULL,
    created_at BIGINT NOT NULL,
    PRIMARY KEY (project_id, user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE csap_team_token (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(128) NOT NULL,
    token_hash VARCHAR(64) NOT NULL,
    prefix VARCHAR(16) NOT NULL,
    scope VARCHAR(16) NOT NULL,
    project_id BIGINT,
    created_by BIGINT NOT NULL,
    created_at BIGINT NOT NULL,
    last_used_at BIGINT,
    revoked SMALLINT NOT NULL,
    env_key VARCHAR(32)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE UNIQUE INDEX csap_team_token_hash ON csap_team_token (token_hash);

CREATE TABLE csap_team_change (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    project_id BIGINT NOT NULL,
    title VARCHAR(256) NOT NULL,
    reason LONGTEXT,
    author_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    submitted_at BIGINT,
    decided_by BIGINT,
    decided_at BIGINT,
    decision_note VARCHAR(1000),
    published_at BIGINT,
    kind VARCHAR(16) NOT NULL,
    env_key VARCHAR(32),
    source_env VARCHAR(32)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE INDEX csap_team_change_project ON csap_team_change (project_id, id);
CREATE INDEX csap_team_change_env ON csap_team_change (env_key, status);

CREATE TABLE csap_team_change_item (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    change_id BIGINT NOT NULL,
    service VARCHAR(128) NOT NULL,
    rule_key VARCHAR(512) NOT NULL,
    base_version BIGINT NOT NULL,
    before_rules LONGTEXT,
    after_rules LONGTEXT,
    published_version BIGINT,
    published_history_id BIGINT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE INDEX csap_team_change_item_change ON csap_team_change_item (change_id);
CREATE INDEX csap_team_change_item_hist ON csap_team_change_item (published_history_id);

CREATE TABLE csap_team_audit (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    at BIGINT NOT NULL,
    actor_type VARCHAR(16) NOT NULL,
    actor_id BIGINT,
    actor_name VARCHAR(128),
    source VARCHAR(16) NOT NULL,
    ip VARCHAR(64),
    action VARCHAR(64) NOT NULL,
    project_id BIGINT,
    env_key VARCHAR(32),
    service VARCHAR(128),
    rule_key VARCHAR(512),
    change_id BIGINT,
    before_value LONGTEXT,
    after_value LONGTEXT,
    diff LONGTEXT,
    reason VARCHAR(1000),
    oss_history_id BIGINT,
    prev_hash VARCHAR(64),
    hash VARCHAR(64)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE INDEX csap_team_audit_at ON csap_team_audit (at);
CREATE INDEX csap_team_audit_service ON csap_team_audit (service, at);
CREATE INDEX csap_team_audit_project ON csap_team_audit (project_id, at);

CREATE TABLE csap_team_webhook (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    project_id BIGINT,
    name VARCHAR(128) NOT NULL,
    kind VARCHAR(16) NOT NULL,
    url VARCHAR(1000) NOT NULL,
    secret VARCHAR(256),
    events VARCHAR(512) NOT NULL,
    enabled SMALLINT NOT NULL,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    env_keys VARCHAR(512)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE csap_team_webhook_delivery (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    webhook_id BIGINT NOT NULL,
    event VARCHAR(64) NOT NULL,
    at BIGINT NOT NULL,
    attempt INT NOT NULL,
    status VARCHAR(16) NOT NULL,
    http_status INT,
    error VARCHAR(1000)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE INDEX csap_team_webhook_delivery_wh ON csap_team_webhook_delivery (webhook_id, id);

CREATE TABLE csap_team_cursor (
    name VARCHAR(128) NOT NULL PRIMARY KEY,
    cursor_value VARCHAR(512) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE csap_team_service_env (
    service VARCHAR(128) NOT NULL,
    env_key VARCHAR(32) NOT NULL,
    base_url VARCHAR(512),
    doc_path VARCHAR(256) NOT NULL,
    source VARCHAR(16) NOT NULL,
    last_seen_at BIGINT,
    created_at BIGINT NOT NULL,
    PRIMARY KEY (service, env_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE csap_team_env_instance (
    env_key VARCHAR(32) NOT NULL,
    service VARCHAR(128) NOT NULL,
    instance_id VARCHAR(128) NOT NULL,
    base_url VARCHAR(512) NOT NULL,
    last_seen_at BIGINT NOT NULL,
    PRIMARY KEY (env_key, service, instance_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE csap_team_comment (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    change_id BIGINT NOT NULL,
    item_id BIGINT,
    author_id BIGINT NOT NULL,
    body LONGTEXT,
    deleted SMALLINT NOT NULL,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE INDEX csap_team_comment_change ON csap_team_comment (change_id, id);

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

CREATE TABLE csap_team_service_role (
    service VARCHAR(128) NOT NULL,
    user_id BIGINT NOT NULL,
    role VARCHAR(16) NOT NULL,
    updated_by VARCHAR(128),
    updated_at BIGINT NOT NULL,
    PRIMARY KEY (service, user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE csap_team_api_acl (
    service VARCHAR(128) NOT NULL,
    api_key VARCHAR(512) NOT NULL,
    min_role VARCHAR(16),
    rules_locked SMALLINT NOT NULL,
    methods VARCHAR(255),
    paths LONGTEXT,
    updated_by VARCHAR(128),
    updated_at BIGINT NOT NULL,
    PRIMARY KEY (service, api_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE csap_team_oidc_identity (
    provider VARCHAR(32) NOT NULL,
    subject VARCHAR(255) NOT NULL,
    user_id BIGINT NOT NULL,
    created_at BIGINT NOT NULL,
    last_login_at BIGINT NOT NULL,
    PRIMARY KEY (provider, subject)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE csap_team_oidc_grant (
    user_id BIGINT NOT NULL,
    provider VARCHAR(32) NOT NULL,
    project_id BIGINT NOT NULL,
    role VARCHAR(16) NOT NULL,
    PRIMARY KEY (user_id, provider, project_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE csap_team_oidc_state (
    state_hash VARCHAR(64) NOT NULL PRIMARY KEY,
    provider VARCHAR(32) NOT NULL,
    browser_hash VARCHAR(64) NOT NULL,
    nonce VARCHAR(64) NOT NULL,
    verifier_enc VARCHAR(255) NOT NULL,
    return_to LONGTEXT,
    expires_at BIGINT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE INDEX csap_team_oidc_state_exp ON csap_team_oidc_state (expires_at);
