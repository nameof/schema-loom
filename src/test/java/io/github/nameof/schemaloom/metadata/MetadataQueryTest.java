package io.github.nameof.schemaloom.metadata;

import io.github.nameof.schemaloom.driver.DatabaseConnectionInfo;
import io.github.nameof.schemaloom.driver.DatabaseType;
import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class MetadataQueryTest {
    @Test
    public void mysqlUsesDatabaseAsCatalog() {
        DatabaseConnectionInfo info = new DatabaseConnectionInfo(DatabaseType.MYSQL, "localhost", 3306,
                "dbmask", null, "ignored", "user", "password", null, null);

        MetadataQuery query = MetadataQuery.fromConnectionInfo(info, "%");

        assertEquals("dbmask", query.getCatalog());
        assertNull(query.getSchema());
        assertEquals("%", query.getTablePattern());
    }

    @Test
    public void sqlServerUsesConfiguredCatalogAndSchema() {
        DatabaseConnectionInfo info = new DatabaseConnectionInfo(DatabaseType.SQL_SERVER, "localhost", 1433,
                "dbo", "app", "dbo", "user", "password", null, null);

        MetadataQuery query = MetadataQuery.fromConnectionInfo(info, "dms_%");

        assertEquals("app", query.getCatalog());
        assertEquals("dbo", query.getSchema());
        assertEquals("dms_%", query.getTablePattern());
    }
    @Test
    public void postgresDefaultsToPublicSchema() {
        DatabaseConnectionInfo info = new DatabaseConnectionInfo(DatabaseType.POSTGRESQL, "localhost", 5432,
                "db", "user", "password");
        MetadataQuery query = MetadataQuery.fromConnectionInfo(info, "%");
        // 不能把 database 当 catalog 下推：命名空间过滤拿 schema 名去匹配 SchemaCrawler 的
        // 「catalog.schema」全名，catalog 非空时「db.public」匹配不上 public，会一张表都查不到
        // （真实 PostgreSQL 容器实测命中 0 条）。
        assertNull(query.getCatalog());
        assertEquals("public", query.getSchema());
    }

    @Test
    public void oracleUsesExplicitUserAsSchema() {
        DatabaseConnectionInfo info = new DatabaseConnectionInfo(DatabaseType.ORACLE, "localhost", 1521,
                "FREEPDB1", null, "SCHEMALOOM", "user", "password", null, null);

        MetadataQuery query = MetadataQuery.fromConnectionInfo(info, "ORD_%");

        assertNull(query.getCatalog());
        assertEquals("SCHEMALOOM", query.getSchema());
        assertEquals("ORD_%", query.getTablePattern());
    }

    @Test
    public void db2DefaultsToNullSchema() {
        DatabaseConnectionInfo info = new DatabaseConnectionInfo(DatabaseType.DB2, "localhost", 50000,
                "BLUDB", "user", "password");

        MetadataQuery query = MetadataQuery.fromConnectionInfo(info, "%");

        assertNull(query.getCatalog());
        assertNull(query.getSchema());
        assertEquals("%", query.getTablePattern());
    }

    @Test
    public void db2UsesExplicitSchema() {
        DatabaseConnectionInfo info = new DatabaseConnectionInfo(DatabaseType.DB2, "localhost", 50000,
                "BLUDB", null, "MYSCHEMA", "user", "password", null, null);

        MetadataQuery query = MetadataQuery.fromConnectionInfo(info, "SL_%");

        assertNull(query.getCatalog());
        assertEquals("MYSCHEMA", query.getSchema());
        assertEquals("SL_%", query.getTablePattern());
    }

    @Test
    public void dmWithoutSchemaDoesNotPushDatabaseAsCatalog() {
        DatabaseConnectionInfo info = new DatabaseConnectionInfo(DatabaseType.DM, "localhost", 5236,
                "DAMENG", "user", "password");

        MetadataQuery query = MetadataQuery.fromConnectionInfo(info, "%");

        // 达梦的 database 是实例名、schema 是模式名，把 database 当 catalog 下推会让
        // 命名空间过滤剔除全部 schema，因此未显式配置时不做任何限制
        assertNull(query.getCatalog());
        assertNull(query.getSchema());
        assertEquals("%", query.getTablePattern());
    }

    @Test
    public void dmUsesExplicitSchema() {
        DatabaseConnectionInfo info = new DatabaseConnectionInfo(DatabaseType.DM, "localhost", 5236,
                "DAMENG", null, "SCHEMALOOM", "SYSDBA", "password", null, null);

        MetadataQuery query = MetadataQuery.fromConnectionInfo(info, "SL_%");

        assertNull(query.getCatalog());
        assertEquals("SCHEMALOOM", query.getSchema());
        assertEquals("SL_%", query.getTablePattern());
    }

    @Test
    public void kingbaseDefaultsToPublicSchema() {
        DatabaseConnectionInfo info = new DatabaseConnectionInfo(DatabaseType.KINGBASE, "localhost", 54321,
                "kingbase", "user", "password");
        MetadataQuery query = MetadataQuery.fromConnectionInfo(info, "%");
        assertNull(query.getCatalog());
        assertEquals("public", query.getSchema());
    }

    @Test
    public void kingbaseUsesExplicitSchema() {
        DatabaseConnectionInfo info = new DatabaseConnectionInfo(DatabaseType.KINGBASE, "localhost", 54321,
                "kingbase", null, "myschema", "user", "password", null, null);

        MetadataQuery query = MetadataQuery.fromConnectionInfo(info, "SL_%");

        assertNull(query.getCatalog());
        assertEquals("myschema", query.getSchema());
        assertEquals("SL_%", query.getTablePattern());
    }

    @Test
    public void gbaseUsesDatabaseAsCatalog() {
        DatabaseConnectionInfo info = new DatabaseConnectionInfo(DatabaseType.GBASE, "localhost", 5258,
                "gbase", "user", "password");
        MetadataQuery query = MetadataQuery.fromConnectionInfo(info, "%");
        assertEquals("gbase", query.getCatalog());
        assertNull(query.getSchema());
        assertEquals("%", query.getTablePattern());
    }

    @Test
    public void gbaseIgnoresExplicitSchema() {
        DatabaseConnectionInfo info = new DatabaseConnectionInfo(DatabaseType.GBASE, "localhost", 5258,
                "gbase", null, "myschema", "user", "password", null, null);
        MetadataQuery query = MetadataQuery.fromConnectionInfo(info, "sl_%");
        assertEquals("gbase", query.getCatalog());
        assertNull(query.getSchema());
        assertEquals("sl_%", query.getTablePattern());
    }

    @Test
    public void tableScopeFallsBackToConnectionDefaults() {
        // 表名未带 catalog/schema 时，按方言回退到连接默认值（MySQL 系下推 database 为 catalog）
        DatabaseConnectionInfo mySql = new DatabaseConnectionInfo(DatabaseType.MYSQL, "localhost", 3306,
                "dbmask", "user", "password");
        MetadataQuery mysqlQuery = MetadataQuery.fromConnectionInfo(mySql, new QualifiedTableName(null, null, "orders"));
        assertEquals("dbmask", mysqlQuery.getCatalog());
        assertNull(mysqlQuery.getSchema());
        assertEquals("orders", mysqlQuery.getTablePattern());

        // PostgreSQL 回退到 public
        DatabaseConnectionInfo pg = new DatabaseConnectionInfo(DatabaseType.POSTGRESQL, "localhost", 5432,
                "db", "user", "password");
        MetadataQuery pgQuery = MetadataQuery.fromConnectionInfo(pg, new QualifiedTableName(null, null, "orders"));
        assertEquals("public", pgQuery.getSchema());
    }

    @Test
    public void tableScopePrefersExplicitCatalogAndSchema() {
        DatabaseConnectionInfo info = new DatabaseConnectionInfo(DatabaseType.MYSQL, "localhost", 3306,
                "dbmask", "user", "password");
        MetadataQuery query = MetadataQuery.fromConnectionInfo(info, new QualifiedTableName("other", "s1", "orders"));
        assertEquals("other", query.getCatalog());
        assertEquals("s1", query.getSchema());
        assertEquals("orders", query.getTablePattern());
    }

    @Test
    public void behavesAsValueObject() {
        MetadataQuery a = new MetadataQuery("db", "public", "orders");
        MetadataQuery b = new MetadataQuery("db", "public", "orders");

        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertEquals(1, new HashSet<MetadataQuery>(Arrays.asList(a, b)).size());
        assertTrue(a.toString().contains("orders"));
    }
}