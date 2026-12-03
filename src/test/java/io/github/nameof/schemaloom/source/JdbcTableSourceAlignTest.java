package io.github.nameof.schemaloom.source;

import io.github.nameof.schemaloom.api.*;
import org.junit.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.Assert.*;

/**
 * E10：列布局前置校验 + 按位置对齐。
 * <p>
 * 位置对齐的安全性依赖「查询结果列序 == 表元数据列序」，由 {@link JdbcTableSource#checkColumns}
 * 在读取前校验；这里锁住校验失败与合法边界两种情况。
 */
public class JdbcTableSourceAlignTest {

    private JdbcTableSource source() {
        return new JdbcTableSource(new io.github.nameof.schemaloom.driver.DatabaseConnectionInfo(
                io.github.nameof.schemaloom.driver.DatabaseType.MYSQL, "localhost", 3306, "db", "user", null), "orders");
    }

    private RecordSchema schema(String... namesAndTypes) {
        List<FieldSchema> fields = new ArrayList<FieldSchema>();
        for (int i = 0; i < namesAndTypes.length; i += 2)
            fields.add(new FieldSchema(namesAndTypes[i], LogicalType.valueOf(namesAndTypes[i + 1]),
                    true, null, null, null));
        return new RecordSchema(fields);
    }

    /** 列序一致时按位置对齐，并把 Oracle DATE 的两源分歧（LocalDateTime）收敛成 LocalDate。 */
    @Test public void alignsByPositionAndCoercesDate() {
        RecordSchema target = schema("id", "INT32", "created_at", "DATE", "amount", "FLOAT64");
        RecordSchema query = schema("id", "INT32", "created_at", "TIMESTAMP", "amount", "DECIMAL");
        DataRecord record = new DataRecord(query, Arrays.<Object>asList(
                Integer.valueOf(7), LocalDateTime.of(2026, 1, 5, 13, 20), new BigDecimal("1.25")));

        DataRecord aligned = source().align(target, record);

        assertEquals(Integer.valueOf(7), aligned.get("id"));
        assertEquals(LocalDate.of(2026, 1, 5), aligned.get("created_at"));
        assertEquals(Double.valueOf(1.25d), aligned.get("amount"));
    }

    /** 列名仅大小写不同是合法的（PG / Oracle 引号标识符），按位置对齐不会让两列互相覆盖。 */
    @Test public void keepsCaseDistinctColumnsApart() {
        RecordSchema target = schema("id", "INT32", "ID", "INT32");
        RecordSchema query = schema("id", "INT32", "ID", "INT32");
        DataRecord record = new DataRecord(query, Arrays.<Object>asList(Integer.valueOf(111), Integer.valueOf(222)));

        JdbcTableSource.checkColumns(target, query);
        DataRecord aligned = source().align(target, record);

        assertEquals(Integer.valueOf(111), aligned.get("id"));
        assertEquals(Integer.valueOf(222), aligned.get("ID"));
    }

    /** 列数不一致说明读到的不是同一份列布局，必须显式失败。 */
    @Test(expected = SchemaLoomException.class)
    public void rejectsColumnCountMismatch() {
        JdbcTableSource.checkColumns(schema("id", "INT32", "name", "STRING"), schema("id", "INT32"));
    }

    /** 同位置列名不同（列序错位的信号）必须显式失败，而不是把整列数据写到别的列上。 */
    @Test(expected = SchemaLoomException.class)
    public void rejectsColumnOrderMismatch() {
        JdbcTableSource.checkColumns(schema("id", "INT32", "name", "STRING"),
                schema("id", "INT32", "amount", "DECIMAL"));
    }

    /** 大小写不同不算错位：允许通过校验。 */
    @Test public void acceptsCaseDifference() {
        JdbcTableSource.checkColumns(schema("ID", "INT32", "NAME", "STRING"),
                schema("id", "INT32", "name", "STRING"));
    }
}
