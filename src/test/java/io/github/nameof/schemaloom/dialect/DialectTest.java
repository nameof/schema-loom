package io.github.nameof.schemaloom.dialect;

import io.github.nameof.schemaloom.api.*;
import io.github.nameof.schemaloom.driver.DatabaseType;
import io.github.nameof.schemaloom.metadata.*;

import java.util.*;
import java.sql.Types;

import org.junit.Test;

import static org.junit.Assert.*;

public class DialectTest {
    @Test
    public void quotesAndCreatesPrimaryKey() {
        RecordSchema s = new RecordSchema(Arrays.asList(new FieldSchema("id", LogicalType.INT32, false, null, null, null)));
        assertEquals("`we``ird`", new DialectRegistry().get(DatabaseType.MYSQL).quote("we`ird"));
        assertEquals("`shop`.`sales`.`orders`", new DialectRegistry().get(DatabaseType.MYSQL)
                .quote(new QualifiedTableName("shop", "sales", "orders")));
        TableInfo table = new TableInfo(new QualifiedTableName(null, null, "t"), false, "TABLE",
                Collections.singletonList(new ColumnInfo("id", "INT", null, LogicalType.INT32,
                        Types.INTEGER, 1, false, null, null, null)),
                new PrimaryKeyInfo(null, Collections.singletonList("id")),
                Collections.<IndexInfo>emptyList(), Collections.<ForeignKeyInfo>emptyList(),
                Collections.<ConstraintInfo>emptyList(), null);
        assertTrue(new DialectRegistry().get(DatabaseType.SQL_SERVER).createTableSql("\"t\"", table).contains("PRIMARY KEY"));
    }

    @Test
    public void declaresEveryLogicalTypeCapability() {
        DialectRegistry registry = new DialectRegistry();
        for (DatabaseType database : DatabaseType.values())
            for (LogicalType type : LogicalType.values())
                assertNotNull(registry.get(database).mapping(type));
    }

    @Test
    public void mappingResolvesFieldSpecificDdlType() {
        DialectRegistry registry = new DialectRegistry();
        FieldSchema string = new FieldSchema("name", LogicalType.STRING, true, 100, null, null);
        FieldSchema decimal = new FieldSchema("amount", LogicalType.DECIMAL, true, null, 12, 2);

        assertEquals("VARCHAR(100)", registry.get(DatabaseType.MYSQL)
                .mapping(LogicalType.STRING).getDdlType(string));
        assertEquals("DECIMAL(12,2)", registry.get(DatabaseType.SQL_SERVER)
                .mapping(LogicalType.DECIMAL).getDdlType(decimal));
        assertEquals("BYTEA", registry.get(DatabaseType.POSTGRESQL).mapping(LogicalType.BINARY).getDdlType(FieldSchema.of("payload", LogicalType.BINARY)));
        assertEquals("BYTEA", registry.get(DatabaseType.KINGBASE).mapping(LogicalType.BINARY).getDdlType(FieldSchema.of("payload", LogicalType.BINARY)));
        assertEquals("BLOB", registry.get(DatabaseType.DB2).mapping(LogicalType.BINARY).getDdlType(FieldSchema.of("payload", LogicalType.BINARY)));
        assertEquals("DOUBLE", registry.get(DatabaseType.DB2).mapping(LogicalType.FLOAT64).getDdlType(FieldSchema.of("v", LogicalType.FLOAT64)));
        assertEquals("TIMESTAMP WITH TIME ZONE", registry.get(DatabaseType.ORACLE)
                .mapping(LogicalType.OFFSET_TIME).getDdlType(FieldSchema.of("time", LogicalType.OFFSET_TIME)));
    }

    @Test
    public void createsNativeViewDdl() {
        DatabaseDialect dialect = new DialectRegistry().get(DatabaseType.MYSQL);
        assertEquals("CREATE VIEW `v` AS SELECT 1", dialect.createViewSql("`v`", "SELECT 1"));
        assertEquals("DROP VIEW `v`", dialect.dropViewSql("`v`"));
    }

    @Test
    public void createsNativeRenameTableDdl() {
        DialectRegistry registry = new DialectRegistry();
        assertEquals("ALTER TABLE `old` RENAME TO `new`",
                registry.get(DatabaseType.MYSQL).renameTableSql("`old`", "`new`"));
        assertEquals("ALTER TABLE `old` RENAME TO `new`",
                registry.get(DatabaseType.GBASE).renameTableSql("`old`", "`new`"));
        assertEquals("ALTER TABLE \"old\" RENAME TO \"new\"",
                registry.get(DatabaseType.ORACLE).renameTableSql("\"old\"", "\"new\""));
        assertEquals("RENAME TABLE \"old\" TO \"new\"",
                registry.get(DatabaseType.DB2).renameTableSql("\"old\"", "\"new\""));
        assertEquals("EXEC sp_rename N'\"old\"', N'new'",
                registry.get(DatabaseType.SQL_SERVER).renameTableSql("\"old\"", "\"new\""));
    }

    @Test
    public void migratesSafeDefaultsAndDialectAliases() {
        FieldSchema created = new FieldSchema("created", LogicalType.TIMESTAMP, true, null, null, null);
        FieldSchema active = new FieldSchema("active", LogicalType.BOOLEAN, false, null, null, null);
        TableInfo source = new TableInfo(new QualifiedTableName(null, null, "source"), false, "TABLE", Arrays.asList(
                new ColumnInfo("created", "TIMESTAMP", null, LogicalType.TIMESTAMP, Types.TIMESTAMP, 1, true, null, null, null, "SYSDATE", null, false, false),
                new ColumnInfo("active", "BOOLEAN", null, LogicalType.BOOLEAN, Types.BOOLEAN, 2, false, null, null, null, "TRUE", null, false, false)),
                null, Collections.<io.github.nameof.schemaloom.metadata.IndexInfo>emptyList(),
                Collections.<io.github.nameof.schemaloom.metadata.ForeignKeyInfo>emptyList(),
                Collections.<io.github.nameof.schemaloom.metadata.ConstraintInfo>emptyList(), null);
        String oracle = new DialectRegistry().get(DatabaseType.ORACLE).createTableSql("\"t\"", source);
        assertTrue(oracle.contains("DEFAULT CURRENT_TIMESTAMP"));
        assertTrue(oracle.contains("DEFAULT 1"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsUnsafeDefaultExpression() {
        ColumnInfo column = new ColumnInfo("x", "INT", null, LogicalType.INT32, Types.INTEGER, 1, true, null, null, null,
                "other_column", null, false, false);
        TableInfo source = new TableInfo(new QualifiedTableName(null, null, "source"), false, "TABLE",
                Collections.singletonList(column), null, Collections.<io.github.nameof.schemaloom.metadata.IndexInfo>emptyList(),
                Collections.<io.github.nameof.schemaloom.metadata.ForeignKeyInfo>emptyList(),
                Collections.<io.github.nameof.schemaloom.metadata.ConstraintInfo>emptyList(), null);
        new DialectRegistry().get(DatabaseType.MYSQL).createTableSql("`t`", source);
    }

    @Test
    public void quotesUnquotedStringDefaultFromJdbcMetadata() {
        ColumnInfo column = new ColumnInfo("remark", "VARCHAR", null, LogicalType.STRING, Types.VARCHAR, 1, true, 32, null, null,
                "remarksssss", null, false, false);
        TableInfo source = new TableInfo(new QualifiedTableName(null, null, "source"), false, "TABLE",
                Collections.singletonList(column), null, Collections.<io.github.nameof.schemaloom.metadata.IndexInfo>emptyList(),
                Collections.<io.github.nameof.schemaloom.metadata.ForeignKeyInfo>emptyList(),
                Collections.<io.github.nameof.schemaloom.metadata.ConstraintInfo>emptyList(), null);
        assertTrue(new DialectRegistry().get(DatabaseType.MYSQL).createTableSql("`t`", source)
                .contains("DEFAULT 'remarksssss'"));
    }

    @Test
    public void rendersIdentityAndGeneratedColumnsPerDialect() {
        List<FieldSchema> fields = Arrays.asList(
                new FieldSchema("id", LogicalType.INT32, false, null, null, null),
                new FieldSchema("total", LogicalType.INT32, true, null, null, null));
        List<ColumnInfo> columns = Arrays.asList(
                new ColumnInfo("id", "INT", null, LogicalType.INT32, Types.INTEGER, 1, false, null, null, null, null, null, true, false),
                new ColumnInfo("total", "INT", null, LogicalType.INT32, Types.INTEGER, 2, true, null, null, null, null, "(id + 1)", false, true));
        TableInfo source = new TableInfo(new QualifiedTableName(null, null, "source"), false, "TABLE",
                columns, new PrimaryKeyInfo(null, Collections.singletonList("id")),
                Collections.<io.github.nameof.schemaloom.metadata.IndexInfo>emptyList(),
                Collections.<io.github.nameof.schemaloom.metadata.ForeignKeyInfo>emptyList(),
                Collections.<io.github.nameof.schemaloom.metadata.ConstraintInfo>emptyList(), null);
        assertTrue(new DialectRegistry().get(DatabaseType.MYSQL).createTableSql("`t`", source).contains("AUTO_INCREMENT"));
        assertTrue(new DialectRegistry().get(DatabaseType.ORACLE).createTableSql("\"t\"", source).contains("GENERATED BY DEFAULT AS IDENTITY"));
        assertTrue(new DialectRegistry().get(DatabaseType.DB2).createTableSql("\"t\"", source).contains("GENERATED BY DEFAULT AS IDENTITY"));
        assertTrue(new DialectRegistry().get(DatabaseType.SQL_SERVER).createTableSql("\"t\"", source).contains("IDENTITY(1,1)"));
        assertTrue(new DialectRegistry().get(DatabaseType.DM).createTableSql("\"t\"", source).contains("IDENTITY(1,1)"));
        assertTrue(new DialectRegistry().get(DatabaseType.KINGBASE).createTableSql("\"t\"", source).contains("GENERATED BY DEFAULT AS IDENTITY"));
        assertTrue(new DialectRegistry().get(DatabaseType.MYSQL).createTableSql("`t`", source).contains("GENERATED ALWAYS AS (id + 1)"));
        assertTrue(new DialectRegistry().get(DatabaseType.DB2).createTableSql("`t`", source).contains("GENERATED ALWAYS AS (id + 1)"));
        assertTrue(new DialectRegistry().get(DatabaseType.DM).createTableSql("\"t\"", source).contains("GENERATED ALWAYS AS (id + 1)"));
        // GBase 8a 不支持生成列：迁移含生成列的表时显式失败，避免产出无法执行的 DDL
        try {
            new DialectRegistry().get(DatabaseType.GBASE).createTableSql("`t`", source);
            fail("GBase 8a 不支持生成列，应当抛出异常");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("不支持生成列"));
        }
        // 不含生成列时，GBase 正常渲染自增列与主键
        List<ColumnInfo> plainColumns = Collections.singletonList(
                new ColumnInfo("id", "INT", null, LogicalType.INT32, Types.INTEGER, 1, false, null, null, null, null, null, true, false));
        TableInfo plain = new TableInfo(new QualifiedTableName(null, null, "plain"), false, "TABLE",
                plainColumns, new PrimaryKeyInfo(null, Collections.singletonList("id")),
                Collections.<io.github.nameof.schemaloom.metadata.IndexInfo>emptyList(),
                Collections.<io.github.nameof.schemaloom.metadata.ForeignKeyInfo>emptyList(),
                Collections.<io.github.nameof.schemaloom.metadata.ConstraintInfo>emptyList(), null);
        assertEquals("CREATE TABLE `t` (`id` INT AUTO_INCREMENT NOT NULL, PRIMARY KEY (`id`))",
                new DialectRegistry().get(DatabaseType.GBASE).createTableSql("`t`", plain));
        String sqlServer = new DialectRegistry().get(DatabaseType.SQL_SERVER).createTableSql("\"t\"", source);
        assertTrue(sqlServer.contains("\"total\" AS (id + 1)"));
        assertFalse(sqlServer.contains("\"total\" INT AS"));
        assertEquals("SET IDENTITY_INSERT \"t\" ON", new DialectRegistry().get(DatabaseType.SQL_SERVER).identityInsertOnSql("\"t\""));
        assertEquals("SET IDENTITY_INSERT \"t\" OFF", new DialectRegistry().get(DatabaseType.SQL_SERVER).identityInsertOffSql("\"t\""));
    }

    @Test
    public void rendersOrderedNormalAndUniqueIndexes() {
        List<io.github.nameof.schemaloom.metadata.IndexInfo> indexes = Arrays.asList(
                new io.github.nameof.schemaloom.metadata.IndexInfo("ix_normal", false, Arrays.asList("last_name", "first_name")),
                new io.github.nameof.schemaloom.metadata.IndexInfo("ux_email", true, Collections.singletonList("email")));
        List<ColumnInfo> columns = Arrays.asList(
                new ColumnInfo("last_name", "VARCHAR", null, LogicalType.STRING, Types.VARCHAR, 1, true, null, null, null),
                new ColumnInfo("first_name", "VARCHAR", null, LogicalType.STRING, Types.VARCHAR, 2, true, null, null, null),
                new ColumnInfo("email", "VARCHAR", null, LogicalType.STRING, Types.VARCHAR, 3, true, null, null, null));
        TableInfo source = new TableInfo(new QualifiedTableName(null, null, "source"), false, columns, null, indexes, null);
        List<String> sql = new DialectRegistry().get(DatabaseType.MYSQL).indexSql("`t`", indexes);
        assertTrue(sql.get(0).contains("INDEX `ix_normal` ON `t` (`last_name`, `first_name`)") );
        assertTrue(sql.get(1).contains("UNIQUE INDEX `ux_email`") );
    }
    @Test
    public void quotesQualifiedAndReservedIdentifiersForEveryDialect() {
        DialectRegistry registry = new DialectRegistry();
        for (DatabaseType type : DatabaseType.values()) {
            DatabaseDialect dialect = registry.get(type);
            String quote = (type == DatabaseType.MYSQL || type == DatabaseType.MARIADB || type == DatabaseType.GBASE) ? "`" : "\"";
            // quote 一律原样保留大小写：元数据读到的标识符就是库里的实际存储名，
            // 改写会让已存在的加引号小写对象找不到（DB2 / 达梦实测如此）。
            // 「新建对象沿用大写」由 DatabaseConnectionInfo#table 的输入层规范化负责。
            assertEquals(quote + "select" + quote, dialect.quote("select"));
            assertEquals(quote + "cat" + quote + "." + quote + "app" + quote + "." + quote + "order" + quote,
                    dialect.quote(new QualifiedTableName("cat", "app", "order")));
            assertEquals(quote + "a" + quote + quote + "b" + quote, dialect.quote("a" + quote + "b"));
            assertEquals("DROP TABLE " + quote + "order" + quote, dialect.dropTableSql(dialect.quote("order")));
        }
    }

    @Test
    public void quotesCatalogOnlyTableNamesAccordingToDialectSemantics() {
        DialectRegistry registry = new DialectRegistry();
        // MySQL 系「库即 schema」，只有 catalog 时两段名就是 库.表，语义正确
        assertEquals("`sl_source`.`user_info`", registry.get(DatabaseType.MYSQL)
                .quote(new QualifiedTableName("sl_source", null, "user_info")));
        assertEquals("`sl_source`.`user_info`", registry.get(DatabaseType.MARIADB)
                .quote(new QualifiedTableName("sl_source", null, "user_info")));
        // SQL Server 是三级别命名，只给库时两段名会被当成 schema.table（实测报「对象不存在」），
        // 必须写成 T-SQL 的空模式段形态 库..表
        assertEquals("\"sl_source\"..\"user_info\"", registry.get(DatabaseType.SQL_SERVER)
                .quote(new QualifiedTableName("sl_source", null, "user_info")));
        // 有 schema 时仍是完整三段名
        assertEquals("\"sl_source\".\"dbo\".\"user_info\"", registry.get(DatabaseType.SQL_SERVER)
                .quote(new QualifiedTableName("sl_source", "dbo", "user_info")));
    }

    @Test
    public void renamesAndCommentsCatalogOnlySqlServerTables() {
        DialectRegistry registry = new DialectRegistry();
        // 库..表 形态下 sp_rename 的对象名只能留表名：sp_rename 不接受带库的三段名
        assertEquals("EXEC sp_rename N'\"user_info\"', N'user_info_bak'",
                registry.get(DatabaseType.SQL_SERVER).renameTableSql("\"sl_source\"..\"user_info\"", "\"sl_target\"..\"user_info_bak\""));
        TableInfo source = new TableInfo(new QualifiedTableName(null, null, "user_info"), false, "TABLE",
                Collections.singletonList(new ColumnInfo("id", "INT", "主键", LogicalType.INT32,
                        Types.INTEGER, 1, false, null, null, null)),
                null, Collections.<IndexInfo>emptyList(), Collections.<ForeignKeyInfo>emptyList(),
                Collections.<ConstraintInfo>emptyList(), "用户表");
        List<String> sql = registry.get(DatabaseType.SQL_SERVER).commentSql("\"sl_source\"..\"user_info\"", source);
        // 空模式段时扩展属性必须落到 dbo，sp_addextendedproperty 不接受空架构名
        assertTrue(sql.get(0).contains("@level0name=N'dbo'"));
        assertTrue(sql.get(0).contains("@level1name=N'user_info'"));
    }

    @Test
    public void renamesQualifiedTablesAccordingToDatabaseSyntax() {
        DialectRegistry registry = new DialectRegistry();
        assertEquals("ALTER TABLE \"public\".\"old\" RENAME TO \"new\"",
                registry.get(DatabaseType.POSTGRESQL).renameTableSql("\"public\".\"old\"", "\"public\".\"new\""));
        // DB2 / DM 的 rename 必须与 quote() 保持同一套大小写约定（quote() 不再改写大小写）
        assertEquals("RENAME TABLE \"DB2SCHEMA\".\"old\" TO \"new\"",
                registry.get(DatabaseType.DB2).renameTableSql("\"DB2SCHEMA\".\"old\"", "\"DB2SCHEMA\".\"new\""));
        // Oracle / DM 的 TO 子句不接受 schema 限定名：JdbcTableTarget 传入的正是 quote() 后的全限定名，
        // 带限定会报 ORA-14047（26ai 实测），这里必须断言限定入参下的输出
        assertEquals("ALTER TABLE \"SL_TARGET\".\"USER_INFO\" RENAME TO \"USER_INFO_old\"",
                registry.get(DatabaseType.ORACLE).renameTableSql("\"SL_TARGET\".\"USER_INFO\"", "\"SL_TARGET\".\"USER_INFO_old\""));
        assertEquals("ALTER TABLE \"OLD\" RENAME TO \"NEW\"",
                registry.get(DatabaseType.ORACLE).renameTableSql("\"OLD\"", "\"NEW\""));
        assertEquals("ALTER TABLE \"SL_TARGET\".\"old\" RENAME TO \"new\"",
                registry.get(DatabaseType.DM).renameTableSql("\"SL_TARGET\".\"old\"", "\"SL_TARGET\".\"new\""));
        assertEquals("EXEC sp_rename N'\"dbo\".\"old\"', N'new'",
                registry.get(DatabaseType.SQL_SERVER).renameTableSql("\"dbo\".\"old\"", "\"dbo\".\"new\""));
        assertEquals("ALTER TABLE \"public\".\"old\" RENAME TO \"new\"",
                registry.get(DatabaseType.KINGBASE).renameTableSql("\"public\".\"old\"", "\"public\".\"new\""));
    }

    @Test
    public void stripsOnlyTheTrailingIdentifierAndIgnoresDotsInsideQuotes() {
        DialectRegistry registry = new DialectRegistry();
        // 表名里本身带点号时不能被切错（旧实现达梦用 lastIndexOf('.')，会切在引号内的点上）
        assertEquals("ALTER TABLE \"a.b\".\"old\" RENAME TO \"c.d\"",
                registry.get(DatabaseType.ORACLE).renameTableSql("\"a.b\".\"old\"", "\"a.b\".\"c.d\""));
        assertEquals("ALTER TABLE old RENAME TO new",
                registry.get(DatabaseType.ORACLE).renameTableSql("old", "new"));
    }

    @Test
    public void mapsStringDecimalAndBinaryBoundaries() {
        DialectRegistry registry = new DialectRegistry();
        FieldSchema shortText = new FieldSchema("v", LogicalType.STRING, true, 255, null, null);
        FieldSchema longText = new FieldSchema("v", LogicalType.STRING, true, 256, null, null);
        FieldSchema decimal = new FieldSchema("v", LogicalType.DECIMAL, true, null, 12, 2);
        FieldSchema binary = new FieldSchema("v", LogicalType.BINARY, true, 8000, null, null);
        assertEquals("VARCHAR(255)", registry.get(DatabaseType.MYSQL).mapping(LogicalType.STRING).getDdlType(shortText));
        assertEquals("TEXT", registry.get(DatabaseType.MYSQL).mapping(LogicalType.STRING).getDdlType(longText));
        // GBase 8a 不支持 LONGTEXT，超长文本统一使用 TEXT
        FieldSchema veryLongText = new FieldSchema("v", LogicalType.STRING, true, 100000, null, null);
        assertEquals("TEXT", registry.get(DatabaseType.GBASE).mapping(LogicalType.STRING).getDdlType(veryLongText));
        assertEquals("VARCHAR(256)", registry.get(DatabaseType.POSTGRESQL).mapping(LogicalType.STRING).getDdlType(longText));
        assertEquals("VARCHAR(256)", registry.get(DatabaseType.KINGBASE).mapping(LogicalType.STRING).getDdlType(longText));
        assertEquals("VARCHAR(256)", registry.get(DatabaseType.DB2).mapping(LogicalType.STRING).getDdlType(longText));
        assertEquals("VARCHAR(256)", registry.get(DatabaseType.DM).mapping(LogicalType.STRING).getDdlType(longText));
        assertEquals("NVARCHAR(256)", registry.get(DatabaseType.SQL_SERVER).mapping(LogicalType.STRING).getDdlType(longText));
        assertEquals("VARCHAR2(256)", registry.get(DatabaseType.ORACLE).mapping(LogicalType.STRING).getDdlType(longText));
        assertEquals("VARBINARY(8000)", registry.get(DatabaseType.SQL_SERVER).mapping(LogicalType.BINARY).getDdlType(binary));
        assertEquals("DECIMAL(12,2)", registry.get(DatabaseType.MYSQL).mapping(LogicalType.DECIMAL).getDdlType(decimal));
        assertEquals("DECIMAL(12,2)", registry.get(DatabaseType.GBASE).mapping(LogicalType.DECIMAL).getDdlType(decimal));
        // GBase 8a DECIMAL 精度上限 38
        FieldSchema highPrecisionDecimal = new FieldSchema("v", LogicalType.DECIMAL, true, null, 50, 2);
        assertEquals("DECIMAL(38,2)", registry.get(DatabaseType.GBASE).mapping(LogicalType.DECIMAL).getDdlType(highPrecisionDecimal));
        assertEquals("DECIMAL(12,2)", registry.get(DatabaseType.DB2).mapping(LogicalType.DECIMAL).getDdlType(decimal));
        assertEquals("DECIMAL(12,2)", registry.get(DatabaseType.DM).mapping(LogicalType.DECIMAL).getDdlType(decimal));
        assertEquals("NUMERIC(12,2)", registry.get(DatabaseType.POSTGRESQL).mapping(LogicalType.DECIMAL).getDdlType(decimal));
        assertEquals("NUMERIC(12,2)", registry.get(DatabaseType.KINGBASE).mapping(LogicalType.DECIMAL).getDdlType(decimal));
        assertEquals("NUMBER(12,2)", registry.get(DatabaseType.ORACLE).mapping(LogicalType.DECIMAL).getDdlType(decimal));
    }

    @Test
    public void bindsViewNamespaceAsParameters() {
        DialectRegistry registry = new DialectRegistry();
        io.github.nameof.schemaloom.driver.DatabaseConnectionInfo mysql =
                new io.github.nameof.schemaloom.driver.DatabaseConnectionInfo(DatabaseType.MYSQL, "host", 3306, "shop", "user", "password");
        ViewDefinitionQuery mySqlQuery = registry.get(DatabaseType.MYSQL).viewDefinitionQuery(mysql,
                new QualifiedTableName(null, null, "orders_view"));
        assertEquals(Arrays.<Object>asList("shop", "orders_view"), mySqlQuery.getParameters());
        assertTrue(mySqlQuery.getSql().contains("TABLE_SCHEMA = ?"));

        io.github.nameof.schemaloom.driver.DatabaseConnectionInfo gbase =
                new io.github.nameof.schemaloom.driver.DatabaseConnectionInfo(DatabaseType.GBASE, "host", 5258, "shop", "user", "password");
        ViewDefinitionQuery gbaseQuery = registry.get(DatabaseType.GBASE).viewDefinitionQuery(gbase,
                new QualifiedTableName(null, null, "orders_view"));
        assertEquals(Arrays.<Object>asList("shop", "orders_view"), gbaseQuery.getParameters());
        assertTrue(gbaseQuery.getSql().contains("TABLE_SCHEMA = ?"));

        io.github.nameof.schemaloom.driver.DatabaseConnectionInfo postgresql =
                new io.github.nameof.schemaloom.driver.DatabaseConnectionInfo(DatabaseType.POSTGRESQL, "host", 5432, "db", "user", "password");
        assertEquals(Collections.<Object>singletonList("public.orders_view"), registry.get(DatabaseType.POSTGRESQL)
                .viewDefinitionQuery(postgresql, new QualifiedTableName(null, null, "orders_view")).getParameters());

        io.github.nameof.schemaloom.driver.DatabaseConnectionInfo oracle =
                new io.github.nameof.schemaloom.driver.DatabaseConnectionInfo(DatabaseType.ORACLE, "host", 1521,
                        "db", null, "APP", "APP", "password", null, null);
        // 视图名与 owner 按入参原样使用（B5/B15 分层：大写化由输入层 normalizeIdentifier 负责），不再在方言层改写大小写
        assertEquals(Arrays.<Object>asList("APP", "orders_view"), registry.get(DatabaseType.ORACLE)
                .viewDefinitionQuery(oracle, new QualifiedTableName(null, null, "orders_view")).getParameters());
        ViewDefinitionQuery sqlServerQuery = registry.get(DatabaseType.SQL_SERVER)
                .viewDefinitionQuery(oracle, new QualifiedTableName(null, "dbo", "orders_view"));
        assertEquals(Collections.<Object>singletonList("dbo.orders_view"), sqlServerQuery.getParameters());
        assertTrue(sqlServerQuery.getSql().contains("SUBSTRING(definition"));
        assertTrue(sqlServerQuery.getSql().contains("CHARINDEX(' AS ', UPPER(definition))"));
        // CHARINDEX 落空时必须返回 NULL，不能截出一段错位的视图定义
        assertTrue(sqlServerQuery.getSql().contains("CASE WHEN CHARINDEX(' AS ', UPPER(definition)) > 0"));
        assertTrue(sqlServerQuery.getSql().contains(" THEN SUBSTRING(definition, CHARINDEX(' AS ', UPPER(definition)) + 4, LEN(definition)) END"));

        io.github.nameof.schemaloom.driver.DatabaseConnectionInfo db2 =
                new io.github.nameof.schemaloom.driver.DatabaseConnectionInfo(DatabaseType.DB2, "host", 50000,
                        "BLUDB", null, "MYSCHEMA", "user", "password", null, null);
        ViewDefinitionQuery db2Query = registry.get(DatabaseType.DB2)
                .viewDefinitionQuery(db2, new QualifiedTableName(null, null, "ORDERS_VIEW"));
        assertEquals(Arrays.<Object>asList("MYSCHEMA", "ORDERS_VIEW"), db2Query.getParameters());
        assertTrue(db2Query.getSql().contains("SYSCAT.VIEWS"));

        io.github.nameof.schemaloom.driver.DatabaseConnectionInfo dm =
                new io.github.nameof.schemaloom.driver.DatabaseConnectionInfo(DatabaseType.DM, "host", 5236,
                        "DAMENG", null, "SCHEMALOOM", "SYSDBA", "password", null, null);
        ViewDefinitionQuery dmQuery = registry.get(DatabaseType.DM)
                .viewDefinitionQuery(dm, new QualifiedTableName(null, null, "ORDERS_VIEW"));
        assertEquals(Arrays.<Object>asList("SCHEMALOOM", "ORDERS_VIEW"), dmQuery.getParameters());
        assertTrue(dmQuery.getSql().contains("ALL_VIEWS"));

        io.github.nameof.schemaloom.driver.DatabaseConnectionInfo kingbase =
                new io.github.nameof.schemaloom.driver.DatabaseConnectionInfo(DatabaseType.KINGBASE, "host", 54321, "db", "user", "password");
        assertEquals(Collections.<Object>singletonList("public.orders_view"), registry.get(DatabaseType.KINGBASE)
                .viewDefinitionQuery(kingbase, new QualifiedTableName(null, null, "orders_view")).getParameters());
    }

    @Test
    public void capsDecimalScaleAtThirtyForMySqlFamily() {
        DialectRegistry registry = new DialectRegistry();
        FieldSchema decimal = new FieldSchema("v", LogicalType.DECIMAL, true, null, 20, 38);
        // MySQL / MariaDB / GBase 8a 的小数位上限均为 30
        assertEquals("DECIMAL(20,30)", registry.get(DatabaseType.MYSQL).mapping(LogicalType.DECIMAL).getDdlType(decimal));
        assertEquals("DECIMAL(20,30)", registry.get(DatabaseType.MARIADB).mapping(LogicalType.DECIMAL).getDdlType(decimal));
        assertEquals("DECIMAL(20,30)", registry.get(DatabaseType.GBASE).mapping(LogicalType.DECIMAL).getDdlType(decimal));
    }

    @Test
    public void escapesBackslashAndQuoteInMySqlFamilyComments() {
        ColumnInfo column = new ColumnInfo("name", "VARCHAR", null, LogicalType.STRING,
                Types.VARCHAR, 1, true, 30, null, null);
        TableInfo source = new TableInfo(new QualifiedTableName(null, null, "people"), false, "TABLE",
                Collections.singletonList(column), null, Collections.<IndexInfo>emptyList(),
                Collections.<ForeignKeyInfo>emptyList(), Collections.<ConstraintInfo>emptyList(),
                "path C:\\temp\\data 'quoted'");
        // MySQL 系的字符串里 \ 是转义符：只转义单引号而不转义反斜杠会语法错
        for (DatabaseType type : Arrays.asList(DatabaseType.MYSQL, DatabaseType.MARIADB, DatabaseType.GBASE)) {
            String sql = new DialectRegistry().get(type).commentSql("`people`", source).get(0);
            assertTrue(type + " 应转义反斜杠: " + sql, sql.contains("C:\\\\temp\\\\data"));
            assertTrue(type + " 应转义单引号: " + sql, sql.contains("''quoted''"));
        }
    }

    @Test
    public void declaresDegradationOnlyForUnsupportedTemporalTypes() {
        DialectRegistry registry = new DialectRegistry();
        // 降级方言：DDL 与 JDBC 绑定都必须跟随降级，否则驱动报「无法识别的 JDBC 类型」
        assertEquals(LogicalType.TIME, registry.get(DatabaseType.DB2).mapping(LogicalType.OFFSET_TIME).degradesTo());
        assertEquals(LogicalType.TIMESTAMP, registry.get(DatabaseType.DB2).mapping(LogicalType.OFFSET_TIMESTAMP).degradesTo());
        assertEquals(LogicalType.TIME, registry.get(DatabaseType.MYSQL).mapping(LogicalType.OFFSET_TIME).degradesTo());
        assertEquals(LogicalType.TIMESTAMP, registry.get(DatabaseType.MYSQL).mapping(LogicalType.OFFSET_TIMESTAMP).degradesTo());
        assertEquals(LogicalType.TIME, registry.get(DatabaseType.MARIADB).mapping(LogicalType.OFFSET_TIME).degradesTo());
        assertEquals(LogicalType.TIME, registry.get(DatabaseType.GBASE).mapping(LogicalType.OFFSET_TIME).degradesTo());
        // SQL Server 只降级 OFFSET_TIME，OFFSET_TIMESTAMP 有原生 DATETIMEOFFSET
        assertEquals(LogicalType.TIME, registry.get(DatabaseType.SQL_SERVER).mapping(LogicalType.OFFSET_TIME).degradesTo());
        assertNull(registry.get(DatabaseType.SQL_SERVER).mapping(LogicalType.OFFSET_TIMESTAMP).degradesTo());
        // 原生支持带时区类型的方言不降级
        for (DatabaseType type : Arrays.asList(DatabaseType.ORACLE, DatabaseType.POSTGRESQL,
                DatabaseType.KINGBASE, DatabaseType.DM)) {
            assertNull(type + " 原生支持 OFFSET_TIME", registry.get(type).mapping(LogicalType.OFFSET_TIME).degradesTo());
            assertNull(type + " 原生支持 OFFSET_TIMESTAMP", registry.get(type).mapping(LogicalType.OFFSET_TIMESTAMP).degradesTo());
        }
    }

    @Test
    public void mapsOracleBooleanToNumericColumn() {
        DialectRegistry registry = new DialectRegistry();
        FieldSchema flag = new FieldSchema("flag", LogicalType.BOOLEAN, true, null, null, null);
        // Oracle 的 SQL 层没有原生 BOOLEAN 列类型。驱动会把布尔绑成原生布尔字面量，
        // 落到 CHAR(1) 会被隐式转成 'TRUE'/'FALSE' 并报 ORA-12899（值太大），NUMBER(1) 才兼容。
        assertEquals("NUMBER(1)", registry.get(DatabaseType.ORACLE).mapping(LogicalType.BOOLEAN).getDdlType(flag));
        // 其余方言保持各自的原生布尔 / 位类型
        assertEquals("BOOLEAN", registry.get(DatabaseType.POSTGRESQL).mapping(LogicalType.BOOLEAN).getDdlType(flag));
        assertEquals("BOOLEAN", registry.get(DatabaseType.DB2).mapping(LogicalType.BOOLEAN).getDdlType(flag));
        assertEquals("BIT", registry.get(DatabaseType.SQL_SERVER).mapping(LogicalType.BOOLEAN).getDdlType(flag));
        assertEquals("TINYINT", registry.get(DatabaseType.GBASE).mapping(LogicalType.BOOLEAN).getDdlType(flag));
    }

    /** C10：Oracle BOOLEAN 语义无损不降级，但 null 绑定必须覆盖为 INTEGER（ojdbc 19c 拒绝类型码 16）。 */
    @Test
    public void overridesOracleBooleanNullBindTypeCode() {
        DialectRegistry registry = new DialectRegistry();
        DatabaseTypeMapping oracleBoolean = registry.get(DatabaseType.ORACLE).mapping(LogicalType.BOOLEAN);
        assertEquals("null 绑定应按 INTEGER", Integer.valueOf(Types.INTEGER), oracleBoolean.nullBindSqlType());
        assertNull("BOOLEAN→NUMBER(1) 语义无损，不应声明降级", oracleBoolean.degradesTo());
        // 其余方言的 BOOLEAN 无需覆盖，跟随逻辑类型自身的类型码
        for (DatabaseType type : new DatabaseType[]{DatabaseType.POSTGRESQL, DatabaseType.DB2,
                DatabaseType.SQL_SERVER, DatabaseType.MYSQL, DatabaseType.MARIADB, DatabaseType.GBASE,
                DatabaseType.KINGBASE, DatabaseType.DM})
            assertNull(type + " BOOLEAN 不应有 null 绑定覆盖", registry.get(type).mapping(LogicalType.BOOLEAN).nullBindSqlType());
    }

    /** nullBindAs 只覆盖 null 绑定类型码，不影响 DDL 与降级声明。 */
    @Test
    public void nullBindAsKeepsDdlAndDegradation() {
        FieldSchema flag = new FieldSchema("flag", LogicalType.BOOLEAN, true, null, null, null);
        DatabaseTypeMapping plain = DatabaseTypeMapping.supported("NUMBER(1)");
        assertNull(plain.nullBindSqlType());
        DatabaseTypeMapping overridden = plain.nullBindAs(Types.INTEGER);
        assertEquals(Integer.valueOf(Types.INTEGER), overridden.nullBindSqlType());
        assertEquals("NUMBER(1)", overridden.getDdlType(flag));
        assertNull(overridden.degradesTo());
        assertNull("原实例不受影响", plain.nullBindSqlType());

        DatabaseTypeMapping degraded = DatabaseTypeMapping.degraded("TIME", LogicalType.TIME).nullBindAs(Types.TIME);
        assertEquals(LogicalType.TIME, degraded.degradesTo());
        assertEquals(Integer.valueOf(Types.TIME), degraded.nullBindSqlType());
    }

    @Test
    public void attachesSqlServerCommentsToTargetSchemaAndTable() {
        ColumnInfo column = new ColumnInfo("name", "VARCHAR", "owner's name", LogicalType.STRING,
                Types.VARCHAR, 1, true, 30, null, null);
        TableInfo source = new TableInfo(new QualifiedTableName(null, "sales", "people"), false, "TABLE",
                Collections.singletonList(column), null, Collections.<IndexInfo>emptyList(),
                Collections.<ForeignKeyInfo>emptyList(), Collections.<ConstraintInfo>emptyList(), "owner's table");
        DatabaseDialect sqlServer = new DialectRegistry().get(DatabaseType.SQL_SERVER);

        // 目标限定名带架构时，扩展属性必须挂到该架构下的目标表，而不是硬编码 dbo
        List<String> qualified = sqlServer.commentSql("\"sales\".\"people\"", source);
        assertTrue(qualified.get(0).contains("@level0name=N'sales'"));
        assertTrue(qualified.get(0).contains("@level1name=N'people'"));
        assertTrue(qualified.get(1).contains("@level2name=N'name'"));
        assertTrue(qualified.get(0).contains("@value=N'owner''s table'"));

        // REPLACE 模式的落点是临时表，注释不能落到源表名上
        List<String> temporary = sqlServer.commentSql("\"sales\".\"people_tmp\"", source);
        assertEquals(2, temporary.size());
        assertTrue(temporary.get(0).contains("@level1name=N'people_tmp'"));
        assertTrue(temporary.get(1).contains("@level1name=N'people_tmp'"));
        assertFalse(temporary.get(0).contains("N'people'"));

        // 目标限定名不含架构时回退源表架构，源也没有时回退 dbo
        assertTrue(sqlServer.commentSql("\"people\"", source).get(0).contains("@level0name=N'sales'"));
        TableInfo withoutSchema = new TableInfo(new QualifiedTableName(null, null, "people"), false, "TABLE",
                Collections.singletonList(column), null, Collections.<IndexInfo>emptyList(),
                Collections.<ForeignKeyInfo>emptyList(), Collections.<ConstraintInfo>emptyList(), "owner's table");
        assertTrue(sqlServer.commentSql("\"people\"", withoutSchema).get(0).contains("@level0name=N'dbo'"));

        // 三段限定名（库.架构.表）取中间段作为架构
        List<String> threeSegments = sqlServer.commentSql("\"shop\".\"sales\".\"people\"", source);
        assertTrue(threeSegments.get(0).contains("@level0name=N'sales'"));
        assertTrue(threeSegments.get(0).contains("@level1name=N'people'"));
    }

    @Test
    public void escapesCommentsAndKeepsIndexColumnOrder() {
        ColumnInfo column = new ColumnInfo("name", "VARCHAR", "owner's name", LogicalType.STRING,
                Types.VARCHAR, 1, true, 30, null, null);
        TableInfo table = new TableInfo(new QualifiedTableName(null, "public", "people"), false, "TABLE",
                Collections.singletonList(column), null, Collections.<IndexInfo>emptyList(),
                Collections.<ForeignKeyInfo>emptyList(), Collections.<ConstraintInfo>emptyList(), "owner's table");
        DatabaseDialect postgres = new DialectRegistry().get(DatabaseType.POSTGRESQL);
        assertEquals("COMMENT ON TABLE \"people\" IS 'owner''s table'", postgres.commentSql("\"people\"", table).get(0));
        assertEquals("COMMENT ON COLUMN \"people\".\"name\" IS 'owner''s name'", postgres.commentSql("\"people\"", table).get(1));
        IndexInfo index = new IndexInfo("ix_name", true, Arrays.asList("last", "first"));
        assertEquals("CREATE UNIQUE INDEX \"ix_name\" ON \"people\" (\"last\", \"first\")",
                postgres.indexSql("\"people\"", Collections.singletonList(index)).get(0));
        assertEquals(1, new DialectRegistry().get(DatabaseType.MYSQL).commentSql("`people`", table).size());
        assertEquals(1, new DialectRegistry().get(DatabaseType.GBASE).commentSql("`people`", table).size());
    }
}
