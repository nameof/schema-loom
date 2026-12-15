package io.github.nameof.schemaloom.dialect;

import io.github.nameof.schemaloom.driver.DatabaseType;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * E11 回归：SQL Server 的 sp_rename 对象名归一化。
 *
 * <p>修复前 {@code unquoteQualifiedName} 先剥引号再切分，{@code "a.b"."t"} 的保护被销毁：
 * 先变成 {@code a.b.t}、再切成 3 段、丢掉首段得到 {@code b.t} ——
 * 把「名为 {@code a.b} 的 schema 下的表 {@code t}」错认成「{@code a} 库 {@code b} schema 下的 {@code t}」。
 * 修复后先按原文切分（引号内点号受保护），再逐段剥引号。</p>
 */
public class SqlServerRenameTest {

    private final DatabaseDialect dialect = new DialectRegistry().get(DatabaseType.SQL_SERVER);

    /**
     * 引号内的点号必须受保护，且源对象名<b>保留逐段引号</b>：
     * sp_rename 把裸点号当分段，{@code a.b.t} 会被理解成「库 a / 模式 b / 表 t」而找不到对象。
     */
    @Test
    public void keepsDotsInsideQuotedSchemaWhenRenaming() {
        // schema = "a.b"，表 = "t"：源对象名必须保持 "a.b"."t" 的引用形态
        assertEquals("EXEC sp_rename N'\"a.b\".\"t\"', N'renamed'",
                dialect.renameTableSql("\"a.b\".\"t\"", "\"renamed\""));
    }

    /** T-SQL 的方括号形态同样要保护引号内点号，且保留方括号。 */
    @Test
    public void keepsDotsInsideBracketedSchemaWhenRenaming() {
        assertEquals("EXEC sp_rename N'[a.b].[t]', N'renamed'",
                dialect.renameTableSql("[a.b].[t]", "[renamed]"));
    }

    /** 表名自身含点号（比 schema 含点号更常见）：源名保留引号，新名必须是裸名。 */
    @Test
    public void keepsDotsInsideTableNameWhenRenaming() {
        assertEquals("EXEC sp_rename N'\"dbo\".\"E11.DOT_RN\"', N'E11.DOT_NEW'",
                dialect.renameTableSql("\"dbo\".\"E11.DOT_RN\"", "\"dbo\".\"E11.DOT_NEW\""));
    }

    /** 常规两段名不受影响。 */
    @Test
    public void renamesOrdinaryQualifiedNames() {
        assertEquals("EXEC sp_rename N'\"dbo\".\"old\"', N'new'",
                dialect.renameTableSql("\"dbo\".\"old\"", "\"new\""));
    }

    /** 未加引号的普通两段名保持原样，不额外加引号。 */
    @Test
    public void leavesUnquotedTwoPartNameUnchanged() {
        assertEquals("EXEC sp_rename N'dbo.old', N'new'",
                dialect.renameTableSql("dbo.old", "new"));
    }

    /** 三段名丢库段：sp_rename 不接受「库.模式.对象」。 */
    @Test
    public void dropsCatalogSegmentFromThreePartName() {
        assertEquals("EXEC sp_rename N'\"dbo\".\"old\"', N'new'",
                dialect.renameTableSql("\"db\".\"dbo\".\"old\"", "\"new\""));
    }

    /** 空模式段（库..表）只保留表名，且表段仍保留原引用符。 */
    @Test
    public void dropsBlankSchemaSegmentForDatabaseDefaultSchema() {
        assertEquals("EXEC sp_rename N'\"t\"', N'new'",
                dialect.renameTableSql("\"db\"..\"t\"", "\"new\""));
    }
}
