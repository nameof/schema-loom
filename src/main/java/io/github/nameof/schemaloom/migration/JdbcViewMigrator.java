package io.github.nameof.schemaloom.migration;

import cn.hutool.core.io.IoUtil;

import io.github.nameof.schemaloom.api.SchemaLoomException;
import io.github.nameof.schemaloom.dialect.*;
import io.github.nameof.schemaloom.driver.*;
import io.github.nameof.schemaloom.execution.JdbcExecutionAdapter;
import io.github.nameof.schemaloom.metadata.*;
import io.github.nameof.schemaloom.internal.LoggingSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * Copies a view definition after its referenced target tables have been migrated.
 * Native view SQL is only safe to copy between identical database types.
 */
final class JdbcViewMigrator {
    private static final Logger log = LoggerFactory.getLogger(JdbcViewMigrator.class);
    private final DatabaseConnectionInfo source;
    private final DatabaseConnectionInfo target;
    private final JdbcDriverLoader loader;
    private final boolean createLoader;

    JdbcViewMigrator(DatabaseConnectionInfo source, DatabaseConnectionInfo target) {
        this(source, target, null, true);
    }

    JdbcViewMigrator(DatabaseConnectionInfo source, DatabaseConnectionInfo target, JdbcDriverLoader loader) {
        this(source, target, loader, false);
    }

    private JdbcViewMigrator(DatabaseConnectionInfo source, DatabaseConnectionInfo target, JdbcDriverLoader loader, boolean createLoader) {
        if (source == null || target == null) throw new IllegalArgumentException("source and target are required");
        if (!createLoader && loader == null) throw new IllegalArgumentException("jdbc driver loader is required");
        this.source = source;
        this.target = target;
        this.loader = loader;
        this.createLoader = createLoader;
    }

    /**
     * Creates {@code targetView} from {@code sourceView}; an existing target object is never replaced.
     * Failures are reported through {@link SchemaLoomException}.
     */
    void migrate(String sourceView, String targetView) {
        if (source.getDatabaseType() != target.getDatabaseType())
            throw new SchemaLoomException("native view migration requires identical source and target database types");
        if (!sameNativeNamespace())
            throw new SchemaLoomException("native view migration requires matching source and target namespaces; "
                    + "rewrite the view definition explicitly for a different database or schema");

        ConnectionProvider sourceProvider = null;
        ConnectionProvider targetProvider = null;
        JdbcDriverLoader activeLoader = createLoader ? new JdbcDriverLoader() : loader;
        try {
            sourceProvider = JdbcConnectionFactory.open(source, activeLoader);
            targetProvider = JdbcConnectionFactory.open(target, activeLoader);
            QualifiedTableName sourceName = source.table(sourceView);
            QualifiedTableName targetName = target.table(targetView);
            TableInfo sourceInfo = new DatabaseMetadataService().getTable(sourceProvider,
                    MetadataQuery.fromConnectionInfo(source, sourceName));
            if (!sourceInfo.isView()) throw new SchemaLoomException("source object is not a view: " + sourceView);

            DatabaseMetadataService metadata = new DatabaseMetadataService();
            // 按精确表名判存在：listTables 的表名模式里 _ 是单字符通配，非空判断会把 userXinfo 这类同族表
            // 当成目标已存在，从而误报「target object already exists」
            if (metadata.findTable(targetProvider, MetadataQuery.fromConnectionInfo(target, targetName)) != null)
                throw new SchemaLoomException("target object already exists: " + targetView);

            DatabaseDialect dialect = new DialectRegistry().get(source.getDatabaseType());
            String definition = readDefinition(new JdbcExecutionAdapter(sourceProvider), dialect.viewDefinitionQuery(source, sourceName));
            log.debug("视图定义已读取 runId={} sourceView={}", LoggingSupport.currentRunId(), sourceView);
            new JdbcExecutionAdapter(targetProvider).execute("create target view",
                    dialect.createViewSql(dialect.quote(targetName), definition));
            log.debug("目标视图已创建 runId={} targetView={}", LoggingSupport.currentRunId(), targetView);
        } finally {
            closeQuietly(targetProvider);
            closeQuietly(sourceProvider);
            if (createLoader) closeQuietly(activeLoader);
        }
    }

    /** 关闭单个资源并忽略关闭异常，仅记录告警，避免一个资源关闭失败导致后续资源泄漏。 */
    static void closeQuietly(AutoCloseable resource) {
        if (resource == null) return;
        try {
            resource.close();
        } catch (Exception e) {
            log.warn("关闭 JDBC 资源失败，已继续释放其余资源 runId={}", LoggingSupport.currentRunId(), e);
        }
    }

    private String readDefinition(JdbcExecutionAdapter execution, ViewDefinitionQuery query) {
        return execution.query("read view definition", query.getSql(), query.getParameters(), 0, null,
                new JdbcExecutionAdapter.ResultSetHandler<String>() {
                    public String extractData(ResultSet result) throws SQLException {
                        if (!result.next())
                            throw new SchemaLoomException("view definition is unavailable; verify metadata permissions");
                        java.io.Reader reader = result.getCharacterStream(1);
                        if (reader == null)
                            throw new SchemaLoomException("view definition is unavailable; verify metadata permissions");
                        try {
                            String definition = IoUtil.read(reader);
                            if (definition == null || definition.trim().isEmpty())
                                throw new SchemaLoomException("view definition is unavailable; verify metadata permissions");
                            return definition.trim();
                        } finally {
                            IoUtil.close(reader);
                        }
                    }
                });
    }

    private boolean sameNativeNamespace() {
        if (source.getDatabaseType() == DatabaseType.ORACLE)
            return equalsIgnoreCase(source.getSchema(), target.getSchema());
        String sourceCatalog = source.getCatalog() == null ? source.getDatabase() : source.getCatalog();
        String targetCatalog = target.getCatalog() == null ? target.getDatabase() : target.getCatalog();
        return equalsIgnoreCase(sourceCatalog, targetCatalog)
                && equalsIgnoreCase(source.getSchema(), target.getSchema());
    }

    private boolean equalsIgnoreCase(String left, String right) {
        return left == null ? right == null : right != null && left.equalsIgnoreCase(right);
    }
}
