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
