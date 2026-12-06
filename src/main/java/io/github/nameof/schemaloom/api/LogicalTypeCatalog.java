package io.github.nameof.schemaloom.api;

import org.apache.poi.ss.usermodel.DateUtil;
import java.math.BigDecimal;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * 全局类型注册表，将每个 {@link LogicalType} 映射到对应的 {@link LogicalTypeDefinition}，提供统一的类型定义查询入口。
 * */
public final class LogicalTypeCatalog {
    private static final Map<LogicalType, LogicalTypeDefinition> DEFINITIONS = createDefinitions();
    /** Excel 序列号形态：可带正负号的整数或小数；预编译避免每次取值都重新解析同一个正则。 */
    private static final Pattern EXCEL_SERIAL = Pattern.compile("[-+]?\\d+(\\.\\d+)?");

    private LogicalTypeCatalog() { }

    public static LogicalTypeDefinition get(LogicalType type) {
        LogicalTypeDefinition definition = DEFINITIONS.get(type);
        if (definition == null) throw new IllegalArgumentException("logical type is not registered: " + type);
        return definition;
    }

    public static Map<LogicalType, LogicalTypeDefinition> definitions() { return DEFINITIONS; }

    public static void validateValue(LogicalType type, Object value) {
        if (value == null) return;
        Class<?> expected = get(type).javaType();
        if (!expected.isInstance(value))
            throw new IllegalArgumentException("logical type " + type + " requires " + expected.getName()
                    + " but received " + value.getClass().getName());
    }

    /**
     * 把驱动返回值收敛到逻辑类型要求的 Java 类型。
     * <p>
     * 只弥合「驱动侧」与「表元数据侧」对同一列的类型分歧：Oracle 的 {@code FLOAT}（驱动报 NUMERIC、
     * 读成 {@code BigDecimal}，表元数据是 FLOAT64）与 {@code DATE}（驱动报 TIMESTAMP、读成
     * {@code LocalDateTime}，表元数据是 DATE）。输入必是驱动侧逻辑类型的 {@code javaType}（读取时已由
     * {@code JdbcValueCodec} 收敛一次），因此只处理数值家族互转与 {@code LocalDateTime→LocalDate}，
     * 不做通用类型转换——其余组合在真实链路不可达，铺全矩阵只会引入死代码与「垃圾文本静默变 false」。
     */
    public static Object coerce(Object value, LogicalType type) {
        return value == null ? null : coerce(value, get(type).javaType());
    }

    /** 判断本次收敛是否丢失信息（当前仅 {@code LocalDateTime→LocalDate} 截断时分秒），供调用方告警。 */
    public static boolean isLossy(Object value, LogicalType type) {
        return value != null && lossy(value, get(type).javaType());
    }

    /** 按目标 Java 类型收敛时间与数值；无法收敛时原样返回，由调用方的校验暴露。 */
    private static Object coerce(Object value, Class<?> expected) {
        if (value == null || expected.isInstance(value)) return value;
        // 表元数据说这列是 DATE，驱动却给出带时间的值：按目标类型截断时分秒，至少有损地读出来。
        if (lossy(value, expected))
            return ((LocalDateTime) value).toLocalDate();
        if (!(value instanceof Number) || !Number.class.isAssignableFrom(expected))
            return value;
        Number number = (Number) value;
        if (expected == Double.class) return number.doubleValue();
        if (expected == Float.class) return number.floatValue();
        if (expected == Long.class) return number.longValue();
        if (expected == Integer.class) return number.intValue();
        if (expected == Short.class) return number.shortValue();
        if (expected == BigDecimal.class) return new BigDecimal(number.toString());
        return value;
    }

    /** 有损判据的唯一出处：{@link #coerce} 与 {@link #isLossy} 共用，避免两处条件各自漂移。 */
    private static boolean lossy(Object value, Class<?> expected) {
        return expected == LocalDate.class && value instanceof LocalDateTime;
    }

    private static Map<LogicalType, LogicalTypeDefinition> createDefinitions() {
        EnumMap<LogicalType, LogicalTypeDefinition> definitions = new EnumMap<>(LogicalType.class);
        // 标量类型共用相同的文本/Excel/JDBC 结构，只把 Java 类型和具体 JDBC 操作传入模板。
        definitions.put(LogicalType.BOOLEAN, scalar(LogicalType.BOOLEAN, Boolean.class, Boolean::valueOf, Types.BOOLEAN,
                (rs, i) -> nullable(rs, i, Boolean.class), (ps, i, v) -> ps.setBoolean(i, (Boolean) v)));
        definitions.put(LogicalType.INT16, scalar(LogicalType.INT16, Short.class, Short::valueOf, Types.SMALLINT,
                (rs, i) -> nullable(rs, i, Short.class), (ps, i, v) -> ps.setShort(i, (Short) v)));
        definitions.put(LogicalType.INT32, scalar(LogicalType.INT32, Integer.class, Integer::valueOf, Types.INTEGER,
                (rs, i) -> nullable(rs, i, Integer.class), (ps, i, v) -> ps.setInt(i, (Integer) v)));
        definitions.put(LogicalType.INT64, scalar(LogicalType.INT64, Long.class, Long::valueOf, Types.BIGINT,
                (rs, i) -> nullable(rs, i, Long.class), (ps, i, v) -> ps.setLong(i, (Long) v)));
        definitions.put(LogicalType.DECIMAL, scalar(LogicalType.DECIMAL, BigDecimal.class, BigDecimal::new, Types.DECIMAL,
                (rs, i) -> nullable(rs, i, BigDecimal.class), (ps, i, v) -> ps.setBigDecimal(i, (BigDecimal) v)));
        definitions.put(LogicalType.FLOAT32, scalar(LogicalType.FLOAT32, Float.class, Float::valueOf, Types.REAL,
                (rs, i) -> nullable(rs, i, Float.class), (ps, i, v) -> ps.setFloat(i, (Float) v)));
        definitions.put(LogicalType.FLOAT64, scalar(LogicalType.FLOAT64, Double.class, Double::valueOf, Types.DOUBLE,
                (rs, i) -> nullable(rs, i, Double.class), (ps, i, v) -> ps.setDouble(i, (Double) v)));
        definitions.put(LogicalType.STRING, scalar(LogicalType.STRING, String.class, text -> text, Types.VARCHAR,
                ResultSet::getString, (ps, i, v) -> ps.setString(i, (String) v)));

        // 特殊类型，需逐个定义编解码方式
        definitions.put(LogicalType.DATE, date());
        definitions.put(LogicalType.TIME, time());
        definitions.put(LogicalType.TIMESTAMP, timestamp());
        definitions.put(LogicalType.BINARY, binary());
        definitions.put(LogicalType.OFFSET_TIME, offsetTime());
        definitions.put(LogicalType.OFFSET_TIMESTAMP, offsetTimestamp());

        // 新增 LogicalType 后若忘记注册，立即失败，避免遗漏被 default 分支掩盖。
        if (definitions.size() != LogicalType.values().length)
            throw new IllegalStateException("LogicalType catalog is incomplete");
        return Collections.unmodifiableMap(definitions);
    }

    /**
     * 仅用于没有特殊外部表示的标量类型
     * 文本：标量类型可自由转换为String或对象
     * excel：decode用字符串中转简单处理即可；encode 直接透传 Java 标量对象
     * jdbc：标量类型直接rs.get、ps.setXxx即可，无需特殊处理
     */
    private static LogicalTypeDefinition scalar(LogicalType type, Class<?> javaType, Parser parser, int sqlType,
                                                JdbcReader reader, JdbcWriter writer) {
        return new LogicalTypeDefinition(type, javaType,
                new LogicalTypeDefinition.TextCodec() {
                    public Object parse(String text) { return parser.parse(text); }
                    public String format(Object value) { return String.valueOf(value); }
                },
                new LogicalTypeDefinition.ExcelCodec() {
                    public Object decode(Object raw) { return parseExcelScalar(javaType, raw); }
                    public Object encode(Object value) { return value; }
                }, jdbc(sqlType, reader, writer));
    }

    private static LogicalTypeDefinition date() {
        // Excel 日期可能以 Date、数字序列号或数字字符串返回，统一还原为 LocalDate。
        return new LogicalTypeDefinition(LogicalType.DATE, LocalDate.class, text(LocalDate::parse), new LogicalTypeDefinition.ExcelCodec() {
            public Object decode(Object raw) { return excelDate(raw).toLocalDate(); }
            public Object encode(Object value) { return java.sql.Date.valueOf((LocalDate) value); }
        }, jdbc(Types.DATE, (rs, i) -> { java.sql.Date value = rs.getDate(i); return value == null ? null : value.toLocalDate(); },
                (ps, i, v) -> ps.setDate(i, java.sql.Date.valueOf((LocalDate) v))));
    }

    private static LogicalTypeDefinition time() {
        return new LogicalTypeDefinition(LogicalType.TIME, LocalTime.class, text(LocalTime::parse), new LogicalTypeDefinition.ExcelCodec() {
            public Object decode(Object raw) { return excelTime(raw); }
            public Object encode(Object value) { return value.toString(); }
        }, jdbc(Types.TIME, (rs, i) -> { Time value = rs.getTime(i); return value == null ? null : value.toLocalTime(); },
                (ps, i, v) -> ps.setTime(i, Time.valueOf((LocalTime) v))));
    }

    private static LogicalTypeDefinition timestamp() {
        // TIMESTAMP 保留本地日期时间，不在 Excel/JDBC 边界隐式引入时区。
        return new LogicalTypeDefinition(LogicalType.TIMESTAMP, LocalDateTime.class, text(LocalDateTime::parse), new LogicalTypeDefinition.ExcelCodec() {
            public Object decode(Object raw) { return excelDate(raw); }
            public Object encode(Object value) { return Timestamp.valueOf((LocalDateTime) value); }
        }, jdbc(Types.TIMESTAMP, (rs, i) -> { Timestamp value = rs.getTimestamp(i); return value == null ? null : value.toLocalDateTime(); },
                (ps, i, v) -> ps.setTimestamp(i, Timestamp.valueOf((LocalDateTime) v))));
    }

    private static LogicalTypeDefinition binary() {
        // 文件文本边界统一使用 Base64；DataRecord 内部仍保持 byte[] 标准类型。
        return new LogicalTypeDefinition(LogicalType.BINARY, byte[].class, new LogicalTypeDefinition.TextCodec() {
            public Object parse(String text) { return Base64.getDecoder().decode(text); }
            public String format(Object value) { return Base64.getEncoder().encodeToString((byte[]) value); }
        }, new LogicalTypeDefinition.ExcelCodec() {
            public Object decode(Object raw) { return Base64.getDecoder().decode(String.valueOf(raw)); }
            public Object encode(Object value) { return Base64.getEncoder().encodeToString((byte[]) value); }
        }, jdbc(Types.BINARY, ResultSet::getBytes, (ps, i, v) -> ps.setBytes(i, (byte[]) v)));
    }

    private static LogicalTypeDefinition offsetTime() {
        // Excel 没有带时区的原生单元格类型，因此使用 ISO-8601 字符串。
        return new LogicalTypeDefinition(LogicalType.OFFSET_TIME, OffsetTime.class, text(OffsetTime::parse), isoExcel(OffsetTime::parse),
                jdbc(Types.TIME_WITH_TIMEZONE, (rs, i) -> rs.getObject(i, OffsetTime.class),
                        (ps, i, v) -> ps.setObject(i, v, Types.TIME_WITH_TIMEZONE)));
    }

    private static LogicalTypeDefinition offsetTimestamp() {
        return new LogicalTypeDefinition(LogicalType.OFFSET_TIMESTAMP, OffsetDateTime.class, text(OffsetDateTime::parse), isoExcel(OffsetDateTime::parse),
                jdbc(Types.TIMESTAMP_WITH_TIMEZONE, (rs, i) -> rs.getObject(i, OffsetDateTime.class),
                        (ps, i, v) -> ps.setObject(i, v, Types.TIMESTAMP_WITH_TIMEZONE)));
    }

    private static LogicalTypeDefinition.TextCodec text(Parser parser) {
        return new LogicalTypeDefinition.TextCodec() {
            public Object parse(String value) { return parser.parse(value); }
            public String format(Object value) { return String.valueOf(value); }
        };
    }

    private static LogicalTypeDefinition.ExcelCodec isoExcel(Parser parser) {
        return new LogicalTypeDefinition.ExcelCodec() {
            public Object decode(Object raw) { return parser.parse(String.valueOf(raw)); }
            public Object encode(Object value) { return String.valueOf(value); }
        };
    }

    private static LogicalTypeDefinition.JdbcCodec jdbc(int sqlType, JdbcReader reader, JdbcWriter writer) {
        return new LogicalTypeDefinition.JdbcCodec() {
            public Object read(ResultSet resultSet, int index) throws SQLException { return reader.read(resultSet, index); }
            public void write(PreparedStatement statement, int index, Object value) throws SQLException { writer.write(statement, index, value); }
            public int sqlType() { return sqlType; }
        };
    }

    private static Object parseExcelScalar(Class<?> type, Object raw) {
        String text = String.valueOf(raw);
        if (type == Boolean.class) {
            if (raw instanceof Boolean) return raw;
            if ("true".equalsIgnoreCase(text)) return Boolean.TRUE;
            if ("false".equalsIgnoreCase(text)) return Boolean.FALSE;
            throw new IllegalArgumentException("invalid boolean value: " + text);
        }
        if (type == Short.class) return new BigDecimal(text).stripTrailingZeros().shortValueExact();
        if (type == Integer.class) return new BigDecimal(text).stripTrailingZeros().intValueExact();
        if (type == Long.class) return new BigDecimal(text).stripTrailingZeros().longValueExact();
        if (type == BigDecimal.class) return raw instanceof BigDecimal ? raw : new BigDecimal(text);
        if (type == Float.class) return raw instanceof Number ? ((Number) raw).floatValue() : Float.valueOf(text);
        if (type == Double.class) return raw instanceof Number ? ((Number) raw).doubleValue() : Double.valueOf(text);
        return text;
    }

    /**
     * Excel 时间单元格可能返回 Date、数字序列号（如 0.5 表示 12:00）或数字字符串。
     * 仅纯时间文本（如 "12:00:00"）才直接解析，其余按 Excel serial 还原，
     * 与日期列的 {@link #excelDate(Object)} 兜底保持对称。
     * <p>
     * 序列号这里走 {@code DateUtil.getLocalDateTime}，不能复用 {@link #excelDate(Object)}：
     * 后者经 {@code getJavaDate} 生成 Date 再按默认时区还原，在 1899 年这个基准年份上
     * 会命中中国时区 1901 年前的 LMT 偏移（+08:05:43），把 12:00 变成 12:05:43。
     */
    private static LocalTime excelTime(Object raw) {
        if (raw instanceof java.util.Date) return excelDate(raw).toLocalTime();
        String text = String.valueOf(raw);
        if (!EXCEL_SERIAL.matcher(text).matches()) return LocalTime.parse(text);
        return DateUtil.getLocalDateTime(Double.parseDouble(text)).toLocalTime();
    }

    private static LocalDateTime excelDate(Object raw) {
        // Hutool/POI 对日期数据不同读取路径可能返回 Date、Number 或数字字符串，全部按 Excel serial 处理。
        java.util.Date date;
        if (raw instanceof java.util.Date) date = (java.util.Date) raw;
        else if (raw instanceof Number) date = DateUtil.getJavaDate(((Number) raw).doubleValue());
        else {
            String text = String.valueOf(raw);
            if (EXCEL_SERIAL.matcher(text).matches()) date = DateUtil.getJavaDate(Double.parseDouble(text));
            else return LocalDateTime.parse(text);
        }
        return Instant.ofEpochMilli(date.getTime()).atZone(TimeZone.getDefault().toZoneId()).toLocalDateTime();
    }

    /**
     * JDBC中，对标量类型读取值后，再通过 rs.wasNull() 显式检测是否为null值，确保返回java null 而非厂商驱动可能返回的默认值，避免出现不一致行为和数据
     * 例如java.sql.ResultSet#getBoolean(int) 在SQL结果为NULL时，会返回false值
     * 字符串类型可不用处理，java.sql.ResultSet#getString(int) 已约定如果SQL结果为NULL，会返回java null
     */
    private static <T> T nullable(ResultSet rs, int index, Class<T> type) throws SQLException {
        Object value = rs.getObject(index, type);
        if (rs.wasNull() || value == null) return null;
        // 部分驱动不按请求类型转换：Oracle 的 FLOAT 列底层是 NUMBER，
        // getObject(i, Double.class) 仍返回 BigDecimal，会让 DataRecord 的值类型校验失败。
        return type.cast(coerce(value, type));
    }

    private interface Parser { Object parse(String text); }
    private interface JdbcReader { Object read(ResultSet resultSet, int index) throws SQLException; }
    private interface JdbcWriter { void write(PreparedStatement statement, int index, Object value) throws SQLException; }
}
