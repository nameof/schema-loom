package io.github.nameof.schemaloom.metadata;

import cn.hutool.core.util.ReUtil;
import cn.hutool.core.util.StrUtil;
import io.github.nameof.schemaloom.api.*;
import io.github.nameof.schemaloom.driver.ConnectionProvider;
import io.github.nameof.schemaloom.source.JdbcTypes;
import io.github.nameof.schemaloom.internal.LoggingSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import schemacrawler.schema.*;
import schemacrawler.schemacrawler.LimitOptionsBuilder;
import schemacrawler.schemacrawler.LoadOptionsBuilder;
import schemacrawler.schemacrawler.SchemaCrawlerOptionsBuilder;
import schemacrawler.schemacrawler.SchemaInfoLevelBuilder;
import schemacrawler.tools.utility.SchemaCrawlerUtility;
import us.fatehi.utility.datasource.DatabaseConnectionSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.lang.reflect.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 数据库元数据读取服务，封装 SchemaCrawler 并提供统一的元数据访问 API。
 * 支持读取数据库、Schema、表、列、索引等元数据，以及表和 Schema 的统计信息。
 */
public final class DatabaseMetadataService {

    /** SchemaCrawler 对未收录的类型码给出 UNKNOWN，其 vendorTypeNumber 是 Integer.MIN_VALUE。 */
    private static final int UNKNOWN_TYPE_NUMBER = Integer.MIN_VALUE;
    private static final Logger log = LoggerFactory.getLogger(DatabaseMetadataService.class);
    private static final Object SCHEMA_CRAWLER_COMPATIBILITY_LOCK = new Object();
    private static final String WITHOUT_DATABASE_PLUGIN_PROPERTY = "SC_WITHOUT_DATABASE_PLUGIN";

    public DatabaseInfo getDatabaseInfo(ConnectionProvider provider) {
        Catalog catalog = catalog(provider, null, false);
        return new DatabaseInfo(catalog.getDatabaseInfo().getDatabaseProductName(), catalog.getDatabaseInfo().getDatabaseProductVersion(),
                catalog.getJdbcDriverInfo().getDriverName(), catalog.getJdbcDriverInfo().getDriverVersion(), catalog.getJdbcDriverInfo().getConnectionUrl());
    }

    public List<CatalogInfo> listCatalogs(ConnectionProvider provider) {
        Set<String> names = new LinkedHashSet<>();
        for (Schema schema : catalog(provider, null).getSchemas())
            if (schema.getCatalogName() != null)
                names.add(schema.getCatalogName());
        List<CatalogInfo> out = new ArrayList<>();
        for (String name : names)
            out.add(new CatalogInfo(name));
        return out;
    }

    public List<SchemaInfo> listSchemas(ConnectionProvider provider) {
        return listSchemas(provider, null);
    }

    /** 按 catalog、schema 范围过滤读取 schema，避免调用方在全量结果上二次过滤。 */
    public List<SchemaInfo> listSchemas(ConnectionProvider provider, MetadataQuery query) {
        List<SchemaInfo> out = new ArrayList<SchemaInfo>();
        for (Schema schema : catalog(provider, query, false).getSchemas()) {
            if (query == null || matches(query.getCatalog(), schema.getCatalogName()) && matches(query.getSchema(), schema.getName()))
                out.add(new SchemaInfo(schema.getCatalogName(), schema.getName()));
        }
        log.debug("数据库 Schema 读取完成 runId={} count={}", LoggingSupport.currentRunId(), out.size());
        return out;
    }

    /** 按 catalog、schema、表名模式匹配读取表元数据，包含列、索引、外键、约束等完整信息。 */
    public List<TableInfo> listTables(ConnectionProvider provider, MetadataQuery query) {
        Pattern pattern = localPattern(query.getTablePattern());
        List<TableInfo> out = new ArrayList<TableInfo>();
        for (Table table : catalog(provider, query, true).getTables()) {
            Schema schema = table.getSchema();
            if (!matches(query.getCatalog(), schema.getCatalogName()) || !matches(query.getSchema(), schema.getName()) || !pattern.matcher(table.getName()).matches()) continue;
            TableInfo mapped = map(table);
            out.add(enrichGeneratedColumns(provider, mapped));
        }
        log.debug("数据库表元数据读取完成 runId={} count={}", LoggingSupport.currentRunId(), out.size());
        return out;
    }

    /** 读取指定表的完整元数据，表不存在时抛出异常。 */
    public TableInfo getTable(ConnectionProvider provider, QualifiedTableName name) {
        return getTable(provider, new MetadataQuery(name.getCatalog(), name.getSchema(), name.getTable()));
    }

    /**
     * 按已确定的查询范围读取指定表的完整元数据，表不存在时抛出异常。
     * 主流程传入 {@code MetadataQuery.fromConnectionInfo} 的结果，以统一命名空间语义。
     */
    public TableInfo getTable(ConnectionProvider provider, MetadataQuery query) {
        TableInfo table = findTable(provider, query);
        if (table == null) throw new SchemaLoomException("table not found: " + query.getTablePattern());
        return table;
    }

    /**
     * 按<b>精确表名</b>查找表，不存在时返回 {@code null}（不抛异常）。
     * <p>
     * 这是「表是否存在」的<b>唯一</b>判据落点，供「先探测再决定建表 / 报冲突」的路径使用
     * （{@code JdbcTableTarget#prepare}、{@code JdbcViewMigrator#migrate}）。
     * </p>
     * <p>
     * <b>不要用 {@code listTables(...).get(0)} 或 {@code !listTables(...).isEmpty()} 判存在</b>：
     * 表名模式里的 {@code _} 是单个字符通配（README 声明的 LIKE 语义），查 {@code user_info}
     * 会同时命中 {@code userXinfo} / {@code user0info} 等同族表；而 {@code listTables} 的返回顺序
     * 由驱动与 SchemaCrawler 决定，取首元素可能拿到<b>另一张表</b>。Oracle 23.26 实测：
     * {@code pattern="user_info"} 返回 {@code [USER0INFO, USER_INFO, USERXINFO]}，
     * 取首元素得到 {@code USER0INFO} —— APPEND 时 {@code validateAppend} 会拿错表的列定义做兼容性校验，
     * 且「表已存在」被误判从而跳过建表。
     * </p>
     */
    public TableInfo findTable(ConnectionProvider provider, MetadataQuery query) {
        if (query == null) throw new IllegalArgumentException("metadata query is required");
        for (TableInfo table : listTables(provider, query))
            if (table.getName().getTable().equalsIgnoreCase(query.getTablePattern())) return table;
        return null;
    }

    /** 读取单表系统统计；不执行 COUNT(*)，行数可能是数据库估算值。 */
    public TableStatistics getTableStatistics(ConnectionProvider provider, QualifiedTableName name) {
        if (provider == null || name == null) throw new IllegalArgumentException("连接和表名不能为空");
        try { return new JdbcDatabaseStatisticsReader(provider).table(name); }
        catch (SchemaLoomException e) { throw e; }
        catch (Exception e) { throw new SchemaLoomException("cannot read table statistics", e); }
    }

    /** 读取 Schema 系统统计；只统计普通表，长度单位为字节。 */
    public SchemaStatistics getSchemaStatistics(ConnectionProvider provider, SchemaInfo name) {
        if (provider == null || name == null) throw new IllegalArgumentException("连接和 Schema 不能为空");
        try { return new JdbcDatabaseStatisticsReader(provider).schema(name); }
        catch (SchemaLoomException e) { throw e; }
        catch (Exception e) { throw new SchemaLoomException("cannot read schema statistics", e); }
    }

    /**
     * 在 SchemaCrawler 采集阶段限制 schema 和表名；下游仍做精确比较，兼容各驱动对名称的映射差异。
     */
    private Catalog catalog(ConnectionProvider provider, MetadataQuery query) {
        return catalog(provider, query, true);
    }

    private Catalog catalog(ConnectionProvider provider, MetadataQuery query, boolean loadTables) {
        try {
            schemacrawler.schemacrawler.SchemaCrawlerOptions options = SchemaCrawlerOptionsBuilder.newSchemaCrawlerOptions();
            if (query != null) {
                LimitOptionsBuilder limits = LimitOptionsBuilder.builder();
                Pattern schemaPattern = schemaPattern(provider, query);
                if (schemaPattern != null) limits.includeSchemas(schemaPattern);
                if (loadTables && pushesTableFilter(provider)) limits.includeTables(pushdownPattern(query.getTablePattern()));
                options = options.withLimitOptions(limits.toOptions());
            }
            if (!loadTables) {
                options = options.withLoadOptions(LoadOptionsBuilder.builder()
                        .withSchemaInfoLevel(SchemaInfoLevelBuilder.builder().withoutTables().toOptions())
                        .toOptions());
            }
            return loadCatalogWithCompatibility(provider, options);
        } catch (Exception e) {
            throw new SchemaLoomException("cannot read database metadata with SchemaCrawler", e);
        }
    }

    /**
     * 决定是否把 schema 过滤下推给 SchemaCrawler，并构造匹配模式。
     * <p>
     * catalog 有值时命名空间已精确定位，直接下推（MySQL / MariaDB / GBase 8a 把库名放在 catalog 上，
     * 走的正是这条路）。只有 schema 时不能对所有类型开口：PostgreSQL / KingbaseES 的
     * {@link MetadataQuery#fromConnectionInfo} 恒把 schema 兜底成 public，DB2 的默认 schema 由连接会话决定，
     * 这几类一旦按 schema 下推就可能把全部表过滤掉（它们还依赖 SC_WITHOUT_DATABASE_PLUGIN 的插件兜底，
     * 过滤语义不稳定），因此只对命名空间语义可靠的库开放。
     * </p>
     */
    private Pattern schemaPattern(ConnectionProvider provider, MetadataQuery query) {
        if (query == null) return null;
        boolean hasCatalog = StrUtil.isNotBlank(query.getCatalog());
        boolean hasSchema = StrUtil.isNotBlank(query.getSchema());
        if (!hasCatalog && !hasSchema) return null;
        if (!hasCatalog && !pushesSchemaFilter(provider)) return null;
        return namespacePattern(query.getCatalog(), query.getSchema());
    }

    /**
     * 是否允许"只配 schema、不配 catalog"时下推过滤。
     * <p>
     * 与 {@link #pushesTableFilter} 同样按产品名判断，只放行实测可用的方言：
     * <ul>
     *   <li>SQL Server：schema 全名为 {@code catalog.schema}，下推后仍能命中，且能显著减少扫描范围；</li>
     *   <li>达梦：schema 全名就是 schema 本身，下推可用；</li>
     *   <li>DB2：schema 全名就是 schema 本身，下推可用。实测 DB2 容器（BLUDB，7 个 schema / 343 张表）
     *       只取 {@code SL_SOURCE} 时，不下推要扫全部 343 张表、耗时 23.6 秒（每张表一次索引检索），
     *       下推后 0.64 秒；此前按"默认 schema 由连接会话决定"排除 DB2，实测该顾虑不成立
     *       （未配置 schema 时 {@link MetadataQuery#fromConnectionInfo} 传的就是 null，根本不会走到这里）；</li>
     *   <li>Oracle <b>不放行</b>：实测 Oracle 23.26 下 includeSchemas 一旦生效就返回 0 张表
     *       （表本身存在，去掉下推即可读到），与 includeTables 在 Oracle 上失效属同一类插件问题。
     *       保持"不下推 + 下游精确匹配"，与改造前行为一致。</li>
     * </ul>
     * </p>
     */
    private boolean pushesSchemaFilter(ConnectionProvider provider) {
        String product = productName(provider);
        if (product == null) return false;
        String lower = product.toLowerCase(Locale.ENGLISH);
        return lower.contains("sql server") || lower.contains("dm dbms") || lower.contains("db2");
    }

    /** 读取数据库产品名；失败时返回 null，由调用方各自按保守策略处理。 */
    private String productName(ConnectionProvider provider) {
        try {
            return provider.getConnection().getMetaData().getDatabaseProductName();
        } catch (SQLException e) {
            log.debug("读取数据库产品名失败，命名空间过滤保持默认行为", e);
            return null;
        }
    }

    /**
     * 是否把表名模式下推给 SchemaCrawler。
     * <p>
     * Oracle 插件会把 includeTables 的正则当成表名模式去查系统表，形如 {@code ^.*SL.*$}
     * 的模式匹配不到任何表（Oracle 23.26 实测：只有 {@code %} 能拿到表，其余模式全部返回 0 张），
     * 结果是目标表存在也被判为不存在、反复建表。Oracle 上放弃表名下推，只保留 schema 下推，
     * 由 {@link #listTables} 里的 {@code matches}/{@code pattern} 做精确过滤。
     * </p>
     * <p>
     * 读不到产品名时与 {@link #pushesSchemaFilter} 保持一致：宁可少下推、多扫一遍，
     * 也不能在无法排除 Oracle 的情况下把表名下推打开 —— 那会重新踩进上面那条致命路径。
     * 放行的代价只是变慢（下游 {@code pattern} 兜底保证结果正确），漏判的代价是目标表被
     * 误判为不存在、重复建表。
     * </p>
     */
    private boolean pushesTableFilter(ConnectionProvider provider) {
        String product = productName(provider);
        if (product == null) return false;
        return !product.toLowerCase(Locale.ENGLISH).contains("oracle");
    }

    /**
     * 让部分库型绕开 SchemaCrawler 的数据库插件，回退到通用 JDBC 枚举（{@code SC_WITHOUT_DATABASE_PLUGIN}）：
     * <ul>
     *   <li>PostgreSQL / KingbaseES / DB2：SchemaCrawler插件要求额外 connector 配置，回退 JDBC 模式开箱即用；</li>
     *   <li>SQL Server：SchemaCrawler使用插件获取元数据的扫描范围是「全部非系统库」且无视JDBC URL 的 databaseName，master 等系统库
     *       下的表永远查不到。
     *       通用 JDBC 的 {@code getTables} 则会正常跟随当前连接库，
     *       注意通用模式会把 sys / INFORMATION_SCHEMA 一并枚举，由 schema 下推
     *       （{@link #pushesSchemaFilter} 放行 sql server）与下游精确匹配兜住。</li>
     * </ul>
     */
    private Catalog loadCatalogWithCompatibility(ConnectionProvider provider,
                                                   schemacrawler.schemacrawler.SchemaCrawlerOptions options) throws Exception {
        String product = productName(provider);
        String productLower = product == null ? "" : product.toLowerCase(Locale.ENGLISH);
        boolean needsPluginWorkaround = productLower.contains("postgresql") || productLower.contains("db2")
                || productLower.contains("kingbase") || productLower.contains("sql server");
        if (!needsPluginWorkaround)
            return SchemaCrawlerUtility.getCatalog(connectionSource(provider), options);
        String pluginName;
        if (productLower.contains("db2")) pluginName = "db2";
        else if (productLower.contains("sql server")) pluginName = "sqlserver";
        else pluginName = "postgresql";
        synchronized (SCHEMA_CRAWLER_COMPATIBILITY_LOCK) {
            String previous = System.getProperty(WITHOUT_DATABASE_PLUGIN_PROPERTY);
            try {
                System.setProperty(WITHOUT_DATABASE_PLUGIN_PROPERTY, pluginName);
                return SchemaCrawlerUtility.getCatalog(connectionSource(provider), options);
            } finally {
                if (previous == null) System.clearProperty(WITHOUT_DATABASE_PLUGIN_PROPERTY);
                else System.setProperty(WITHOUT_DATABASE_PLUGIN_PROPERTY, previous);
            }
        }
    }
    /**
     * 构造 SchemaCrawler 的 Schema 全名匹配模式。
     * <p>
     * 实测（SchemaCrawler 16.29.1，{@code SchemaReference#getFullName}）：catalog 与 schema 都存在时全名是
     * {@code catalog.schema}（点号分隔），只存在其一时就是该名称本身。此处同时接受 "." 与 "/"，
     * 既覆盖标准实现，也兼容个别插件改写分隔符，避免"catalog 有值就一个 schema 都匹配不上、最终 0 张表"。
     * </p>
     */
    private Pattern namespacePattern(String catalog, String schema) {
        String name = StrUtil.isBlank(schema) ? catalog : schema;
        if (StrUtil.isBlank(name)) return null;
        return Pattern.compile("(?:^|.*[./])" + Pattern.quote(name) + "(?:[./].*)?$", Pattern.CASE_INSENSITIVE);
    }

    /**
     * LIKE 表名模式转正则的<b>唯一</b>转义出处。
     * <p>
     * 语义与 README 声明一致：{@code %} 匹配任意长度、{@code _} 匹配单个字符，
     * 其余字符一律按字面量处理。此前本地过滤路径用
     * {@code replace("%", ".*").replace("_", ".")} 直接拼正则、不做转义，
     * 与下推路径的旧 {@code sqlPattern()} 形成两套标准，实测四种后果
     * （PostgreSQL 16 / Oracle 23.26，均为数据库合法表名）：
     * <ul>
     *   <li>{@code sl$test}：{@code $} 是正则串尾锚点，表名里没有串尾 → <b>永远匹配不到</b>，
     *       静默返回 0 张、{@code getTable} 抛 table not found（假阴性，最难排查）；</li>
     *   <li>{@code sl(1}、{@code t[1}：括号/方括号未闭合 → 直接
     *       {@link java.util.regex.PatternSyntaxException}（崩溃）；</li>
     *   <li>{@code t*}、{@code t+}：量词作用于前一个字符 → 假阴性或异常；</li>
     *   <li>{@code a.b}：{@code .} 变成「任意单字符」→ 同时命中 {@code axb}（假阳性）。</li>
     * </ul>
     * 转义后上述表名均按字面量精确匹配。
     * </p>
     * <p>
     * <b>注意本方法只产出「模式体」，不带首尾锚定</b>：下推与本地过滤需要的锚定方式不同
     * （见 {@link #pushdownPattern} / {@link #localPattern}），共用模式体、各自加锚，
     * 避免再次分裂成两套转义实现。
     * </p>
     */
    private String likeToRegex(String like) {
        StringBuilder regex = new StringBuilder();
        StringBuilder literal = new StringBuilder();
        for (int i = 0; i < like.length(); i++) {
            char character = like.charAt(i);
            if (character == '%' || character == '_') {
                appendQuoted(regex, literal);
                regex.append(character == '%' ? ".*" : ".");
            } else {
                // 含 $ ( ) [ ] * + \ . | 等全部进字面段，统一转义
                literal.append(character);
            }
        }
        appendQuoted(regex, literal);
        return regex.toString();
    }

    /** 把累积的字面段整体转义后追加，转义复用 Hutool {@code ReUtil.escape}，不手写字符白名单。 */
    private void appendQuoted(StringBuilder regex, StringBuilder literal) {
        if (literal.length() == 0) return;
        regex.append(ReUtil.escape(literal.toString()));
        literal.setLength(0);
    }

    /**
     * 下推路径的匹配模式：<b>子串匹配</b>（首尾 {@code .*}）。
     * <p>
     * 下推是「预筛」，必须返回超集：SchemaCrawler 一旦按此模式漏掉某张表，下游再也捞不回来。
     * 因此这里刻意比本地过滤宽松，最终结果仍由 {@link #localPattern} 收紧。
     * </p>
     */
    private Pattern pushdownPattern(String value) {
        return Pattern.compile("^.*" + likeToRegex(value) + ".*$", Pattern.CASE_INSENSITIVE);
    }

    /**
     * 本地过滤路径的匹配模式：<b>全串匹配</b>，与 LIKE 语义严格一致。
     * <p>
     * 供 {@link #listTables} 使用。历史上这里与下推共用过「子串语义」的设想已被实测否决：
     * 改成子串会让精确表名查询命中 {@code sl_user_info} / {@code user_info_old} 等同族表，
     * 而 {@code JdbcTableTarget#prepare()} 取的是 {@code tables.get(0)}，会直接拿错表。
     * </p>
     */
    private Pattern localPattern(String value) {
        return Pattern.compile(likeToRegex(value), Pattern.CASE_INSENSITIVE);
    }

    private DatabaseConnectionSource connectionSource(final ConnectionProvider provider) {
        final Connection connection = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                new InvocationHandler() {
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        if ("close".equals(method.getName())) return null;
                        try { return method.invoke(provider.getConnection(), args); }
                        catch (InvocationTargetException e) { throw e.getCause(); }
                    }
                });
        return new DatabaseConnectionSource() {
            public Connection get() { return connection; }
            public boolean releaseConnection(Connection connection) { return false; }
            public void setFirstConnectionInitializer(java.util.function.Consumer<Connection> initializer) { initializer.accept(get()); }
            public void close() { }
        };
    }

    private boolean matches(String expected, String actual) { return expected == null || (actual != null && expected.equalsIgnoreCase(actual)); }

    private TableInfo map(Table table) {
        QualifiedTableName name = name(table);
        List<ColumnInfo> columns = new ArrayList<ColumnInfo>();
        for (Column column : table.getColumns()) {
            Integer typeNumber = column.getColumnDataType().getJavaSqlType().getVendorTypeNumber();
            String databaseTypeName = column.getColumnDataType().getDatabaseSpecificTypeName();
            if (typeNumber == null || typeNumber == java.sql.Types.NULL)
                throw new SchemaLoomException("列缺少有效 JDBC 类型: " + column.getName());
            // Oracle NUMBER 在通用 SchemaCrawler 模式下可能被误报为 BIT。
            if (typeNumber == java.sql.Types.BIT && "NUMBER".equalsIgnoreCase(databaseTypeName))
                typeNumber = java.sql.Types.NUMERIC;
            // Oracle 的 BINARY_FLOAT / BINARY_DOUBLE 驱动上报厂商码 100 / 101，SchemaCrawler 未收录，
            // 归一化成 UNKNOWN；两条路径都拿不到标准码，由 JdbcTypes 按类型名识别。
            LogicalType logicalType = JdbcTypes.logical(typeNumber, databaseTypeName);
            if (typeNumber == UNKNOWN_TYPE_NUMBER && logicalType == LogicalType.STRING)
                log.warn("未识别的列类型，按字符串处理 table={} column={} type={}",
                        table.getName(), column.getName(), databaseTypeName);
            // Oracle 未指定精度的 NUMBER（如 GENERATED AS IDENTITY 主键）在 SchemaCrawler 里
            // 是 size=0、decimalDigits=-127（Oracle 表示「未指定」的约定值），原样传给
            // FieldSchema 会因「scale must be non-negative」让整表元数据读取失败。
            Integer size = column.getSize();
            if (size != null && size <= 0) size = null;
            Integer decimalDigits = column.getDecimalDigits();
            if (decimalDigits != null && decimalDigits < 0) decimalDigits = null;
            Integer length = logicalType == LogicalType.STRING || logicalType == LogicalType.BINARY ? size : null;
            Integer precision = logicalType == LogicalType.DECIMAL ? size : null;
            Integer scale = logicalType == LogicalType.DECIMAL ? decimalDigits : null;
            String value = column.getDefaultValue();
            FieldSchema field = new FieldSchema(column.getName(), logicalType, column.isNullable(), length, precision, scale);
            // DB2 等数据库将 identity 列也视为 generated，但 identity 列没有生成表达式，
            // 需通过 !column.isAutoIncremented() 排除，避免后续迁移时误判为计算列。
            ColumnInfo info = new ColumnInfo(field, column.getColumnDataType().getDatabaseSpecificTypeName(), column.getRemarks(),
                    column.getOrdinalPosition(), typeNumber,
                    column.isGenerated() ? null : value, column.isGenerated() ? value : null,
                    column.isAutoIncremented(), column.isGenerated() && !column.isAutoIncremented());
            columns.add(info);
        }
        PrimaryKeyInfo primaryKey = primaryKey(table);
        return new TableInfo(name, table.getTableType().isView(), table.getTableType().getTableType(), columns,
                primaryKey, indexes(table), foreignKeys(table), constraints(table), table.getRemarks());
    }

    /**
     * 补充生成列表达式：SchemaCrawler 对 MySQL/MariaDB/PostgreSQL/SQL Server 不总是暴露生成列定义，
     * 通过直接查询系统表补齐，确保迁移时能正确识别和重建生成列。
     */
    private TableInfo enrichGeneratedColumns(ConnectionProvider provider, TableInfo table) {
        try {
            String product = provider.getConnection().getMetaData().getDatabaseProductName();
            if (product == null) return table;
            boolean mysql = cn.hutool.core.util.StrUtil.containsAnyIgnoreCase(product, "mysql", "mariadb");
            boolean postgres = product.toLowerCase(Locale.ENGLISH).contains("postgresql");
            boolean kingbase = product.toLowerCase(Locale.ENGLISH).contains("kingbase");
            boolean sqlServer = product.toLowerCase(Locale.ENGLISH).contains("sql server");
            boolean db2 = product.toLowerCase(Locale.ENGLISH).contains("db2");
            if (!mysql && !postgres && !kingbase && !sqlServer && !db2) return table;
            Map<String, String> expressions = new HashMap<String, String>();
            String sql = mysql
                    ? "SELECT COLUMN_NAME, GENERATION_EXPRESSION FROM INFORMATION_SCHEMA.COLUMNS "
                    + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND EXTRA LIKE '%GENERATED%'"
                    : "SELECT a.attname, pg_get_expr(d.adbin, d.adrelid) FROM pg_catalog.pg_attribute a "
                    + "JOIN pg_catalog.pg_class c ON c.oid = a.attrelid "
                    + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                    + "LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum "
                    + "WHERE n.nspname = ? AND c.relname = ? AND a.attgenerated <> ''";
            if (sqlServer) {
                sql = "SELECT col.name, cc.definition FROM sys.computed_columns cc "
                        + "JOIN sys.columns col ON col.object_id = cc.object_id AND col.column_id = cc.column_id "
                        + "JOIN sys.tables t ON t.object_id = cc.object_id "
                        + "JOIN sys.schemas s ON s.schema_id = t.schema_id "
                        + "WHERE s.name = ? AND t.name = ?";
            }
            if (db2) {
                // DB2 的 IDENTITY 列（如 GENERATED BY DEFAULT AS IDENTITY）在 SYSCAT.COLUMNS 中
                // TEXT 字段也可能非空（值为 '-'），需通过 IDENTITY 和 GENERATED 字段联合过滤，
                // 仅取真正的计算列（GENERATED <> ' ' 且 IDENTITY = 'N'）。
                sql = "SELECT COLNAME, TEXT FROM SYSCAT.COLUMNS "
                        + "WHERE TABSCHEMA = ? AND TABNAME = ? AND IDENTITY = 'N' AND GENERATED <> ' '";
            }
            if (kingbase) {
                // KingbaseES 的 char 类型对 <> '' 比较行为异常，需使用 = 's' 精确匹配存储型生成列。
                sql = "SELECT a.attname, pg_get_expr(d.adbin, d.adrelid) FROM pg_catalog.pg_attribute a "
                        + "JOIN pg_catalog.pg_class c ON c.oid = a.attrelid "
                        + "JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
                        + "LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum "
                        + "WHERE n.nspname = ? AND c.relname = ? AND a.attgenerated = 's'";
            }
            PreparedStatement statement = provider.getConnection().prepareStatement(sql);
            try {
                String namespaceParam;
                if (postgres || kingbase || sqlServer) namespaceParam = table.getName().getSchema();
                else if (db2) namespaceParam = table.getName().getSchema() != null ? table.getName().getSchema() : table.getName().getCatalog();
                else namespaceParam = table.getName().getCatalog();
                statement.setString(1, namespaceParam);
                statement.setString(2, table.getName().getTable());
                ResultSet result = statement.executeQuery();
                try {
                    while (result.next()) expressions.put(result.getString(1).toLowerCase(Locale.ENGLISH), result.getString(2));
                } finally {
                    result.close();
                }
            } finally {
                statement.close();
            }
            if (expressions.isEmpty()) return table;
            List<ColumnInfo> columns = new ArrayList<ColumnInfo>();
            for (ColumnInfo column : table.getColumns()) {
                String expression = expressions.get(column.getName().toLowerCase(Locale.ENGLISH));
                if (expression == null) {
                    columns.add(column);
                } else {
                    columns.add(new ColumnInfo(column.getFieldSchema(), column.getTypeName(), column.getRemarks(),
                            column.getOrdinal(), column.getJdbcType(), column.getDefaultValue(), expression,
                            column.isAutoIncremented(), true));
                }
            }
            return new TableInfo(table.getName(), table.isView(), table.getType(), columns, table.getPrimaryKey(),
                    table.getIndexes(), table.getForeignKeys(), table.getConstraints(), table.getRemarks());
        } catch (SQLException e) {
            throw new SchemaLoomException("cannot read generated column metadata", e);
        }
    }
    private QualifiedTableName name(Table table) {
        Schema schema = table.getSchema();
        return new QualifiedTableName(schema.getCatalogName(), schema.getName(), table.getName());
    }

    private PrimaryKeyInfo primaryKey(Table table) {
        PrimaryKey key = table.getPrimaryKey();
        if (key == null) return null;
        List<String> columns = new ArrayList<String>();
        for (TableConstraintColumn column : key.getConstrainedColumns()) columns.add(column.getName());
        return new PrimaryKeyInfo(key.getName(), columns);
    }

    /**
     * 读取表的索引信息，过滤主键索引。
     * 主键约束已隐式创建索引，不应作为独立索引出现在元数据中。
     * 这里是主键索引过滤的<b>唯一</b>落点，所有下游消费者（target、statistics 等）均受益于此过滤，
     * 方言层不再重复过滤——否则同一规则会在两处以不同判据各实现一遍。
     */
    private List<IndexInfo> indexes(Table table) {
        List<IndexInfo> out = new ArrayList<IndexInfo>();
        PrimaryKey primaryKey = table.getPrimaryKey();
        for (Index index : table.getIndexes()) {
            // 跳过主键索引：主键约束已隐式创建索引，避免重复导致歧义和创建错误
            if (isPrimaryKeyIndex(index, primaryKey))
                continue;
            List<String> columns = new ArrayList<String>();
            for (IndexColumn column : index.getColumns()) columns.add(column.getName());
            out.add(new IndexInfo(index.getName(), index.getIndexType().toString(), index.isUnique(), columns));
        }
        return out;
    }

    /**
     * 两项判据取其一即可判定为主键索引：
     * <ol>
     *   <li><b>保留名</b>：MySQL 系（MySQL / MariaDB / GBase 8a）的主键约束索引在元数据中直接名为 PRIMARY；
     *       该判据不依赖主键元数据，即使驱动读不到主键也能兜住。</li>
     *   <li><b>列集合</b>：通用判据，覆盖主键索引名由数据库自动生成的场景
     *       （如 PostgreSQL 的 {@code <表>_pkey}、Oracle 的系统命名）。</li>
     * </ol>
     * 保留名判据要求索引本身是唯一的，避免误伤用户恰好命名为 PRIMARY 的普通索引。
     */
    private boolean isPrimaryKeyIndex(Index index, PrimaryKey primaryKey) {
        if (!index.isUnique()) return false;
        if (StrUtil.equalsIgnoreCase("PRIMARY", index.getName())) return true;
        if (primaryKey == null) return false;
        List<? extends IndexColumn> indexColumns = index.getColumns();
        List<? extends TableConstraintColumn> pkColumns = primaryKey.getConstrainedColumns();
        if (indexColumns.size() != pkColumns.size()) return false;
        for (int i = 0; i < indexColumns.size(); i++)
            if (!indexColumns.get(i).getName().equalsIgnoreCase(pkColumns.get(i).getName())) return false;
        return true;
    }

    private List<ForeignKeyInfo> foreignKeys(Table table) {
        List<ForeignKeyInfo> out = new ArrayList<ForeignKeyInfo>();
        for (ForeignKey key : table.getImportedForeignKeys()) {
            List<String> columns = new ArrayList<String>(), referenced = new ArrayList<String>();
            for (ColumnReference reference : key.getColumnReferences()) { columns.add(reference.getForeignKeyColumn().getName()); referenced.add(reference.getPrimaryKeyColumn().getName()); }
            out.add(new ForeignKeyInfo(key.getName(), name(key.getPrimaryKeyTable()), columns, referenced, key.getUpdateRule().toString(), key.getDeleteRule().toString()));
        }
        return out;
    }

    private List<ConstraintInfo> constraints(Table table) {
        List<ConstraintInfo> out = new ArrayList<ConstraintInfo>();
        for (TableConstraint constraint : table.getTableConstraints()) {
            List<String> columns = new ArrayList<String>();
            for (TableConstraintColumn column : constraint.getConstrainedColumns()) columns.add(column.getName());
            out.add(new ConstraintInfo(constraint.getName(), constraint.getType().toString(), columns));
        }
        return out;
    }
}
