package ai.csap.apidoc.team.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import ai.csap.apidoc.team.common.ApiException;
import ai.csap.apidoc.team.config.TeamProperties;
import ai.csap.apidoc.team.db.Db;
import ai.csap.apidoc.team.sso.OidcStates;

class OidcStatesTest {

    private static final String BROWSER = "b".repeat(43);
    private static final String VERIFIER = "v".repeat(43);

    private Db db;
    private JdbcTemplate jdbc;
    private OidcStates states;

    @BeforeEach
    void database() {
        DriverManagerDataSource ds = new DriverManagerDataSource("jdbc:h2:mem:states_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("META-INF/csap-team/schema/h2.sql")).execute(ds);
        db = new Db(ds, new DataSourceTransactionManager(ds), new TeamProperties());
        jdbc = db.jdbc();
        states = new OidcStates(db);
    }

    private static OidcStates.Pending pending(String returnTo, long ttlMs) {
        return new OidcStates.Pending("main", BROWSER, "nonce-1", VERIFIER, returnTo, System.currentTimeMillis() + ttlMs);
    }

    private long rows() {
        return db.count("SELECT COUNT(*) FROM csap_team_oidc_state");
    }

    @Test
    void takeWorksOnceAndSurvivesARestart() {
        String state = states.random();
        // 非 ASCII 的 returnTo 百分号编码后远超 1000 字符
        String returnTo = "/docs/" + "%E4%B8%AD".repeat(900);
        states.put(state, pending(returnTo, 60_000));

        OidcStates.Pending p = new OidcStates(db).take(state, "main", BROWSER);
        assertNotNull(p);
        assertEquals("nonce-1", p.nonce());
        assertEquals(VERIFIER, p.verifier());
        assertEquals(returnTo, p.returnTo());
        assertEquals(0, rows());
        assertNull(states.take(state, "main", BROWSER), "只能用一次");
    }

    @Test
    void otherBrowserOrProviderDoesNotConsumeTheState() {
        String state = states.random();
        states.put(state, pending("/", 60_000));
        assertNull(states.take(state, "main", "x".repeat(43)));
        assertNull(states.take(state, "other", BROWSER));
        assertNull(states.take(state, "main", null));
        assertNull(states.take(null, "main", BROWSER));
        assertNull(states.take(states.random(), "main", BROWSER));
        assertNotNull(states.take(state, "main", BROWSER));
    }

    @Test
    void nothingSensitiveIsStoredOrPrintedInPlainText() {
        String state = states.random();
        OidcStates.Pending p = pending("/", 60_000);
        states.put(state, p);
        String stored = jdbc.queryForList("SELECT * FROM csap_team_oidc_state").toString();
        for (String secret : List.of(state, VERIFIER, BROWSER)) {
            assertFalse(stored.contains(secret), stored);
        }
        assertFalse(p.toString().contains(VERIFIER) || p.toString().contains(BROWSER), p.toString());
    }

    @Test
    void tamperedCiphertextIsRejected() {
        for (String bad : new String[] {"A".repeat(96), "AAAA", "不是 base64"}) {
            String state = states.random();
            states.put(state, pending("/", 60_000));
            jdbc.update("UPDATE csap_team_oidc_state SET verifier_enc = ?", bad);
            assertNull(states.take(state, "main", BROWSER), bad);
            assertEquals(0, rows());
        }
    }

    @Test
    void expiredStatesAreRejectedAndPurged() {
        String expired = states.random();
        states.put(expired, pending("/", -1));
        assertNull(states.take(expired, "main", BROWSER));
        assertEquals(0, rows());

        states.put(states.random(), pending("/", -1));
        String live = states.random();
        states.put(live, pending("/", 60_000));
        states.purgeExpired();
        assertEquals(1, rows());
        assertNotNull(states.take(live, "main", BROWSER));
    }

    @Test
    void concurrentCallbacksGetTheStateOnlyOnce() {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            for (int round = 0; round < 20; round++) {
                String state = states.random();
                states.put(state, pending("/", 60_000));
                CountDownLatch go = new CountDownLatch(1);
                List<CompletableFuture<OidcStates.Pending>> calls = IntStream.range(0, 8)
                        .mapToObj(i -> CompletableFuture.supplyAsync(() -> {
                            try {
                                go.await();
                            } catch (InterruptedException e) {
                                throw new IllegalStateException(e);
                            }
                            return states.take(state, "main", BROWSER);
                        }, pool)).toList();
                go.countDown();
                assertEquals(1, calls.stream().map(CompletableFuture::join).filter(x -> x != null).count());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void pendingLoginsAreCappedButExpiredOnesMakeRoom() {
        String sql = "INSERT INTO csap_team_oidc_state (state_hash, provider, browser_hash, nonce, verifier_enc, expires_at)"
                + " SELECT CAST(X AS VARCHAR), 'main', 'b', 'n', 'v', ? FROM SYSTEM_RANGE(1, 10000)";
        jdbc.update(sql, System.currentTimeMillis() + 60_000);
        assertThrows(ApiException.class, () -> states.put(states.random(), pending("/", 60_000)));

        jdbc.update("UPDATE csap_team_oidc_state SET expires_at = 0 WHERE state_hash = '1'");
        states.put(states.random(), pending("/", 60_000));
        assertEquals(10_000, rows());
    }
}
