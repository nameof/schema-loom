package io.github.nameof.schemaloom.dialect;

import io.github.nameof.schemaloom.api.FieldSchema;
import io.github.nameof.schemaloom.api.LogicalType;

import java.util.Objects;
import java.util.function.Function;

public final class DatabaseTypeMapping {
    /**
     * 指定数据库是否支持某个数据类型
     * 大多数情况下，尽量不要做unsupported声明，而是通过代码转换为兼容的类型
     * 例如某个数据库不支持带时区的时间类型，尽量不要抛出unsupported导致拒绝任务，而是通过代码将数据转为无时区的时间类型，来做到supported
     */
    private final boolean supported;
    /** 根据字段的长度、精度等属性生成最终可执行的数据库 DDL 类型。 */
    private final Function<FieldSchema, String> ddlTypeResolver;
    /**
     * 本方言把该逻辑类型降级成了哪个逻辑类型（例如带时区的时间降级为无时区的时间）。
     * 降级必须同时作用于 DDL 和 JDBC 绑定，否则会出现「DDL 是 TIME、绑定却用 TIME_WITH_TIMEZONE」的错配，
     * 目标驱动会直接报「无法识别的 JDBC 类型」（DB2 实测 ERRORCODE=-4228）。
     */
    private final LogicalType degradesTo;
    /**
     * JDBC写入 null 值（PreparedStatement#setNull），绑定单独的SQL类型码；为 null 表示跟随LogicalType
     * 例如老版本Oracle不支持BOOLEAN类型，实际列类型会被创建为 NUMBER(1)，但ojdbc 19c 在NUMBER列上使用 setNull(BOOLEAN)
     * 直接报 ORA-17004（无效的列类型），而 setBoolean 与 setNull(INTEGER) 实测均通过
     */
    private final Integer nullBindSqlType;

    private DatabaseTypeMapping(boolean supported, Function<FieldSchema, String> ddlTypeResolver,
                                LogicalType degradesTo, Integer nullBindSqlType) {
        this.supported = supported;
        this.ddlTypeResolver = ddlTypeResolver;
        this.degradesTo = degradesTo;
        this.nullBindSqlType = nullBindSqlType;
    }

    public static DatabaseTypeMapping supported(String ddlType) {
        if (ddlType == null || ddlType.trim().isEmpty()) throw new IllegalArgumentException("ddlType is blank");
        return supported(field -> ddlType);
    }

    /**
     * 声明降级：DDL 使用 ddlType，JDBC 绑定改用 degradesTo 的编解码与类型码。
     * 调用方应据此向使用者告警，而不是静默丢弃精度/时区信息。
     */
    public static DatabaseTypeMapping degraded(String ddlType, LogicalType degradesTo) {
        if (ddlType == null || ddlType.trim().isEmpty()) throw new IllegalArgumentException("ddlType is blank");
        return new DatabaseTypeMapping(true, field -> ddlType,
                Objects.requireNonNull(degradesTo, "degradesTo is required"), null);
    }

    public static DatabaseTypeMapping supported(Function<FieldSchema, String> ddlTypeResolver) {
        return new DatabaseTypeMapping(true, Objects.requireNonNull(ddlTypeResolver, "ddlTypeResolver"), null, null);
    }

    public static DatabaseTypeMapping unsupported() { return new DatabaseTypeMapping(false, null, null, null); }
    public boolean isSupported() { return supported; }

    /** 降级后的逻辑类型；null 表示未降级。 */
    public LogicalType degradesTo() { return degradesTo; }

    /** null 绑定的 JDBC 类型码覆盖；null 表示跟随逻辑类型 */
    public Integer nullBindSqlType() { return nullBindSqlType; }

    /**
     * 覆盖 null 绑定使用的 JDBC 类型码，不影响 DDL、非 null 绑定与降级语义。
     * 仅用于目标驱动不认识逻辑类型原生类型码、但语义本身无损的场景。
     */
    public DatabaseTypeMapping nullBindAs(int sqlType) {
        return new DatabaseTypeMapping(supported, ddlTypeResolver, degradesTo, sqlType);
    }

    public String getDdlType(FieldSchema field) {
        if (!supported) throw new IllegalStateException("database type mapping is unsupported");
        String ddlType = ddlTypeResolver.apply(Objects.requireNonNull(field, "field"));
        if (ddlType == null || ddlType.trim().isEmpty())
            throw new IllegalStateException("resolved ddlType is blank");
        return ddlType;
    }
}
