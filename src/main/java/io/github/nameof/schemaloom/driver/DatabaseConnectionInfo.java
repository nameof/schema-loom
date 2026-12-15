package io.github.nameof.schemaloom.driver;

import io.github.nameof.schemaloom.api.SchemaLoomException;
import io.github.nameof.schemaloom.metadata.QualifiedTableName;
import java.util.Locale;
import java.util.Properties;

/** Immutable connection and default database namespace information. */
public class DatabaseConnectionInfo {
    private final DatabaseType databaseType;
    private final String host;
    private final int port;
    private final String database, catalog, schema, username, password, driverId;
    private final Properties properties;

    public DatabaseConnectionInfo(DatabaseType type, String host, int port, String database, String user, String password) {
        this(type, host, port, database, null, null, user, password, null, null);
    }

    public DatabaseConnectionInfo(DatabaseType type, String host, int port, String database,
                                  String user, String password, String driverId, Properties properties) {
        this(type, host, port, database, null, null, user, password, driverId, properties);
    }

    public DatabaseConnectionInfo(DatabaseType type, String host, int port, String database,
                                  String catalog, String schema, String user, String password,
                                  String driverId, Properties properties) {
        if (type == null || host == null || host.trim().isEmpty() || database == null || database.trim().isEmpty())
            throw new SchemaLoomException("databaseType, host and database are required");
        if (port < 0 || port > 65535) throw new SchemaLoomException("invalid database port: " + port);
        this.databaseType = type;
        this.host = host.trim();
        this.port = port == 0 ? JdbcUrlBuilder.defaultPort(type) : port;
        this.database = database.trim();
        this.catalog = normalizeSegment(catalog);
        String configuredSchema = normalizeSegment(schema);
        this.schema = (type == DatabaseType.POSTGRESQL || type == DatabaseType.KINGBASE) && configuredSchema == null ? "public" : configuredSchema;
        this.username = user;
        this.password = password;
        this.driverId = normalize(driverId);
        this.properties = new Properties();
        if (properties != null) this.properties.putAll(properties);
    }

    private static String normalize(String value) { return value == null || value.trim().isEmpty() ? null : value.trim(); }

    /**
     * catalog / schema / table 三类限定段的统一输入规范化。
     *
     * <p>DB2 / 达梦 / Oracle 未加引号的标识符按大写存储，若不规范化，生成 SQL 时会被
     * {@code quote()} 包上双引号而变成大小写敏感：实测 Oracle 配置 {@code schema=sl_source} 产出
     * {@code "sl_source"."USER_INFO"}，报 {@code ORA-00942}，而 {@code "SL_SOURCE"."USER_INFO"} 正常。
     * 因此三个段必须走同一套规则，不能只处理 table 段。</p>
     *
     * <p>双引号（以及 SQL Server 的 {@code [ ]}）包裹表示「精确保留大小写」，用于命中库里
     * 大小写敏感的对象，此时跳过规范化。</p>
     */
    private String normalizeSegment(String value) {
        if (value == null || value.trim().isEmpty()) return null;
        return normalizeIdentifier(value.trim());
    }
    public DatabaseType getDatabaseType() { return databaseType; }
    public String getHost() { return host; }
    public int getPort() { return port; }
    public String getDatabase() { return database; }
    public String getCatalog() { return catalog; }
    public String getSchema() { return schema; }
    public String getUsername() { return username; }
    public String getPassword() { return password; }
    public String getDriverId() { return driverId; }
    public Properties getProperties() { Properties p = new Properties(); p.putAll(properties); return p; }
    /**
     * 构造目标表限定名。catalog / schema / table 三段共用同一套规范化规则：
     * DB2 / 达梦 / Oracle 未加引号的标识符转大写，其余库原样。
     * 使用者若需要精确命中库里的大小写敏感对象，用双引号包裹传入（{@code "\"mytable\""}）即可跳过规范化。
     * <p>
     * 大小写策略需与方言层 {@link io.github.nameof.schemaloom.dialect.Identifiers} 的构造参数保持一致
     * （{@code Db2Dialect} / {@code DmDialect} / {@code OracleDialect} 声明 {@code uppercases=true}）。
     * 两处不能合并成一处：{@code driver} 包被 {@code dialect} 包依赖，反向引用会成环；
     * 由 {@code IdentifiersTest#dialectCasePolicyMatchesConnectionInfo} 断言兜住漂移。
     * </p>
     */
    public QualifiedTableName table(String table) {
        return new QualifiedTableName(catalog, schema, normalizeIdentifier(table));
    }

    /**
     * 单段标识符规范化：引号包裹原样保留大小写，否则按方言策略决定是否转大写。
     * <p>同时接受 SQL Server 惯用的 {@code [name]} 形态，避免方括号被当成名字的一部分。</p>
     */
    private String normalizeIdentifier(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.length() >= 2) {
            char first = trimmed.charAt(0);
            char last = trimmed.charAt(trimmed.length() - 1);
            if (first == '"' && last == '"') {
                String unquoted = trimmed.substring(1, trimmed.length() - 1).replace("\"\"", "\"");
                if (!unquoted.trim().isEmpty()) return unquoted;
            }
            if (first == '[' && last == ']') {
                String unquoted = trimmed.substring(1, trimmed.length() - 1).replace("]]", "]");
                if (!unquoted.trim().isEmpty()) return unquoted;
            }
        }
        return uppercasesIdentifiers() ? trimmed.toUpperCase(Locale.ENGLISH) : trimmed;
    }

    /**
     * 未加引号标识符是否按大写存储：DB2 / 达梦 / Oracle。
     *
     * <p><b>这是连接层的策略声明点。</b>方言层的 {@code Identifiers} 构造参数必须与之保持一致
     * （{@code Db2Dialect} / {@code DmDialect} / {@code OracleDialect} 传 {@code true}，
     * 其余传 {@code false}）。之所以不把两者合并成一处，是因为 {@code driver} 包被 {@code dialect}
     * 包依赖，反向引用会形成循环；新增方言时这两处需同步，
     * {@code IdentifiersTest#dialectCasePolicyMatchesConnectionInfo} 有一致性断言兜底。</p>
     */
    private boolean uppercasesIdentifiers() {
        return databaseType == DatabaseType.DB2 || databaseType == DatabaseType.DM || databaseType == DatabaseType.ORACLE;
    }

    @Override public String toString() {
        return "DatabaseConnectionInfo{" + databaseType + " " + host + ":" + port + "/" + database + "}";
    }
}
