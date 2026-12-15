package io.github.nameof.schemaloom.dialect;

import io.github.nameof.schemaloom.driver.DatabaseConnectionInfo;
import io.github.nameof.schemaloom.driver.DatabaseType;
import io.github.nameof.schemaloom.metadata.QualifiedTableName;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * E11 回归：标识符处理统一到 {@link Identifiers} 之后的行为契约。
 *
 * <p>此前这套逻辑散落 4 处，核心缺陷是 {@code SqlServerDialect} 的
 * 「先剥引号再切分」——引号内点号的保护在切分前就被销毁，
 * {@code "a.b"."t"} 被错切成 {@code [a, b, t]} 再取后两段得到 {@code b.t}。
 * 本类逐条锁定修复后的行为，并覆盖「哪些场景必须保留引号」这条易回归的边界。</p>
 */
public class IdentifiersTest {

    private static final Identifiers ANSI = new Identifiers('"', '"', true);
    private static final Identifiers PLAIN = new Identifiers('"', '"', false);
    private static final Identifiers SQL_SERVER = new Identifiers('"', '"', false,
            Collections.singletonList(new char[]{'[', ']'}));
    private static final Identifiers MYSQL = new Identifiers('`', '`', false);

    /** 核心缺陷：引号内的点号在切分时必须受保护。 */
    @Test
    public void protectsDotsInsideQuotesWhenSplitting() {
        assertEquals(Arrays.asList("a.b", "t"), ANSI.split("\"a.b\".\"t\""));
        assertEquals(Arrays.asList("SL_TARGET", "USER_INFO"), ANSI.split("\"SL_TARGET\".\"USER_INFO\""));
        assertEquals(Arrays.asList("a.b", "c.d"), ANSI.split("\"a.b\".\"c.d\""));
        // SQL Server 额外接受 [] 形态
        assertEquals(Arrays.asList("a.b", "t"), SQL_SERVER.split("[a.b].[t]"));
        assertEquals(Arrays.asList("a.b", "t"), MYSQL.split("`a.b`.`t`"));
    }

    /** 空段必须保留：SQL Server 用「库..表」表达「该库的默认模式」，丢段会改变语义。 */
    @Test
    public void keepsEmptySegmentsWhenSplitting() {
        assertEquals(Arrays.asList("db", "", "t"), ANSI.split("db..t"));
        assertEquals(Arrays.asList("db", "", ""), ANSI.split("db.."));
        assertEquals(Collections.singletonList("t"), ANSI.split("t"));
        assertEquals(Arrays.asList("", "", ""), ANSI.split(".."));
    }

    /** lastSegment 剥引号（供比较 / 参数绑定）；lastRawSegment 保留引号（供拼接 SQL）。 */
    @Test
    public void distinguishesRawAndStrippedLastSegment() {
        assertEquals("USER_INFO", ANSI.lastSegment("\"SL_TARGET\".\"USER_INFO\""));
        assertEquals("\"USER_INFO\"", ANSI.lastRawSegment("\"SL_TARGET\".\"USER_INFO\""));
        assertEquals("c", ANSI.lastSegment("\"a.b\".\"c\""));
        assertEquals("\"c\"", ANSI.lastRawSegment("\"a.b\".\"c\""));
        assertEquals("t", ANSI.lastSegment("db..t"));
        assertNull(ANSI.lastSegment(".."));
        assertNull(ANSI.lastRawSegment(".."));
    }

    /**
     * renameTableSql 必须产出<b>保留引号</b>的新表名。
     * 这是 E11 重构中最容易回归的点：lastIdentifier 若误用剥引号版本，
     * 会生成 {@code RENAME TO new}（未引用标识符），表名含点号或关键字时直接出错。
     */
    @Test
    public void renameKeepsQuotingOfTheTrailingIdentifier() {
        DialectRegistry registry = new DialectRegistry();
        assertEquals("ALTER TABLE \"a.b\".\"old\" RENAME TO \"c.d\"",
                registry.get(DatabaseType.ORACLE).renameTableSql("\"a.b\".\"old\"", "\"a.b\".\"c.d\""));
        assertEquals("ALTER TABLE \"SL_TARGET\".\"USER_INFO\" RENAME TO \"USER_INFO_old\"",
                registry.get(DatabaseType.ORACLE).renameTableSql("\"SL_TARGET\".\"USER_INFO\"", "\"SL_TARGET\".\"USER_INFO_old\""));
    }

    /** 大小写策略：加引号是保留大小写的逃生口，未加引号按方言策略转换。 */
    @Test
    public void normalizesCaseOnlyWhenUnquoted() {
        assertEquals("USER_INFO", ANSI.normalize("user_info"));
        assertEquals("user_info", ANSI.normalize("\"user_info\""));
        assertEquals("user_info", PLAIN.normalize("user_info"));
        assertEquals("MixedCase", SQL_SERVER.normalize("[MixedCase]"));
    }

    /** 引用与剥引号的往返，含内部引用符的双写转义。 */
    @Test
    public void quotesAndUnquotesWithDoubledEscapes() {
        assertEquals("\"USER_INFO\"", ANSI.quote("USER_INFO"));
        assertEquals("\"has\"\"quote\"", ANSI.quote("has\"quote"));
        assertEquals("has\"quote", ANSI.unquote("\"has\"\"quote\""));
        assertEquals("plain", ANSI.unquote("plain"));
        assertEquals("`has``tick`", MYSQL.quote("has`tick"));
    }

    /**
     * 方言声明的大小写策略必须与 {@code DatabaseConnectionInfo} 的判定一致。
     * 两处不能合并（driver 包被 dialect 包依赖，反向引用会成环），因此用断言兜住漂移。
     */
    @Test
    public void dialectCasePolicyMatchesConnectionInfo() {
        DialectRegistry registry = new DialectRegistry();
        List<DatabaseType> uppercasing = Arrays.asList(DatabaseType.DB2, DatabaseType.DM, DatabaseType.ORACLE);
        for (DatabaseType type : DatabaseType.values()) {
            DatabaseDialect dialect = registry.get(type);
            boolean declared = ((AbstractDialect) dialect).identifiers().uppercases();
            assertEquals("方言大小写策略与 DatabaseConnectionInfo 不一致: " + type,
                    uppercasing.contains(type), declared);
        }
    }

    /**
     * catalog / schema 段与 table 段必须用同一套规范化规则。
     *
     * <p>缺陷形态：配置 {@code schema=sl_source} 时只有表名被大写化，生成
     * {@code "sl_source"."USER_INFO"}，Oracle 实机报 {@code ORA-00942}；
     * 修好后 schema 段同样大写化为 {@code "SL_SOURCE"."USER_INFO"}。</p>
     */
    @Test
    public void normalizesCatalogAndSchemaLikeTableName() {
        DatabaseConnectionInfo oracle = new DatabaseConnectionInfo(DatabaseType.ORACLE, "host", 1521,
                "FREEPDB1", "cat_lower", "sl_source", "user", "password", null, null);
        assertEquals("CAT_LOWER", oracle.getCatalog());
        assertEquals("SL_SOURCE", oracle.getSchema());
        QualifiedTableName table = oracle.table("user_info");
        assertEquals("SL_SOURCE", table.getSchema());
        assertEquals("USER_INFO", table.getTable());

        // 引号包裹是精确保留大小写的逃生口：catalog / schema / table 三段都适用
        DatabaseConnectionInfo quoted = new DatabaseConnectionInfo(DatabaseType.ORACLE, "host", 1521,
                "FREEPDB1", "\"cat_lower\"", "\"sl_source\"", "user", "password", null, null);
        assertEquals("cat_lower", quoted.getCatalog());
        assertEquals("sl_source", quoted.getSchema());
        assertEquals("user_info", quoted.table("\"user_info\"").getTable());

        // SQL Server 的方括号形态同样视为「精确保留大小写」
        DatabaseConnectionInfo bracketed = new DatabaseConnectionInfo(DatabaseType.SQL_SERVER, "host", 1433,
                "master", "[MixedCat]", "[MixedSchema]", "user", "password", null, null);
        assertEquals("MixedCat", bracketed.getCatalog());
        assertEquals("MixedSchema", bracketed.getSchema());

        // 小写存储的库不得被改写
        DatabaseConnectionInfo postgres = new DatabaseConnectionInfo(DatabaseType.POSTGRESQL, "host", 5432,
                "db", null, null, "user", "password", null, null);
        assertEquals("public", postgres.getSchema());
        assertEquals("user_info", postgres.table("user_info").getTable());
    }
}
