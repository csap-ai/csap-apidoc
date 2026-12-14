package ai.csap.apidoc.team.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import ai.csap.apidoc.team.TeamApplication;

/** H2:1.0 的建表脚本 + 样例数据启动 1.1 升级成功;create-tables=false 时的行为。 */
class H2UpgradeIT extends UpgradeTests {

    static final String URL = "jdbc:h2:mem:upgrade_h2;DB_CLOSE_DELAY=-1";

    static {
        try {
            prepare10(URL, "sa", "", "h2");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> URL);
        r.add("spring.datasource.username", () -> "sa");
        r.add("spring.datasource.password", () -> "");
    }

    /** 1.1(schema 版本 2)的库升到 3:create-tables=false 时提示脚本,true 时自动建表。 */
    @Test
    void version2DatabaseIsUpgradedToVersion3() throws Exception {
        String url = "jdbc:h2:mem:upgrade_h2_v2;DB_CLOSE_DELAY=-1";
        prepare10(url, "sa", "", "h2");
        JdbcTemplate j = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));
        for (String sql : statements("META-INF/csap-team/schema/upgrade/2/h2.sql")) {
            j.execute(sql);
        }
        j.update("UPDATE csap_team_setting SET setting_value = '2' WHERE name = 'schema.version'");
        String[] args = {"--spring.datasource.url=" + url, "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--server.port=0", "--spring.main.banner-mode=off", "--csap.team.database.create-tables=false"};
        Throwable e = assertThrows(Throwable.class, () -> new SpringApplicationBuilder(TeamApplication.class).web(WebApplicationType.NONE).run(args));
        while (e.getCause() != null) {
            e = e.getCause();
        }
        assertTrue(e.getMessage().contains("upgrade/3/h2.sql"), e.getMessage());
        args[args.length - 1] = "--csap.team.database.create-tables=true";
        try (var ctx = new SpringApplicationBuilder(TeamApplication.class).web(WebApplicationType.NONE).run(args)) {
            assertEquals("3", j.queryForObject("SELECT setting_value FROM csap_team_setting WHERE name = 'schema.version'", String.class));
            assertEquals(0, j.queryForObject("SELECT COUNT(*) FROM csap_team_doc_snapshot", Integer.class));
            assertEquals(0, j.queryForObject("SELECT COUNT(*) FROM csap_team_oidc_state", Integer.class));
        }

        // 版本已是 3 但缺 SSO 状态表(1.6 开发期间建的库):启动时补建
        j.execute("DROP TABLE csap_team_oidc_state");
        try (var ctx = new SpringApplicationBuilder(TeamApplication.class).web(WebApplicationType.NONE).run(args)) {
            assertEquals(0, j.queryForObject("SELECT COUNT(*) FROM csap_team_oidc_state", Integer.class));
        }
    }

    @Test
    void createTablesFalseRefusesToUpgradeAndTellsToRunTheScriptByHand() throws Exception {
        String url = "jdbc:h2:mem:upgrade_h2_manual;DB_CLOSE_DELAY=-1";
        prepare10(url, "sa", "", "h2");
        String[] args = {"--spring.datasource.url=" + url, "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--csap.team.database.create-tables=false", "--server.port=0", "--spring.main.banner-mode=off"};
        Throwable e = assertThrows(Throwable.class, () -> new SpringApplicationBuilder(TeamApplication.class).web(WebApplicationType.NONE).run(args));
        Throwable root = e;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        assertTrue(root.getMessage().contains("upgrade/2/h2.sql"), root.getMessage());
        JdbcTemplate j = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));
        assertEquals("1", j.queryForObject("SELECT setting_value FROM csap_team_setting WHERE name = 'schema.version'", String.class), "没有升级");

        // 手工执行升级脚本后再启动(create-tables=false):Java 部分的数据迁移在启动时自动完成
        for (String version : new String[] {"2", "3"}) {
            for (String sql : statements("META-INF/csap-team/schema/upgrade/" + version + "/h2.sql")) {
                j.execute(sql);
            }
        }
        try (var ctx = new SpringApplicationBuilder(TeamApplication.class).web(WebApplicationType.NONE).run(args)) {
            assertEquals("3", j.queryForObject("SELECT setting_value FROM csap_team_setting WHERE name = 'schema.version'", String.class));
            assertEquals(3, j.queryForObject("SELECT COUNT(*) FROM csap_team_service_env", Integer.class));
            assertEquals(0, j.queryForObject("SELECT COUNT(*) FROM csap_team_audit WHERE hash IS NULL", Integer.class));
            assertEquals(1, j.queryForObject("SELECT COUNT(*) FROM csap_team_audit WHERE action = 'audit.chain.sealed'", Integer.class));
            assertEquals(2, j.queryForObject("SELECT COUNT(*) FROM csap_team_change WHERE env_key = 'default'", Integer.class));
        }
    }
}
