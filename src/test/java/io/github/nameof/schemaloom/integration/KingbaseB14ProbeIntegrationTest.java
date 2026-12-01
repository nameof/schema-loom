package io.github.nameof.schemaloom.integration;

import io.github.nameof.schemaloom.driver.ConnectionProvider;
import io.github.nameof.schemaloom.driver.DatabaseConnectionInfo;
import io.github.nameof.schemaloom.driver.DatabaseType;
import io.github.nameof.schemaloom.driver.JdbcDriverLoader;
import io.github.nameof.schemaloom.metadata.DatabaseMetadataService;
import io.github.nameof.schemaloom.metadata.MetadataQuery;
import io.github.nameof.schemaloom.metadata.TableInfo;
import org.junit.Assume;
import org.junit.Test;
import schemacrawler.schema.Catalog;
import schemacrawler.schema.Table;
import schemacrawler.schemacrawler.LimitOptionsBuilder;
import schemacrawler.schemacrawler.SchemaCrawlerOptionsBuilder;
import schemacrawler.tools.utility.SchemaCrawlerUtility;
import us.fatehi.utility.datasource.DatabaseConnectionSource;

import java.io.File;
import java.net.URLClassLoader;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;

/**
 * B14 复现探针：KingbaseES 上 includeTables 表名下推是否像 Oracle 那样被误解析。
 * <p>
 * 连接信息从环境变量读取（{@code SCHEMALOOM_IT_KINGBASE_*}），读不到即跳过。
 * 验证方法（ISSUE_TRACKER 第六节）：建 user_info 等表后跑 listTables，
 * 对比 {@code %} / {@code S%} / 精确表名 / {@code %USER%} 四种模式的命中数；
 * 并对比「通用 JDBC 旁路（项目实际路径）」与「不旁路（SchemaCrawler 插件路径）」两种模式。
 * 预期 ground truth：public schema 下 3 张测试表。
 */
public class KingbaseB14ProbeIntegrationTest {

    private static final DatabaseMetadataService SERVICE = new DatabaseMetadataService();

    /** B14 主探针：四种表名模式 × 两种 SchemaCrawler 模式，对比精确查询是否命中。 */
    @Test
    public void probesB14TableFilterPushdown() throws Exception {
        DatabaseConnectionInfo config = kingbase();
        Assume.assumeNotNull("缺少 KingbaseES 连接环境变量，跳过", config);

        try (JdbcDriverLoader loader = new JdbcDriverLoader();
             Connection rawConn = createRawConnection(config)) {
            rawConn.setAutoCommit(true);
            Statement st = rawConn.createStatement();
            clean(st);
            st.execute("CREATE TABLE user_info (id INTEGER PRIMARY KEY, name VARCHAR(40))");
            st.execute("CREATE TABLE sl_b14_orders (id INTEGER PRIMARY KEY, amount NUMERIC(10,2))");
            st.execute("CREATE TABLE sl_b14_users (id INTEGER PRIMARY KEY, phone VARCHAR(20))");

            try (ConnectionProvider provider = loader.connect(config)) {
                System.out.println("===== [B14] ground truth（驱动原始 getTables，public） =====");
                int truth = 0;
                DatabaseMetaData meta = provider.getConnection().getMetaData();
                try (ResultSet rs = meta.getTables(null, "public", "%", new String[]{"TABLE"})) {
                    while (rs.next()) {
                        truth++;
                        System.out.println("  [RAW] " + rs.getString("TABLE_SCHEM") + "." + rs.getString("TABLE_NAME"));
                    }
                }
                System.out.println("  [RAW] public 下共 " + truth + " 张");

                System.out.println("===== [B14] 项目 API（恒走通用 JDBC 旁路）listTables 四种模式 =====");
                for (String pattern : new String[]{"%", "S%", "user_info", "%USER%"}) {
                    MetadataQuery query = MetadataQuery.fromConnectionInfo(config, pattern);
                    List<TableInfo> tables = SERVICE.listTables(provider, query);
                    System.out.println("  [API] pattern=" + pattern + "（schema=" + query.getSchema()
                            + "）→ " + tables.size() + " 张 " + names(tables));
                }

                System.out.println("===== [B14] 致命路径：getTable 精确表名（B11 在 Oracle 上的失败点） =====");
                TableInfo exact = SERVICE.getTable(provider, config.table("user_info"));
                System.out.println("  [API] getTable(user_info) → 命中 " + exact.getName());
            } finally {
                clean(st);
                st.close();
            }
        }
    }

    /** 旁路开关对照：同一 includeTables 限制下，通用 JDBC 旁路与插件路径分别返回什么。 */
    @Test
    public void probesB14PushdownWithAndWithoutPluginBypass() throws Exception {
        DatabaseConnectionInfo config = kingbase();
        Assume.assumeNotNull("缺少 KingbaseES 连接环境变量，跳过", config);

        try (JdbcDriverLoader loader = new JdbcDriverLoader();
             Connection rawConn = createRawConnection(config)) {
            rawConn.setAutoCommit(true);
            Statement st = rawConn.createStatement();
            clean(st);
            st.execute("CREATE TABLE user_info (id INTEGER PRIMARY KEY, name VARCHAR(40))");
            st.execute("CREATE TABLE sl_b14_orders (id INTEGER PRIMARY KEY, amount NUMERIC(10,2))");
            st.execute("CREATE TABLE sl_b14_users (id INTEGER PRIMARY KEY, phone VARCHAR(20))");
            try {
                System.out.println("===== [B14-旁路] includeTables=user_info，SC_WITHOUT_DATABASE_PLUGIN=postgresql =====");
                crawlWithTableFilter(loader, config, "postgresql");

                System.out.println("===== [B14-插件] 同样的 includeTables=user_info，不旁路（走 SchemaCrawler 插件路径） =====");
                crawlWithTableFilter(loader, config, null);
            } finally {
                clean(st);
                st.close();
            }
        }
    }

    /** 带 includeTables 限制的 SchemaCrawler 采集，pluginBypass 为 null 时不设置旁路属性。 */
    private void crawlWithTableFilter(JdbcDriverLoader loader, DatabaseConnectionInfo config, String pluginBypass) throws Exception {
        try (ConnectionProvider provider = loader.connect(config)) {
            String previous = System.getProperty("SC_WITHOUT_DATABASE_PLUGIN");
            try {
                if (pluginBypass != null) System.setProperty("SC_WITHOUT_DATABASE_PLUGIN", pluginBypass);
                else if (previous != null) System.clearProperty("SC_WITHOUT_DATABASE_PLUGIN");
                schemacrawler.schemacrawler.SchemaCrawlerOptions options = SchemaCrawlerOptionsBuilder.newSchemaCrawlerOptions()
                        .withLimitOptions(LimitOptionsBuilder.builder()
                                .includeTables(java.util.regex.Pattern.compile("^.*user_info.*$", java.util.regex.Pattern.CASE_INSENSITIVE))
                                .toOptions());
                Catalog catalog = SchemaCrawlerUtility.getCatalog(connectionSource(provider), options);
                System.out.println("  [SC] includeTables=^.*user_info.*$ → " + catalog.getTables().size() + " 张");
                for (Table t : catalog.getTables())
                    System.out.println("  [SC]   " + t.getSchema().getCatalogName() + "." + t.getSchema().getName() + "." + t.getName());
            } catch (Exception e) {
                System.out.println("  [SC] 采集异常: " + e.getMessage());
            } finally {
                if (previous == null) System.clearProperty("SC_WITHOUT_DATABASE_PLUGIN");
                else System.setProperty("SC_WITHOUT_DATABASE_PLUGIN", previous);
            }
        }
    }

    private static String names(List<TableInfo> tables) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < tables.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(tables.get(i).getName().getTable());
        }
        return sb.append("]").toString();
    }

    /** KingbaseES 连接配置，环境变量缺失时返回 null（Assume 跳过）。 */
    private static DatabaseConnectionInfo kingbase() {
        String password = System.getenv("SCHEMALOOM_IT_KINGBASE_PASSWORD");
        if (password == null || password.isEmpty()) return null;
        return new DatabaseConnectionInfo(DatabaseType.KINGBASE,
                env("SCHEMALOOM_IT_KINGBASE_HOST", "localhost"),
                Integer.parseInt(env("SCHEMALOOM_IT_KINGBASE_PORT", "14321")),
                env("SCHEMALOOM_IT_KINGBASE_DATABASE", "kingbase"),
                env("SCHEMALOOM_IT_KINGBASE_USER", "system"), password,
                env("SCHEMALOOM_IT_KINGBASE_DRIVER_ID", "kingbase8"), null);
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isEmpty() ? fallback : value;
    }

    /** KingbaseES 驱动默认 autoCommit=false，DDL 用独立的原生连接执行。 */
    private static Connection createRawConnection(DatabaseConnectionInfo config) throws Exception {
        java.net.URL driverUrl = new File("drivers/kingbase8-8.6.0.jar").toURI().toURL();
        URLClassLoader cl = new URLClassLoader(new java.net.URL[]{driverUrl}, KingbaseB14ProbeIntegrationTest.class.getClassLoader());
        Thread.currentThread().setContextClassLoader(cl);
        try {
            Driver driver = (Driver) cl.loadClass("com.kingbase8.Driver").newInstance();
            Properties props = new Properties();
            props.setProperty("user", config.getUsername());
            props.setProperty("password", config.getPassword());
            return driver.connect("jdbc:kingbase8://" + config.getHost() + ":" + config.getPort() + "/" + config.getDatabase(), props);
        } finally {
            Thread.currentThread().setContextClassLoader(cl.getParent());
        }
    }

    private static void clean(Statement st) {
        for (String table : new String[]{"user_info", "sl_b14_orders", "sl_b14_users"}) {
            try (PreparedStatement ps = st.getConnection().prepareStatement("DROP TABLE IF EXISTS " + table)) {
                ps.executeUpdate();
            } catch (Exception ignored) { }
        }
    }

    /** 让 SchemaCrawler 关闭连接时不影响我们自己持有的连接。 */
    private static DatabaseConnectionSource connectionSource(final ConnectionProvider provider) {
        return new DatabaseConnectionSource() {
            public Connection get() { return proxy(provider.getConnection()); }
            public boolean releaseConnection(Connection connection) { return false; }
            public void setFirstConnectionInitializer(java.util.function.Consumer<Connection> initializer) { initializer.accept(get()); }
            public void close() { }
        };
    }

    private static Connection proxy(final Connection target) {
        return (Connection) java.lang.reflect.Proxy.newProxyInstance(
                KingbaseB14ProbeIntegrationTest.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                new java.lang.reflect.InvocationHandler() {
                    public Object invoke(Object p, java.lang.reflect.Method method, Object[] args) throws Throwable {
                        if ("close".equals(method.getName())) return null;
                        try {
                            return method.invoke(target, args);
                        } catch (java.lang.reflect.InvocationTargetException e) {
                            throw e.getCause();
                        }
                    }
                });
    }
}
