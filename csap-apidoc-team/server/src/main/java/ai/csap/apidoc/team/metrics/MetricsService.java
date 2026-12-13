package ai.csap.apidoc.team.metrics;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ai.csap.apidoc.team.perm.ApiAcl;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;

import ai.csap.apidoc.team.auth.TokenPrincipal;
import ai.csap.apidoc.team.common.ApiException;
import ai.csap.apidoc.team.config.TeamProperties;
import ai.csap.apidoc.team.db.Db;
import ai.csap.apidoc.team.db.Settings;
import ai.csap.apidoc.team.service.ServiceService;
import com.fasterxml.jackson.databind.JsonNode;

/** 接口监控数据:接收上报、降采样、清理、查询(契约 team-1.6 第 4 节)。 */
@Service
public class MetricsService {

    private static final Logger log = LoggerFactory.getLogger(MetricsService.class);

    static final long MINUTE = 60_000L;
    static final long HOUR = 3_600_000L;
    static final long DAY = 86_400_000L;
    /** 只收这么久以内的窗口;超过这个时间的整点小时不会再变,可以汇总。 */
    public static final long ACCEPT_PAST = 2 * HOUR;
    static final long ACCEPT_FUTURE = 5 * MINUTE;
    static final String ROLLUP_UNTIL = "metrics.rollup.until";

    static final int MAX_WINDOWS = 10;
    static final int MAX_ENDPOINTS = 2000;
    private static final int TOP_ENDPOINTS = 500;
    private static final long MAX_COUNT = 1_000_000_000_000L;
    private static final Pattern BOOT_ID = Pattern.compile("[a-z0-9]{8,32}");

    private static final String VALUES = "req_count, s4xx, s5xx, sum_us, max_us, hist";

    private final Db db;
    private final Settings settings;
    private final TeamProperties props;
    private final ServiceService services;

    public MetricsService(Db db, Settings settings, TeamProperties props, ServiceService services) {
        this.db = db;
        this.settings = settings;
        this.props = props;
        this.services = services;
    }

    // ---- 接收上报 ----

    public Map<String, Object> ingest(TokenPrincipal token, JsonNode body, long now) {
        String service = ServiceService.checkName(body.path("service").asText(null));
        String instanceId = body.path("instanceId").asText("");
        if (instanceId.isBlank() || instanceId.length() > 128) {
            throw ApiException.validation("instanceId 不能为空且不超过 128 字");
        }
        String bootId = body.path("bootId").asText("");
        if (!BOOT_ID.matcher(bootId).matches()) {
            throw ApiException.validation("bootId 只能是 8–32 位小写字母和数字");
        }
        JsonNode windows = body.path("windows");
        if (!windows.isArray() || windows.size() > MAX_WINDOWS) {
            throw ApiException.validation("windows 必须是数组,最多 " + MAX_WINDOWS + " 个");
        }
        int total = 0;
        for (JsonNode w : windows) {
            total += w.path("endpoints").size();
        }
        if (total > MAX_ENDPOINTS) {
            throw ApiException.validation("一次最多 " + MAX_ENDPOINTS + " 条接口记录");
        }
        ServiceService.Row row = services.get(service);
        if (row == null) {
            throw ApiException.conflict("服务还没注册,稍后重发");
        }
        if (token.projectId() != null && row.projectId() != null && !row.projectId().equals(token.projectId())) {
            throw ApiException.forbidden("令牌绑定的项目与该服务所属项目不一致");
        }
        String env = services.tokenEnv(token).key();
        String instanceKey = instanceId + "#" + bootId;
        int accepted = 0;
        int rejected = 0;
        for (JsonNode w : windows) {
            long minute = w.path("minute").asLong(-1);
            boolean inRange = minute > 0 && minute % MINUTE == 0 && minute >= now - ACCEPT_PAST && minute <= now + ACCEPT_FUTURE;
            for (JsonNode e : w.path("endpoints")) {
                if (inRange && save(env, service, instanceKey, minute, e)) {
                    accepted++;
                } else {
                    rejected++;
                }
            }
        }
        long dropped = body.path("dropped").asLong(0);
        if (dropped > 0) {
            log.warn("服务 {} 实例 {} 监控缓冲溢出,丢弃了 {} 个请求的统计", service, instanceId, dropped);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("accepted", accepted);
        m.put("rejected", rejected);
        return m;
    }

    private boolean save(String env, String service, String instanceKey, long minute, JsonNode e) {
        String method = e.path("method").asText("");
        String path = e.path("path").asText("");
        long count = e.path("count").asLong(0);
        long s4 = e.path("s4xx").asLong(0);
        long s5 = e.path("s5xx").asLong(0);
        long sum = e.path("sumMicros").asLong(-1);
        long max = e.path("maxMicros").asLong(-1);
        if (method.isBlank() || method.length() > 16 || path.isBlank() || path.length() > 256 || count <= 0 || count > MAX_COUNT
                || s4 < 0 || s5 < 0 || s4 + s5 > count || sum < 0 || max < 0) {
            return false;
        }
        long[] hist = new long[Hist.BUCKETS];
        long inHist = 0;
        for (JsonNode pair : e.path("hist")) {
            int idx = pair.path(0).asInt(-1);
            long n = pair.path(1).asLong(0);
            if (idx < 0 || idx >= Hist.BUCKETS || n <= 0 || n > count) {
                return false;
            }
            hist[idx] += n;
            inHist += n;
        }
        if (inHist != count) {
            return false;
        }
        String encoded = Hist.encode(hist);
        String hash = endpointHash(method, path);
        // 覆盖而不是累加:同一窗口重发不会重复计数。不放进事务(PostgreSQL 唯一键冲突会让事务中止)
        String update = "UPDATE csap_team_metric_minute SET req_count = ?, s4xx = ?, s5xx = ?, sum_us = ?, max_us = ?, hist = ?"
                + " WHERE env_key = ? AND service = ? AND instance_key = ? AND minute_at = ? AND endpoint_hash = ?";
        Object[] args = {count, s4, s5, sum, max, encoded, env, service, instanceKey, minute, hash};
        if (db.update(update, args) == 0) {
            try {
                db.update("INSERT INTO csap_team_metric_minute (env_key, service, instance_key, minute_at, endpoint_hash, method,"
                        + " path, " + VALUES + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        env, service, instanceKey, minute, hash, method, path, count, s4, s5, sum, max, encoded);
            } catch (DuplicateKeyException ex) {
                db.update(update, args);
            }
        }
        return true;
    }

    static String endpointHash(String method, String path) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(d.digest((method + " " + path).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- 降采样与清理 ----

    /** 小时数据已汇总到的时刻(不含);还没汇总过返回 0。 */
    long rolledUpUntil() {
        String v = settings.get(ROLLUP_UNTIL);
        return v == null ? 0 : Long.parseLong(v);
    }

    /** 把不会再变的整点小时从分钟表汇总进小时表,再按保留期删除。 */
    public synchronized void rollupAndPurge(long now) {
        long end = Math.floorDiv(now - ACCEPT_PAST, HOUR) * HOUR;
        long from = rolledUpUntil();
        while (from < end) {
            // 直接跳到下一个有数据的小时
            Long next = db.one("SELECT MIN(minute_at) FROM csap_team_metric_minute WHERE minute_at >= ? AND minute_at < ?", (rs, i) -> {
                long v = rs.getLong(1);
                return rs.wasNull() ? null : v;
            }, from, end);
            if (next == null) {
                break;
            }
            long hour = Math.floorDiv(next, HOUR) * HOUR;
            rollupHour(hour);
            from = hour + HOUR;
            settings.set(ROLLUP_UNTIL, String.valueOf(from));
        }
        if (end > rolledUpUntil()) {
            settings.set(ROLLUP_UNTIL, String.valueOf(end));
        }
        long minuteCutoff = Math.min(now - minuteRetention(), rolledUpUntil());
        db.update("DELETE FROM csap_team_metric_minute WHERE minute_at < ?", minuteCutoff);
        db.update("DELETE FROM csap_team_metric_hour WHERE hour_at < ?", now - hourRetention());
    }

    long minuteRetention() {
        return Math.max(1, props.getMetrics().getMinuteRetentionDays()) * DAY;
    }

    long hourRetention() {
        return Math.max(1, props.getMetrics().getHourRetentionDays()) * DAY;
    }

    private record Key(String env, String service) {
    }

    private void rollupHour(long hour) {
        List<Key> keys = db.query("SELECT DISTINCT env_key, service FROM csap_team_metric_minute WHERE minute_at >= ? AND minute_at < ?",
                (rs, i) -> new Key(rs.getString(1), rs.getString(2)), hour, hour + HOUR);
        for (Key k : keys) {
            Map<String, Agg> aggs = new LinkedHashMap<>();
            Map<String, String[]> names = new LinkedHashMap<>();
            db.jdbc().query("SELECT endpoint_hash, method, path, " + VALUES + " FROM csap_team_metric_minute"
                    + " WHERE service = ? AND env_key = ? AND minute_at >= ? AND minute_at < ?", (RowCallbackHandler) rs -> {
                        String hash = rs.getString("endpoint_hash");
                        names.putIfAbsent(hash, new String[] {rs.getString("method"), rs.getString("path")});
                        aggs.computeIfAbsent(hash, h -> new Agg()).add(rs);
                    }, k.service(), k.env(), hour, hour + HOUR);
            db.inTx(() -> {
                db.update("DELETE FROM csap_team_metric_hour WHERE service = ? AND env_key = ? AND hour_at = ?", k.service(), k.env(), hour);
                aggs.forEach((hash, a) -> db.update("INSERT INTO csap_team_metric_hour (env_key, service, hour_at, endpoint_hash,"
                        + " method, path, " + VALUES + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        k.env(), k.service(), hour, hash, names.get(hash)[0], names.get(hash)[1], a.count, a.s4xx, a.s5xx, a.sumUs,
                        a.maxUs, Hist.encode(a.hist)));
            });
        }
    }

    public void deleteService(String service) {
        db.update("DELETE FROM csap_team_metric_minute WHERE service = ?", service);
        db.update("DELETE FROM csap_team_metric_hour WHERE service = ?", service);
        db.update("DELETE FROM csap_team_metric_alert WHERE service = ?", service);
    }

    public void deleteEnv(String env, String service) {
        db.update("DELETE FROM csap_team_metric_minute WHERE service = ? AND env_key = ?", service, env);
        db.update("DELETE FROM csap_team_metric_hour WHERE service = ? AND env_key = ?", service, env);
        db.update("DELETE FROM csap_team_metric_alert WHERE service = ? AND env_key = ?", service, env);
    }

    // ---- 查询 ----

    /**
     * 查询条件;services 是调用者可见且符合筛选的服务,env / method / path 为 null 表示不限;
     * hidden 是调用者看不到的敏感接口(服务名 -> 设置),这些接口不进任何统计。
     */
    public record Query(List<String> services, String env, String method, String path, long from, long to,
                        Map<String, List<ApiAcl>> hidden) {
    }

    private record Endpoint(String service, String hash) {
    }

    static long step(long range) {
        if (range <= 2 * HOUR) {
            return MINUTE;
        }
        if (range <= 12 * HOUR) {
            return 5 * MINUTE;
        }
        if (range <= DAY) {
            return 15 * MINUTE;
        }
        if (range <= 7 * DAY) {
            return HOUR;
        }
        return range <= 31 * DAY ? 6 * HOUR : DAY;
    }

    public Map<String, Object> query(Query q, long now) {
        long rolled = rolledUpUntil();
        boolean minutesOnly = q.to() - q.from() <= DAY && q.from() >= now - minuteRetention();
        long step = minutesOnly ? step(q.to() - q.from()) : Math.max(HOUR, step(q.to() - q.from()));
        Agg total = new Agg();
        Map<Long, Agg> series = new TreeMap<>();
        Map<Endpoint, Agg> endpoints = new LinkedHashMap<>();
        Map<Endpoint, String[]> names = new LinkedHashMap<>();
        RowCallbackHandler row = rs -> {
            if (SensitiveEndpoints.matches(q.hidden().getOrDefault(rs.getString("service"), List.of()), rs.getString("method"),
                    rs.getString("path"))) {
                return;
            }
            total.add(rs);
            series.computeIfAbsent(Math.floorDiv(rs.getLong("ts"), step) * step, k -> new Agg()).add(rs);
            Endpoint e = new Endpoint(rs.getString("service"), rs.getString("endpoint_hash"));
            names.putIfAbsent(e, new String[] {rs.getString("method"), rs.getString("path")});
            endpoints.computeIfAbsent(e, k -> new Agg()).add(rs);
        };
        if (minutesOnly) {
            scan(q, "csap_team_metric_minute", "minute_at", q.from(), q.to(), row);
        } else {
            scan(q, "csap_team_metric_hour", "hour_at", Math.floorDiv(q.from(), HOUR) * HOUR, Math.min(q.to(), rolled), row);
            scan(q, "csap_team_metric_minute", "minute_at", Math.max(q.from(), rolled), q.to(), row);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", q.from());
        out.put("to", q.to());
        out.put("stepMillis", step);
        out.put("total", total.toMap());
        List<Map<String, Object>> points = new ArrayList<>();
        series.forEach((at, a) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("at", at);
            m.putAll(a.toMap());
            points.add(m);
        });
        out.put("series", points);
        List<Map.Entry<Endpoint, Agg>> sorted = new ArrayList<>(endpoints.entrySet());
        sorted.sort(Comparator.<Map.Entry<Endpoint, Agg>>comparingLong(e -> e.getValue().count).reversed());
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map.Entry<Endpoint, Agg> e : sorted.subList(0, Math.min(sorted.size(), TOP_ENDPOINTS))) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("service", e.getKey().service());
            m.put("method", names.get(e.getKey())[0]);
            m.put("path", names.get(e.getKey())[1]);
            m.putAll(e.getValue().toMap());
            list.add(m);
        }
        out.put("endpoints", list);
        return out;
    }

    /** 扫描一张监控表的一段时间;结果集里时间列统一叫 ts。 */
    void scan(Query q, String table, String timeColumn, long from, long to, RowCallbackHandler row) {
        if (from >= to) {
            return;
        }
        for (int i = 0; i < q.services().size(); i += 500) {
            List<String> chunk = q.services().subList(i, Math.min(i + 500, q.services().size()));
            StringBuilder sql = new StringBuilder("SELECT env_key, service, endpoint_hash, method, path, " + timeColumn + " AS ts, ")
                    .append(VALUES).append(" FROM ").append(table).append(" WHERE ").append(timeColumn).append(" >= ? AND ")
                    .append(timeColumn).append(" < ? AND service IN (")
                    .append(String.join(",", Collections.nCopies(chunk.size(), "?"))).append(')');
            List<Object> args = new ArrayList<>();
            args.add(from);
            args.add(to);
            args.addAll(chunk);
            if (q.env() != null) {
                sql.append(" AND env_key = ?");
                args.add(q.env());
            }
            if (q.method() != null && q.path() != null) {
                sql.append(" AND endpoint_hash = ?");
                args.add(endpointHash(q.method(), q.path()));
            }
            db.jdbc().query(sql.toString(), row, args.toArray());
        }
    }
}
