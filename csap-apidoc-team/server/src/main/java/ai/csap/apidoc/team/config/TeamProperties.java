package ai.csap.apidoc.team.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 团队版配置,前缀 {@code csap.team}。
 */
@ConfigurationProperties(prefix = "csap.team")
public class TeamProperties {

    /** 控制台外部访问地址,用于通知里的链接 */
    private String publicUrl = "";
    /** 开源表前缀,必须与服务一致;只允许字母、数字、下划线 */
    private String ruleTablePrefix = "csap_apidoc_";
    /** 信任其 X-Forwarded-For 的代理 IP / CIDR */
    private List<String> trustedProxies = new ArrayList<>();
    /** 注册接口返回的心跳周期(秒) */
    private int heartbeatSeconds = 30;
    /** 会话滑动过期(小时) */
    private int sessionHours = 12;
    private final Auth auth = new Auth();
    private final Database database = new Database();
    private final Docs docs = new Docs();
    private final Sync sync = new Sync();
    private final Audit audit = new Audit();
    private final Webhook webhook = new Webhook();
    private final Presence presence = new Presence();
    private final Releases releases = new Releases();
    private final Metrics metrics = new Metrics();
    /** 环境定义;空 = 只有一个环境 default(1.0 行为) */
    private List<Environment> environments = new ArrayList<>();

    /** 登录方式(契约 team-1.6 §3) */
    public static class Auth {
        /** false = 关闭本地密码登录,只留应急管理员 */
        private boolean localLogin = true;
        /** 关闭本地登录后仍可用密码登录的管理员;空 = 任何管理员 */
        private List<String> emergencyAdmins = new ArrayList<>();
        private final Oidc oidc = new Oidc();

        public boolean isLocalLogin() { return localLogin; }
        public void setLocalLogin(boolean localLogin) { this.localLogin = localLogin; }
        public List<String> getEmergencyAdmins() { return emergencyAdmins; }
        public void setEmergencyAdmins(List<String> emergencyAdmins) { this.emergencyAdmins = emergencyAdmins == null ? new ArrayList<>() : emergencyAdmins; }
        public Oidc getOidc() { return oidc; }
    }

    public static class Oidc {
        /** SSO 会话最长时间(小时),到点必须重新走提供方 */
        private int maxSessionHours = 12;
        private List<Provider> providers = new ArrayList<>();

        public int getMaxSessionHours() { return maxSessionHours; }
        public void setMaxSessionHours(int maxSessionHours) { this.maxSessionHours = maxSessionHours; }
        public List<Provider> getProviders() { return providers; }
        public void setProviders(List<Provider> providers) { this.providers = providers == null ? new ArrayList<>() : providers; }
    }

    /** 一个 OIDC 提供方。client-secret 只在内存里。 */
    public static class Provider {
        private String id;
        private String name;
        private String issuer;
        private String clientId;
        private String clientSecret;
        private List<String> scopes = new ArrayList<>(List.of("openid", "profile", "email"));
        private String usernameClaim = "preferred_username";
        private String displayNameClaim = "name";
        private String groupsClaim = "groups";
        private boolean autoCreate = true;
        private boolean linkByUsername;
        private List<String> allowedGroups = new ArrayList<>();
        private List<String> adminGroups = new ArrayList<>();
        private List<Mapping> mappings = new ArrayList<>();

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getIssuer() { return issuer; }
        public void setIssuer(String issuer) { this.issuer = issuer; }
        public String getClientId() { return clientId; }
        public void setClientId(String clientId) { this.clientId = clientId; }
        public String getClientSecret() { return clientSecret; }
        public void setClientSecret(String clientSecret) { this.clientSecret = clientSecret; }
        public List<String> getScopes() { return scopes; }
        public void setScopes(List<String> scopes) { this.scopes = scopes; }
        public String getUsernameClaim() { return usernameClaim; }
        public void setUsernameClaim(String usernameClaim) { this.usernameClaim = usernameClaim; }
        public String getDisplayNameClaim() { return displayNameClaim; }
        public void setDisplayNameClaim(String displayNameClaim) { this.displayNameClaim = displayNameClaim; }
        public String getGroupsClaim() { return groupsClaim; }
        public void setGroupsClaim(String groupsClaim) { this.groupsClaim = groupsClaim; }
        public boolean isAutoCreate() { return autoCreate; }
        public void setAutoCreate(boolean autoCreate) { this.autoCreate = autoCreate; }
        public boolean isLinkByUsername() { return linkByUsername; }
        public void setLinkByUsername(boolean linkByUsername) { this.linkByUsername = linkByUsername; }
        public List<String> getAllowedGroups() { return allowedGroups; }
        public void setAllowedGroups(List<String> allowedGroups) { this.allowedGroups = allowedGroups; }
        public List<String> getAdminGroups() { return adminGroups; }
        public void setAdminGroups(List<String> adminGroups) { this.adminGroups = adminGroups; }
        public List<Mapping> getMappings() { return mappings; }
        public void setMappings(List<Mapping> mappings) { this.mappings = mappings; }
    }

    /** 组 → 项目角色 */
    public static class Mapping {
        private String group;
        private String project;
        private String role;

        public String getGroup() { return group; }
        public void setGroup(String group) { this.group = group; }
        public String getProject() { return project; }
        public void setProject(String project) { this.project = project; }
        public String getRole() { return role; }
        public void setRole(String role) { this.role = role; }
    }

    public static class Database {
        /** 启动时缺表就建表 */
        private boolean createTables = true;
        /** 方言;为空时按 JDBC URL 识别 */
        private String dialect = "";

        public boolean isCreateTables() { return createTables; }
        public void setCreateTables(boolean createTables) { this.createTables = createTables; }
        public String getDialect() { return dialect; }
        public void setDialect(String dialect) { this.dialect = dialect; }
    }

    public static class Docs {
        private int refreshSeconds = 60;
        private Map<String, String> headers = new LinkedHashMap<>();
        private int timeoutSeconds = 5;

        public int getRefreshSeconds() { return refreshSeconds; }
        public void setRefreshSeconds(int refreshSeconds) { this.refreshSeconds = refreshSeconds; }
        public Map<String, String> getHeaders() { return headers; }
        public void setHeaders(Map<String, String> headers) { this.headers = headers; }
        public int getTimeoutSeconds() { return timeoutSeconds; }
        public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
    }

    public static class Sync {
        private int historySeconds = 10;
        /** 只处理写入超过这个时间的历史记录,避免并发事务提交顺序与 id 顺序不一致时漏记 */
        private long settleMillis = 3000;

        public long getSettleMillis() { return settleMillis; }
        public void setSettleMillis(long settleMillis) { this.settleMillis = settleMillis; }
        public int getHistorySeconds() { return historySeconds; }
        public void setHistorySeconds(int historySeconds) { this.historySeconds = historySeconds; }
    }

    public static class Audit {
        /** 保留天数,0 = 永久 */
        private int retentionDays = 0;
        /** audit.checkpoint 事件的 cron(服务器时区),默认每天 00:05 */
        private String checkpointCron = "0 5 0 * * *";

        public String getCheckpointCron() { return checkpointCron; }
        public void setCheckpointCron(String checkpointCron) { this.checkpointCron = checkpointCron; }

        public int getRetentionDays() { return retentionDays; }
        public void setRetentionDays(int retentionDays) { this.retentionDays = retentionDays; }
    }

    public static class Releases {
        /** 每个环境、每个服务保留的文档快照数 */
        private int keepPerService = 200;

        public int getKeepPerService() { return keepPerService; }
        public void setKeepPerService(int keepPerService) { this.keepPerService = keepPerService; }
    }

    public static class Metrics {
        /** 分钟数据保留天数(至少 1) */
        private int minuteRetentionDays = 7;
        /** 小时数据保留天数(至少 1) */
        private int hourRetentionDays = 90;

        public int getMinuteRetentionDays() { return minuteRetentionDays; }
        public void setMinuteRetentionDays(int minuteRetentionDays) { this.minuteRetentionDays = minuteRetentionDays; }
        public int getHourRetentionDays() { return hourRetentionDays; }
        public void setHourRetentionDays(int hourRetentionDays) { this.hourRetentionDays = hourRetentionDays; }
    }

    public static class Presence {
        private int ttlSeconds = 90;

        public int getTtlSeconds() { return ttlSeconds; }
        public void setTtlSeconds(int ttlSeconds) { this.ttlSeconds = ttlSeconds; }
    }

    /** 一个环境的数据源(省略 = 主数据源)。密码只在内存里,不进日志、接口。 */
    public static class EnvDatasource {
        private String url;
        private String username;
        private String password;
        private String driverClassName;

        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url; }
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
        public String getDriverClassName() { return driverClassName; }
        public void setDriverClassName(String driverClassName) { this.driverClassName = driverClassName; }
    }

    public static class Environment {
        private String key;
        private String name;
        private EnvDatasource datasource;
        private String ruleTablePrefix;
        private boolean protect;
        private boolean readOnly;

        public String getKey() { return key; }
        public void setKey(String key) { this.key = key; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public EnvDatasource getDatasource() { return datasource; }
        public void setDatasource(EnvDatasource datasource) { this.datasource = datasource; }
        public String getRuleTablePrefix() { return ruleTablePrefix; }
        public void setRuleTablePrefix(String ruleTablePrefix) { this.ruleTablePrefix = ruleTablePrefix; }
        /** 配置项 {@code protected} */
        public boolean isProtected() { return protect; }
        public void setProtected(boolean value) { this.protect = value; }
        public boolean isReadOnly() { return readOnly; }
        public void setReadOnly(boolean readOnly) { this.readOnly = readOnly; }
    }

    public static class Webhook {
        /** 失败重试间隔(秒),默认 10、60、300 */
        private List<Integer> retryDelaySeconds = new ArrayList<>(List.of(10, 60, 300));

        public List<Integer> getRetryDelaySeconds() { return retryDelaySeconds; }
        public void setRetryDelaySeconds(List<Integer> retryDelaySeconds) { this.retryDelaySeconds = retryDelaySeconds; }
    }

    public String getPublicUrl() { return publicUrl; }
    public void setPublicUrl(String publicUrl) { this.publicUrl = publicUrl; }
    public String getRuleTablePrefix() { return ruleTablePrefix; }
    public void setRuleTablePrefix(String ruleTablePrefix) { this.ruleTablePrefix = ruleTablePrefix; }
    public List<String> getTrustedProxies() { return trustedProxies; }
    public void setTrustedProxies(List<String> trustedProxies) { this.trustedProxies = trustedProxies; }
    public int getHeartbeatSeconds() { return heartbeatSeconds; }
    public void setHeartbeatSeconds(int heartbeatSeconds) { this.heartbeatSeconds = heartbeatSeconds; }
    public int getSessionHours() { return sessionHours; }
    public void setSessionHours(int sessionHours) { this.sessionHours = sessionHours; }
    public Auth getAuth() { return auth; }
    public Database getDatabase() { return database; }
    public Docs getDocs() { return docs; }
    public Sync getSync() { return sync; }
    public Audit getAudit() { return audit; }
    public Webhook getWebhook() { return webhook; }
    public Presence getPresence() { return presence; }
    public Releases getReleases() { return releases; }
    public Metrics getMetrics() { return metrics; }
    public List<Environment> getEnvironments() { return environments; }
    public void setEnvironments(List<Environment> environments) { this.environments = environments == null ? new ArrayList<>() : environments; }
}
