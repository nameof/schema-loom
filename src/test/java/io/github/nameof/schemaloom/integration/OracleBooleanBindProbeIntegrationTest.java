package io.github.nameof.schemaloom.integration;

import io.github.nameof.schemaloom.api.DataRecord;
import io.github.nameof.schemaloom.api.EtlResult;
import io.github.nameof.schemaloom.api.FieldSchema;
import io.github.nameof.schemaloom.api.LogicalType;
import io.github.nameof.schemaloom.api.MetadataErrorPolicy;
import io.github.nameof.schemaloom.api.RecordSchema;
import io.github.nameof.schemaloom.api.TargetMode;
import io.github.nameof.schemaloom.driver.ConnectionProvider;
import io.github.nameof.schemaloom.driver.DatabaseConnectionInfo;
import io.github.nameof.schemaloom.driver.DatabaseType;
import io.github.nameof.schemaloom.driver.JdbcDriverLoader;
import io.github.nameof.schemaloom.engine.EtlTask;
import io.github.nameof.schemaloom.source.MemorySource;
import io.github.nameof.schemaloom.target.JdbcTableTarget;
import org.junit.Assume;
import org.junit.Test;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * C10 实机探针：BOOLEAN 在 Oracle 建成 {@code NUMBER(1)}，但绑定仍用 {@code Types.BOOLEAN(16)}
 * （{@code OracleDialect} 声明 supported 而非 degraded，null 绑定回落 16）。
 * 23.26 驱动 + 23ai 服务端已由 C6 实测通过；本探针验证 <b>19c 老驱动</b>是否接受
 * 对 {@code NUMBER(1)} 列执行 {@code setNull(16)} / {@code setBoolean}。
 * <p>
 * 老驱动 jar 从 {@code SCHEMALOOM_IT_ORACLE19_JAR} 指定（默认
 * {@code drivers/ojdbc8-19.33.0.0.jar}，Maven Central 下载，不注册驱动描述符），
 * 用独立 {@link URLClassLoader} 直连，绕开 {@code JdbcDriverLoader} 的版本区间校验。
 * 连接信息复用 {@code SCHEMALOOM_IT_ORACLE_*} 环境变量，缺失即跳过。
 */
public class OracleBooleanBindProbeIntegrationTest {

    private static final String PROBE_TABLE = "SL_C10_BOOL";

    /** C10 主探针：ojdbc8 19.33 直连，三组绑定逐一记录结果与 ORA 码。 */
    @Test
    public void probesBooleanBindOnOjdbc19() throws Exception {
        DatabaseConnectionInfo config = oracle();
        Assume.assumeNotNull("缺少 Oracle 连接环境变量，跳过", config);
        Path jar = Paths.get(env("SCHEMALOOM_IT_ORACLE19_JAR", "drivers/ojdbc8-19.33.0.0.jar"));
        Assume.assumeTrue("缺少老版 ojdbc jar（" + jar + "），跳过", Files.isRegularFile(jar));

        try (URLClassLoader loader = new URLClassLoader(
                new URL[]{jar.toUri().toURL()}, ClassLoader.getSystemClassLoader())) {
            Driver driver = (Driver) loader.loadClass("oracle.jdbc.OracleDriver")
                    .getDeclaredConstructor().newInstance();
            Properties props = new Properties();
            props.setProperty("user", config.getUsername());
            props.setProperty("password", config.getPassword());
            props.setProperty("oracle.jdbc.timezoneAsRegion", "false");
            String url = "jdbc:oracle:thin:@//" + config.getHost() + ":" + config.getPort()
                    + "/" + config.getDatabase();
            try (Connection connection = driver.connect(url, props)) {
                Assume.assumeNotNull("老驱动连接失败，跳过", connection);
                System.out.println("===== C10 老驱动 " + jar.getFileName() + " =====");
                System.out.println("  [META] driver=" + connection.getMetaData().getDriverVersion()
                        + " server=" + connection.getMetaData().getDatabaseProductVersion());
                runGroups(connection);
            }
        }
    }

    /** 基线对照：bundled ojdbc8 23.26 走框架加载路径，同样三组。 */
    @Test
    public void probesBooleanBindOnBundledOjdbc23() throws Exception {
        DatabaseConnectionInfo config = oracle();
        Assume.assumeNotNull("缺少 Oracle 连接环境变量，跳过", config);
        try (JdbcDriverLoader loader = new JdbcDriverLoader();
             ConnectionProvider provider = loader.connect(config);
             Connection connection = provider.getConnection()) {
            System.out.println("===== C10 基线 ojdbc 23.26 =====");
            System.out.println("  [META] driver=" + connection.getMetaData().getDriverVersion());
            runGroups(connection);
        }
    }

    /**
     * C10 修复回归：老驱动走框架完整写入路径（MemorySource → JdbcTableTarget），
     * BOOLEAN 列含 null 行。修复前 nullSqlType 回落 16，ojdbc 19c 必报 ORA-17004；
     * 修复后 Oracle BOOLEAN 声明 nullBindAs(INTEGER)，三行（true/null/false）全部落地。
     */
    @Test
    public void writesNullBooleanThroughFrameworkOnOjdbc19() throws Exception {
        DatabaseConnectionInfo config = oracle();
        Assume.assumeNotNull("缺少 Oracle 连接环境变量，跳过", config);
        Path jar = Paths.get(env("SCHEMALOOM_IT_ORACLE19_JAR", "drivers/ojdbc8-19.33.0.0.jar"));
        Assume.assumeTrue("缺少老版 ojdbc jar（" + jar + "），跳过", Files.isRegularFile(jar));

        // 临时驱动目录：老 jar + 描述符，绕开 bundled oracle23 的版本选择
        Path root = Files.createTempDirectory("sl-c10-driver");
        try {
            Files.copy(jar, root.resolve(jar.getFileName()));
            String descriptor = "id=oracle19probe\n"
                    + "databaseType=ORACLE\n"
                    + "driverClass=oracle.jdbc.OracleDriver\n"
                    + "classpath=" + jar.getFileName() + "\n"
                    + "urlPrefixes=jdbc:oracle:\n"
                    + "urlTemplate=jdbc:oracle:thin:@//${host}:${port}/${database}\n"
                    + "priority=20\n"
                    + "serverVersionRange=[12.0,27.0)\n"
                    + "driverPackages=oracle.jdbc,oracle\n"
                    + "defaultProperties=oracle.jdbc.timezoneAsRegion=false\n";
            Files.write(root.resolve("oracle19probe.properties"), descriptor.getBytes(StandardCharsets.UTF_8));
            DatabaseConnectionInfo old = new DatabaseConnectionInfo(DatabaseType.ORACLE,
                    config.getHost(), config.getPort(), config.getDatabase(),
                    config.getUsername(), config.getPassword(), "oracle19probe", null);

            RecordSchema schema = new RecordSchema(Arrays.asList(
                    FieldSchema.of("ID", LogicalType.INT32),
                    new FieldSchema("B", LogicalType.BOOLEAN, true, null, null, null)));
            List<DataRecord> rows = Arrays.asList(
                    new DataRecord(schema, Arrays.<Object>asList(1, Boolean.TRUE)),
                    new DataRecord(schema, Arrays.<Object>asList(2, null)),
                    new DataRecord(schema, Arrays.<Object>asList(3, Boolean.FALSE)));
            try (JdbcDriverLoader loader = new JdbcDriverLoader(root)) {
                EtlResult result = EtlTask.builder()
                        .source(new MemorySource(schema, rows, 10))
                        .target(new JdbcTableTarget(old, "SL_C10_ETL", loader, MetadataErrorPolicy.FAIL))
                        .targetMode(TargetMode.REPLACE).build().run();
                System.out.println("  [ETL-C10] status=" + result.getStatus()
                        + " written=" + result.getWritten() + " errors=" + result.getErrors());
                assertEquals("老驱动写 BOOLEAN null 应成功", "SUCCESS", String.valueOf(result.getStatus()));
                assertEquals("应写入 3 行", 3L, result.getWritten());

                try (ConnectionProvider provider = loader.connect(old);
                     Connection connection = provider.getConnection();
                     Statement statement = connection.createStatement();
                     ResultSet rs = statement.executeQuery("SELECT ID, B FROM SL_C10_ETL ORDER BY ID")) {
                    assertTrue(rs.next());
                    assertEquals(1, rs.getBigDecimal(2).intValue());
                    assertTrue(rs.next());
                    assertNull("null 行应落 null", rs.getObject(2));
                    assertTrue(rs.next());
                    assertEquals(0, rs.getBigDecimal(2).intValue());
                }
            }
        } finally {
            Files.deleteIfExists(root.resolve(jar.getFileName()));
            Files.deleteIfExists(root.resolve("oracle19probe.properties"));
            Files.deleteIfExists(root);
        }
    }

    /** 建探针表后依次跑三组绑定：setNull(16)、setBoolean(true/false)、setNull(4) 对照组。 */
    private static void runGroups(Connection connection) throws SQLException {
        connection.setAutoCommit(false);
        try (Statement statement = connection.createStatement()) {
            try {
                statement.execute("DROP TABLE " + PROBE_TABLE);
            } catch (SQLException e) {
                System.out.println("  [SETUP] 删旧表：" + e.getMessage().trim());
            }
            statement.execute("CREATE TABLE " + PROBE_TABLE + " (id NUMBER(10), b NUMBER(1))");
        }
        String insert = "INSERT INTO " + PROBE_TABLE + " (id, b) VALUES (?, ?)";

        report(connection, insert, "组1 setNull(Types.BOOLEAN=16)", ps -> {
            ps.setInt(1, 1);
            ps.setNull(2, Types.BOOLEAN);
        });
        report(connection, insert, "组2a setBoolean(true)", ps -> {
            ps.setInt(1, 2);
            ps.setBoolean(2, true);
        });
        report(connection, insert, "组2b setBoolean(false)", ps -> {
            ps.setInt(1, 3);
            ps.setBoolean(2, false);
        });
        report(connection, insert, "组3 setNull(Types.INTEGER=4) 对照", ps -> {
            ps.setInt(1, 4);
            ps.setNull(2, Types.INTEGER);
        });
        connection.commit();

        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT id, b FROM " + PROBE_TABLE + " ORDER BY id")) {
            while (rs.next())
                System.out.println("  [READ] id=" + rs.getInt(1)
                        + " b=" + rs.getObject(2)
                        + " wasNull=" + rs.wasNull());
        }
    }

    /** 绑定 + 执行都在捕获范围内：老驱动可能在 setNull/setBoolean 当场就拒绝类型码。 */
    private static void report(Connection connection, String sql, String label, Binder binder) {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            binder.bind(ps);
            int rows = ps.executeUpdate();
            System.out.println("  [OK] " + label + " -> " + rows + " 行");
        } catch (SQLException e) {
            System.out.println("  [FAIL] " + label + " -> SQLState=" + e.getSQLState()
                    + " errorCode=" + e.getErrorCode() + " " + e.getMessage().trim());
        }
    }

    private interface Binder {
        void bind(PreparedStatement ps) throws SQLException;
    }

    /** Oracle 连接配置，任一必需环境变量缺失时返回 null。 */
    private static DatabaseConnectionInfo oracle() {
        String user = env("SCHEMALOOM_IT_ORACLE_USER", null);
        String password = env("SCHEMALOOM_IT_ORACLE_PASSWORD", null);
        if (user == null || password == null) return null;
        return new DatabaseConnectionInfo(DatabaseType.ORACLE,
                env("SCHEMALOOM_IT_ORACLE_HOST", "localhost"),
                Integer.parseInt(env("SCHEMALOOM_IT_ORACLE_PORT", "1521")),
                env("SCHEMALOOM_IT_ORACLE_DATABASE", "FREEPDB1"),
                user, password,
                env("SCHEMALOOM_IT_ORACLE_DRIVER_ID", "oracle23"), null);
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isEmpty() ? fallback : value;
    }
}