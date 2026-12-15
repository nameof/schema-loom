# SchemaLoom

SchemaLoom 是一个面向 Java 应用的轻量级、可嵌入式批量 ETL 库。它把数据库表、参数化查询、CSV、XLSX 和内存数据统一为 `Source` / `Target`，通过类型化 Schema、可组合转换和可观测的任务结果完成数据迁移与文件交换。

SchemaLoom 不依赖 Spring Boot、Web 容器或任务调度框架，适合命令行工具、后台服务、定时任务和测试代码。它是一个库，不是独立运行的 ETL 服务，也不负责替集成项目管理凭据、权限和任务编排。

> 当前版本：`0.1.0-SNAPSHOT`<br>
> Java：8 及以上（项目当前以 Java 8 编译）<br>
> License：Apache-2.0

## 目录

- [特性](#特性)
- [工作方式](#工作方式)
- [安装](#安装)
- [快速开始](#快速开始)
- [Quickstart：内存到内存](#quickstart内存到内存)
- [Quickstart：数据库到数据库](#quickstart数据库到数据库)
- [Quickstart：文件到数据库](#quickstart文件到数据库)
- [Quickstart：数据库到文件](#quickstart数据库到文件)
- [转换、映射与错误处理](#转换映射与错误处理)
- [EtlTask API 参考](#etltask-api-参考)
- [数据库元数据](#数据库元数据)
- [JDBC 驱动接入](#jdbc-驱动接入)
- [并发执行与取消](#并发执行与取消)
- [扩展接入](#扩展接入)
- [数据类型归一化](#数据类型归一化)
- [测试](#测试)
- [性能测试](#性能测试)
- [功能规划](#功能规划)
- [安全边界](#安全边界)
- [贡献与许可](#贡献与许可)
- [关于catalog/schema](#关于catalogschema)
- [核心功能&BUG TODO](#核心功能bug-todo)
- [优化TODO](#优化todo)
- [低优先级TODO](#低优先级todo)

## 特性

### 统一的批量 ETL API

- `EtlTask` 负责读取、转换、字段映射和写入，默认按批次处理。
- `Source` 与 `Target` 都是普通 Java 接口，可直接嵌入现有应用。
- 任务实现 `Callable<EtlResult>`，既可以同步执行，也可以提交到调用方自己的 `ExecutorService`。
- Source、Target 在任务结束时统一关闭，结果包含状态、计数、耗时和错误摘要。

### 多种数据源与目标

| 类型 | Source | Target | 说明 |
| --- | --- | --- | --- |
| 内存 | `MemorySource` | `MemoryTarget` | 单元测试、二次处理和示例 |
| JDBC | `JdbcTableSource`、`JdbcQuerySource` | `JdbcTableTarget` | 表读取、参数化查询、批量写入 |

JDBC Source 与 Target 在内部通过 Spring JDBC 执行适配层统一管理参数绑定、结果集/语句释放、批量写入、异常转换；目标端每个写入批次使用独立短事务。公共 API 不暴露 Spring 类型。
| CSV | `CsvSource` | `CsvTarget` | UTF-8、标题行、分隔符和 Schema 推断 |
| XLSX | `XlsxSource` | `XlsxTarget` | 指定 Sheet、流式读取和多 Sheet 写入 |

数据库方言当前覆盖 MySQL、MariaDB、Oracle、SQL Server、PostgreSQL、DB2、DM（达梦）、KingbaseES（人大金仓）和 GBase 8a。PostgreSQL 未显式指定 Schema 时默认使用 `public`。DB2 未显式指定 Schema 时回退到数据库名。数据库目标支持 `APPEND` 与 `REPLACE`，目标表不存在时会依据输入 Schema 建表。

注释迁移的能力各库不同：Oracle、PostgreSQL、DB2、DM、KingbaseES 使用 `COMMENT ON TABLE/COLUMN`，表和列注释都会迁移；SQL Server 通过扩展属性迁移。**MySQL、MariaDB 与 GBase 8a 只迁移表注释，列注释不迁移** —— MySQL 系没有无损的列注释 `ALTER` 语法，列注释仍会被元数据采集，但不会写回目标库。

### 类型化 Schema 与转换

内置逻辑类型包括 `BOOLEAN`、`INT16`、`INT32`、`INT64`、`DECIMAL`、`FLOAT32`、`FLOAT64`、`STRING`、`DATE`、`TIME`、`TIMESTAMP`、`BINARY`、`OFFSET_TIME` 和 `OFFSET_TIMESTAMP`。金额等精确数值使用 `BigDecimal`，不会默认降级为 `Double`。`OFFSET_TIME` / `OFFSET_TIMESTAMP` 表示带时区的时间与时间戳，目标方言不支持带时区类型时会降级并输出告警，不会静默丢失时区信息。

- `Transformer` 可保留、改写或丢弃记录。
- `FieldMapping` 支持字段选择、重命名和顺序调整。
- CSV/XLSX 在未显式提供 Schema 时可以从样本推断；需要稳定契约时建议显式指定 Schema。

### 可控的失败策略

支持 `FAIL_FAST`、`SKIP_BATCH`、`ISOLATE_AND_CONTINUE` 三种策略。建议在 Builder 中显式设置策略；使用 `ISOLATE_AND_CONTINUE` 时，批次失败会回退到逐行写入，尽可能定位坏数据并继续处理。

`REPLACE` 与失败策略的组合语义：`ISOLATE_AND_CONTINUE` 降级逐行后，坏行被隔离、好行全部写入，任务以 `PARTIAL` 结束并正常换表提交——目标表即「源数据全集去掉坏行」；`SKIP_BATCH` 丢弃整批后任务同样以 `PARTIAL` 结束并换表提交，被丢弃的批次不会出现在换表后的目标表中，需通过 `EtlResult` 的 `failed` 计数与错误摘要感知。两种组合的行级/批级丢失都由所选策略明示，`Target.close(commit)` 无条件服从 commit，不会在内部静默否决换表。

`EtlResult` 的状态为 `SUCCESS`、`PARTIAL`、`FAILED` 或 `CANCELLED`；错误摘要最多保留 100 条，并对常见密码字段做脱敏处理。

提交是失败安全的一侧：只有源声明的行数全部读到、且目标提交成功才可能是 `SUCCESS`。源读取抛异常、任务被中断、读到的行数少于 `count()` 声明的值，都会以 `close(false)` 关闭目标放弃提交并把状态记为 `FAILED`——`REPLACE` 因此不会用半份数据替换正式表。

### 元数据与 JDBC 驱动隔离

- `DatabaseMetadataService` 提供数据库、Catalog、Schema、表、列、主键、外键、索引和注释等中立 DTO。
- `JdbcDriverLoader` 可从受控目录加载驱动，支持多个驱动描述文件、优先级、URL 前缀和服务端版本范围。
- 驱动使用独立 ClassLoader，不注册到全局 `DriverManager`，便于同一进程中隔离不同版本的驱动。

### 日志

SchemaLoom 只依赖 SLF4J API，不内置日志实现。宿主应用应自行选择与 SLF4J 2.x 兼容的 Logback、Log4j2 或 JUL 适配器，并通过 `io.github.nameof.schemaloom` 配置日志级别。

- `INFO`：ETL 和视图迁移的开始、结束、状态、耗时和统计摘要。
- `DEBUG`：批次进度、JDBC 执行阶段、驱动候选和队列信息。
- `WARN`：批次降级、跳过、连接重试和队列拒绝。
- `ERROR`：任务、迁移和资源关闭失败，带脱敏后的异常堆栈。

每次任务会生成内部 `runId`，任务线程中的 Source、Target、JDBC 和元数据日志共享该标识；直接调用组件时 `runId` 为空。日志不会主动输出密码、令牌、用户名、查询参数或行数据；文件日志只输出文件名，异常文本会截断并对常见凭据字段脱敏。宿主应用仍应审查第三方 JDBC 驱动的异常信息和日志配置。

## 工作方式

每个任务遵循固定的数据流：

```text
Source.schema()
    -> 目标 Schema（可选字段映射）
    -> Target.prepare(schema, targetMode)
    -> 分批读取
    -> Transformer
    -> FieldMapping
    -> Target.write(batch)
    -> Target.close(commit) // 提交点：commit = 状态为 SUCCESS/PARTIAL；两阶段目标据此换表 / 覆盖正式文件，否则只清理
    -> EtlResult
```

单个任务在一个执行线程中按批次顺序处理，天然具备背压；数据库写入以批次提交事务，不持有覆盖整个任务的长事务。

## 安装

项目当前处于 `0.1.0-SNAPSHOT` 开发阶段，使用源码构建：

```bash
# 在仓库根目录执行
mvn test
```

在 Maven 项目中加入依赖（坐标以当前 `pom.xml` 为准）：

```xml
<dependency>
  <groupId>io.github.nameof</groupId>
  <artifactId>schemaloom</artifactId>
  <version>0.1.0-SNAPSHOT</version>
</dependency>
```

使用 JDBC 时，应用仍需提供相应数据库驱动。核心构建不绑定 MySQL、Oracle 或 SQL Server 的生产驱动版本。

## 快速开始

以下示例均假定已导入：

```java
import io.github.nameof.schemaloom.api.*;
import io.github.nameof.schemaloom.engine.EtlTask;
```

### Quickstart：内存到内存

```java
RecordSchema schema = new RecordSchema(Arrays.asList(
    FieldSchema.of("id", LogicalType.INT32),
    FieldSchema.of("name", LogicalType.STRING)
));

List<DataRecord> records = Arrays.asList(
    new DataRecord(schema, Arrays.<Object>asList(1, "alpha")),
    new DataRecord(schema, Arrays.<Object>asList(2, "beta"))
);

MemoryTarget target = new MemoryTarget();
EtlResult result = EtlTask.builder()
    .source(new MemorySource(schema, records, 1000))
    .target(target)
    .transformer(Transformer.identity())
    .errorPolicy(ErrorPolicy.ISOLATE_AND_CONTINUE)
    .targetMode(TargetMode.REPLACE)
    .build()
    .run();

assert result.getStatus() == EtlStatus.SUCCESS;
assert target.getRecords().size() == 2;
```

### Quickstart：数据库到数据库

`JdbcConnectionProvider` 使用运行环境中的 JDBC 驱动和 `DriverManager`。生产环境不要把密码硬编码在源码中。

普通应用可以使用 `DatabaseConnectionInfo` 描述连接和默认 catalog/schema，Source/Target 只需要表名：

```java
DatabaseConnectionInfo database = new DatabaseConnectionInfo(
    DatabaseType.MYSQL, host, port, databaseName,
    catalog, schema, username, password, null, null);
Source source = new JdbcTableSource(database, "source_table");
Target target = new JdbcTableTarget(database, "target_table");
```

`DatabaseConnectionInfo` 提供三个重载：6 参数（类型、主机、端口、库名、账号、密码）、8 参数（再指定 `driverId` 与 JDBC `Properties`，catalog 和 schema 为 null）和 10 参数（显式指定 catalog 与 schema）。三者都合法；PostgreSQL 与 KingbaseES 在 10 参数构造器中未指定 schema 时会回退到 `public`。

需要连接池、测试替身或自定义连接生命周期时，仍可使用 `ConnectionProvider` 和 `QualifiedTableName` 构造器。

```java
DatabaseConnectionInfo sourceDatabase = ...;
DatabaseConnectionInfo targetDatabase = ...;

EtlResult result = EtlTask.builder()
    .source(new JdbcTableSource(sourceDatabase, "source_table", 1000))
    .target(new JdbcTableTarget(targetDatabase, "target_table"))
    .targetMode(TargetMode.REPLACE)
    .errorPolicy(ErrorPolicy.FAIL_FAST)
    .build()
    .run();

if (result.getStatus() != EtlStatus.SUCCESS) {
    throw new IllegalStateException("ETL failed: " + result.getErrors());
}
```

`JdbcTableSource` 读取指定表；需要筛选、联表或聚合时使用参数化 `JdbcQuerySource`：

```java
Source source = new JdbcQuerySource(
    sourceDatabase,
    "SELECT id, name FROM source_table WHERE id >= ?",
    Collections.<Object>singletonList(100),
    1000);
```

需要在界面中预览表数据时，可直接使用 `JdbcTableSource` 的预览读取入口，无需让用户输入 SQL：

```java
JdbcTableSource tableSource = new JdbcTableSource(sourceDatabase, "source_table");
List<DataRecord> preview = tableSource.preview(100);   // 允许 1 到 300 行
List<DataRecord> sample = tableSource.preview(200);    // 上限为 MAX_PREVIEW_ROWS（300）
```

预览结果不保证稳定顺序；为避免读取 BLOB/BINARY 大字段，二进制列在预览结果中保留但值为 `null`。`read(BatchConsumer)` 仍然读取全表，`count()` 仍然返回全表总行数。预览限制通过 JDBC `setMaxRows` 执行，不提供分页或排序语义。

### 连接可用性测试

连接测试应同时验证 JDBC 连接和元数据读取，避免只验证“连接对象创建成功”而忽略权限或 Schema 配置问题：

```java
JdbcDriverLoader loader = new JdbcDriverLoader();
ConnectionProvider provider = null;
try {
    provider = loader.connect(config);

    boolean valid = provider.getConnection().isValid(3);
    if (!valid) {
        throw new IllegalStateException("数据库连接不可用");
    }

    DatabaseInfo info = new DatabaseMetadataService().getDatabaseInfo(provider);
    System.out.println(info.getProductName() + " " + info.getProductVersion());
} finally {
    if (provider != null) provider.close();
    loader.close();
}
```

`isValid(3)` 的参数单位为秒；如果目标驱动不支持该方法，可直接调用 `getDatabaseInfo(provider)` 作为连接和元数据权限的综合测试。测试失败时检查数据库地址、端口、账号权限、驱动描述文件和默认 Catalog/Schema。

`ConnectionProvider` 持有一个 JDBC 连接，不是连接池；使用完毕后先关闭 `provider`，最后关闭 `loader`。内部执行适配层只借用该连接，不拥有连接生命周期。连接关闭失败会抛出 `SchemaLoomException`，在连接仍未关闭时保留 Provider 引用以便再次关闭；存在活动连接时禁止提前关闭 Loader。

### VIEW 支持与任务方式

SchemaLoom 将 VIEW 分为“读取数据”和“迁移视图定义”两种独立场景：

- `JdbcTableSource` 可以读取 TABLE 或 VIEW。VIEW 只作为只读查询来源，不会复制其底层表结构。
- `JdbcTableTarget` 始终表示普通目标表。目标表不存在时，会根据 Source（包括 VIEW）的输出 Schema 自动创建；已存在时按 `APPEND` 或 `REPLACE` 处理。`REPLACE` 先写入 `<目标表>_tmp`，关闭时才换表：原表先改名为 `<目标表>_old`，临时表接位成功后再删除备份，接位失败则把备份改回原名并保留临时表。`EtlTask` 只在任务读完整且未崩溃（`SUCCESS` / `PARTIAL`）时以 `close(true)` 提交；源读取失败、被中断或读到的行数少于 `count()` 时以 `close(false)` 关闭，只清理临时表、不发生换表。
- 如果目标对象已经是 VIEW，`JdbcTableTarget` 会失败，不会向 VIEW 写入，也不会把 VIEW 当作普通表删除重建。
- 如果要把 VIEW 结果物化为表，使用普通 `EtlTask`，由用户指定目标表名：

```java
EtlResult result = EtlTask.builder()
    .source(new JdbcTableSource(sourceDatabase, "v_orders"))
    .target(new JdbcTableTarget(targetDatabase, "orders_snapshot"))
    .targetMode(TargetMode.REPLACE)
    .build()
    .run();
```

- 如果要在目标数据库中创建 VIEW 定义，使用独立的 `JdbcViewMigrationTask`。它不复制 VIEW 数据，只读取源 VIEW 的定义并创建目标 VIEW：

```java
EtlResult result = new JdbcViewMigrationTask(
    sourceDatabase,
    targetDatabase,
    "v_orders",
    "v_orders")
    .run();

if (result.getStatus() != EtlStatus.SUCCESS) {
    System.out.println(result.getErrors().get(0).getMessage());
}
```

`JdbcViewMigrationTask` 与 `EtlTask` 使用相同的 `EtlResult` 结果模型。视图定义读取、权限、目标对象冲突、方言不匹配等执行异常会返回 `FAILED` 和 `EtlError`，不会直接抛给调用方；也可以通过 `LocalTaskExecutor.submit(...)` 异步执行。

VIEW 数据迁移和 VIEW 定义迁移的异库能力不同：

- `JdbcTableSource` 读取 VIEW、`JdbcTableTarget` 写入目标表的路径支持异库，也支持跨数据库类型；因为迁移的是 VIEW 查询结果，不会复制或改写 VIEW SQL。
- `JdbcViewMigrationTask` 只复制 VIEW 定义，当前要求源、目标数据库类型及命名空间一致，尚不支持异库、跨数据库类型或跨 Schema 的 VIEW SQL 改写。

创建 VIEW 前，应先迁移其依赖的目标表；无法读取 VIEW 定义时任务会返回失败结果。

### Quickstart：文件到数据库

CSV 默认使用 UTF-8、逗号分隔、标题行和全字符串 Schema。可显式选择样本推断；推断或显式类型解码失败时支持 `FAIL_FAST`、`SKIP_VALUE`、`SKIP_ROW`。

```java
Source source = new CsvSource(Paths.get("input.csv"));
Target target = new JdbcTableTarget(
    new DatabaseConnectionInfo(DatabaseType.MYSQL, dbHost, dbPort, dbName,
        null, null, dbUser, dbPassword, null, null),
    "orders");

EtlResult result = EtlTask.builder()
    .source(source)
    .target(target)
    .targetMode(TargetMode.APPEND)
    .build()
    .run();
```

需要自定义编码、分隔符或标题行时：

```java
Source source = new CsvSource(
    Paths.get("input.tsv"),
    explicitSchema,
    StandardCharsets.UTF_8,
    '\t',
    0);
```

### Quickstart：数据库到文件

CSV 目标支持追加和覆盖；XLSX 目标只支持覆盖。两者在 REPLACE 模式下先写入 `.part`，提交（`close(true)`）时才替换目标文件；以 `close(false)` 关闭（读取失败、被中断、行数少于声明值）时只保留 `.part` 供排查，正式文件保持原样。

```java
Source source = new JdbcQuerySource(
    new JdbcConnectionProvider(dbUrl, dbUser, dbPassword),
    "SELECT id, name, amount FROM orders WHERE created_at >= ?",
    Collections.<Object>singletonList(startTime),
    1000);

Target target = new CsvTarget(Paths.get("orders.csv"));

EtlResult result = EtlTask.builder()
    .source(source)
    .target(target)
    .targetMode(TargetMode.REPLACE)
    .transformer(Transformer.identity())
    .build()
    .run();
```

替换目标为 XLSX：

```java
Target target = new XlsxTarget(Paths.get("orders.xlsx"));
```

XlsxSource 可读取 `.xls` 和 `.xlsx` 并指定 Sheet；默认所有字段为字符串，也可选择基于前 1000 行数据推断：

```java
Source source = new XlsxSource(
    Paths.get("input.xlsx"),
    "Sheet1",
    explicitSchemaOrNull);
```

## 转换、映射与错误处理

转换器可以改写字段值，也可以过滤记录。转换器不负责动态修改字段集合；字段集合和字段名变化通过 `FieldMapping` 表达。

```java
Transformer transformer = record -> {
    if (record.get("id") == null) return TransformResult.drop();
    return TransformResult.keep(record.with("name", record.get("name").toString().trim()));
};

List<FieldMapping> mappings = Arrays.asList(
    new FieldMapping("id", "customer_id"),
    new FieldMapping("name", "customer_name"));

EtlResult result = EtlTask.builder()
    .source(source)
    .target(target)
    .transformer(transformer)
    .mappings(mappings)
    .errorPolicy(ErrorPolicy.ISOLATE_AND_CONTINUE)
    .build()
    .run();
```

映射列表为空时保留全部源字段及原顺序；提供映射后，映射列表决定目标字段集合和顺序。映射目标字段不能重复，源字段必须存在，否则构建或运行阶段抛出异常。

策略选择建议：

| 策略 | 行为 | 适用场景 |
| --- | --- | --- |
| `FAIL_FAST` | 首个转换或写入错误即结束任务 | 强一致迁移、上线校验 |
| `SKIP_BATCH` | 丢弃当前批次并继续 | 可接受批量丢弃的导入 |
| `ISOLATE_AND_CONTINUE` | 批量写入失败后逐行定位并继续 | 尽量处理有效数据并收集坏行 |

始终检查 `EtlResult.getStatus()`，不要只根据 `getWritten()` 判断任务成功。

## EtlTask API 参考

`EtlTask` 是执行批量读取、转换、映射和写入的入口。本章只列出快速开始示例中未展开的公开细节；提交与换表语义见「特性 / 可控的失败策略」和「VIEW 支持与任务方式」。

### Builder 参数与默认值

`EtlTask.builder()` 必须设置 `source` 和 `target`，其他参数均有默认值：

| Builder 方法 | 默认值 | 作用 |
| --- | --- | --- |
| `source(Source)` | 无 | 数据来源，必填 |
| `target(Target)` | 无 | 写入目标，必填 |
| `transformer(Transformer)` | `null` | 保留、修改或丢弃记录 |
| `mappings(List<FieldMapping>)` | 空列表 | 选择、重命名和调整字段顺序 |
| `errorPolicy(ErrorPolicy)` | `ISOLATE_AND_CONTINUE` | 转换或写入失败处理策略 |
| `targetMode(TargetMode)` | `APPEND` | 目标表追加或替换 |
| `context(Object)` | `null` | 传给监听器的上下文对象 |
| `listener(EtlTaskListener)` | `null` | 生命周期回调 |
| `listenerErrorHandler(ListenerErrorHandler)` | `null` | 监听器异常处理 |

不显式设置时 `errorPolicy` 为逐行隔离、`targetMode` 为追加；生产代码建议显式声明两者。最小构建示例见「Quickstart：数据库到数据库」。

### JDBC 大字段策略

大字段策略只配置在 JDBC Source，`Target` 和 `EtlTask` 无需判断数据库大字段类型。默认跳过标准二进制类型（BLOB、VARBINARY、LONGVARBINARY、BINARY），而 CLOB、TEXT、LONGTEXT 默认复制；被跳过字段仍保留在 Schema 中，读取值为 `null`，目标表也保留该列。

不需要迁移超长数据时，可使用 `LargeFieldPolicy.skipAllLargeFields()` 跳过标准二进制类型和长文本类型，普通短文本仍会复制。

```java
LargeFieldPolicy policy = LargeFieldPolicy.builder()
    .typeName("LONGTEXT", LargeFieldPolicy.Action.SKIP)
    .field("attachment", LargeFieldPolicy.Action.SKIP)
    .maxTextChars(1024 * 1024)
    .maxBinaryBytes(8L * 1024 * 1024)
    .build();

JdbcTableSource source = new JdbcTableSource(config, "source_table", loader, 1000, policy);
```

字段规则优先于原生类型规则，再优先于 JDBC 类型规则。超过文本或二进制阈值的值会写为 `null`，并记入读取统计；两个阈值默认未设置，未设置时不按阈值置空。策略可能产生 `null` 的字段会作为可空字段传给目标；若追加目标的对应列为 `NOT NULL`，准备阶段会失败。当前支持 `COPY`、`SKIP`；流式复制（`STREAM`）需要保持 ResultSet 与目标绑定的同一生命周期，尚未开放。当前覆盖范围与遗留工作见 [`doc/LARGE_FIELD_PROCESSING_STATUS.md`](doc/LARGE_FIELD_PROCESSING_STATUS.md)。

### 结果与错误

`EtlResult` 主要字段如下：

| 字段 | 含义 |
| --- | --- |
| `getStatus()` | `SUCCESS`、`PARTIAL`、`FAILED`、`CANCELLED` |
| `getRead()` | 已读取记录数 |
| `getTransformed()` | 转换并进入写入流程的记录数 |
| `getFiltered()` | 被 Transformer 丢弃的记录数 |
| `getWritten()` | 成功写入记录数 |
| `getFailed()` | 失败记录数 |
| `getElapsedMillis()` | 执行耗时 |
| `getErrors()` | 最多 100 条错误摘要 |
| `getReadStatistics()` | 读取行数、读取阶段跳过行数和按字段跳过计数 |
| `getWriteStatistics()` | 写入行数、写入阶段跳过行数、失败行数和按字段跳过计数 |
| `getTotalSkippedRows()` | 读取与写入阶段明确跳过整行的总数，不含仅置空字段 |

状态判断必须使用 `getStatus()`，不能只根据 `getWritten()` 判断成功。`EtlError` 提供错误行号、阶段、异常类型和消息；消息会截断到 500 个字符，并对常见密码参数做脱敏。三种错误策略及与 `REPLACE` 组合的行为见「特性 / 可控的失败策略」和「转换、映射与错误处理」。

## 数据库元数据

```java
DatabaseMetadataService metadata = new DatabaseMetadataService();
TableInfo table = metadata.getTable(
    connectionProvider,
    new QualifiedTableName(null, null, "orders"));

System.out.println(table.getColumns());
System.out.println(table.getPrimaryKey());
```

主要方法如下：

| 方法 | 返回值 | 说明 |
| --- | --- | --- |
| `getDatabaseInfo(provider)` | `DatabaseInfo` | 数据库产品、版本、驱动和 JDBC URL |
| `listCatalogs(provider)` | `List<CatalogInfo>` | 列出 Catalog |
| `listSchemas(provider)` | `List<SchemaInfo>` | 列出当前连接可见的 Schema，结果同时包含 Catalog |
| `listSchemas(provider, query)` | `List<SchemaInfo>` | 按 Catalog、Schema 限定采集范围后列出 Schema |
| `listTables(provider, query)` | `List<TableInfo>` | 按 Catalog、Schema、表名模式筛选表和视图 |
| `getTable(provider, name)` | `TableInfo` | 获取单个表或视图，不存在时抛 `SchemaLoomException` |
| `findTable(provider, query)` | `TableInfo` 或 `null` | 按精确表名查找，不存在返回 `null`（判存在用这个，不要用 `listTables` 非空） |
| `getTableStatistics(provider, name)` | `TableStatistics` | 读取单表系统统计，不执行 `COUNT(*)` |
| `getSchemaStatistics(provider, schema)` | `SchemaStatistics` | 读取 Schema 普通表聚合统计 |

SchemaLoom 将底层 SchemaCrawler 类型映射为自己的 DTO，业务代码无需直接依赖其模型。元数据读取失败会包装为 `SchemaLoomException`。

`MetadataQuery` 的表名模式默认是 `%`；当前实现按大小写不敏感方式匹配，并将 `%` 视为任意字符、`_` 视为单个字符。除这两个通配符外，其余字符**一律按字面量处理**——表名里的 `.` `$` `(` `[` `*` `+` `\` `|` 等正则元字符不会被当作正则语法，因此 `sl$test`、`sl(1`、`a.b` 这类合法表名都能精确命中，既不会抛 `PatternSyntaxException`，也不会误匹配同族表。`TableInfo` 还提供 `getPrimaryKey()`、`getForeignKeys()`、`getIndexes()`、`getConstraints()`、`getRemarks()` 和 `isView()` 等结构信息。

> 匹配范围说明：`listTables` 的本地过滤是**全串匹配**（等价于 SQL `LIKE` 语义），而下推给 SchemaCrawler 的预筛是**子串匹配**。下推必须返回超集（漏掉的表下游无法找回），最终结果由本地全串匹配收紧，因此精确表名查询不会命中 `sl_<表名>` 之类的同族表。
>
> 判断「某张表是否存在」请用 `findTable(provider, query)`（精确表名比对，不存在返回 `null`）或 `getTable(...)`（不存在抛异常），**不要用 `listTables(...)` 的结果非空与否**：表名模式里的 `_` 是单字符通配，查 `user_info` 会连带命中 `userXinfo`，而 `listTables` 的返回顺序由驱动决定。

字段模型分为两层：`FieldSchema` 表示跨数据源通用的字段信息；`ColumnInfo` 表示数据库列，并额外包含原生类型名、标准 JDBC 类型号、注释、默认值、自增和生成列信息。`LogicalType` 只表示跨库数据语义，不能反推出源列的 JDBC 类型。`TableInfo` 只保存 `ColumnInfo`，其 `toRecordSchema()` 从列定义派生出不含数据库约束的 `RecordSchema`；主键、索引、外键和约束只保留在 `TableInfo` 中。非数据库数据源只需提供 `RecordSchema`。

统计 API 使用数据库系统目录，行数可能是近似值或依赖最近一次统计；长度单位为字节，Schema 的总数据长度不包含索引。统计字段缺失时返回 `0`，原因可能是真实值为零、统计尚未收集、存储引擎不提供或当前账号没有对应系统视图权限。

## JDBC 驱动接入

### 直接使用运行时驱动

驱动已在应用 classpath 时，可使用 `JdbcConnectionProvider`：

```java
ConnectionProvider provider =
    new JdbcConnectionProvider(url, user, password);
```

### Quickstart：管理自定义 JDBC 驱动

`JdbcDriverLoader` 无参构造优先读取应用工作目录下的 `drivers`，即 `${user.dir}/drivers`；未找到时才回退到 classpath 下的 `drivers` 资源目录，对应源码目录 `src/main/resources/drivers`。生产发布时将 `drivers` 与 `application.jar` 放在同一目录。每个 `.properties` 文件描述一个驱动，`classpath` 只能引用该目录内的 JAR：

仓库跟踪 `mysql8.properties`、`oracle23.properties`、`sqlserver2022.properties`、`postgresql16.properties`、`mariadb114.properties`、`db2.properties`、`dm.properties`、`kingbase8.properties` 和 `gbase8a.properties` 驱动描述；数据库厂商 JAR 由部署环境提供，并且运行时必须与描述文件位于同一 `drivers` 目录。连接所需的账号、密码和数据库服务名由运行环境提供。

目录结构：

```text
drivers/
  mysql8.properties
  mysql-connector-java-8.0.28.jar
```

```properties
id=mysql8
databaseType=MYSQL
driverClass=com.mysql.cj.jdbc.Driver
classpath=mysql-connector-java-8.0.28.jar
urlPrefixes=jdbc:mysql:
urlTemplate=jdbc:mysql://${host}:${port}/${database}
priority=20
serverVersionRange=[5.7,9.0)
driverPackages=com.mysql.cj,com.mysql
defaultProperties=useSSL=false;serverTimezone=UTC;connectTimeout=1000
```

应用代码显式创建 Loader。`connect` 会读取 descriptor、按 `driverId` 选择驱动、创建隔离 ClassLoader，并返回 `ConnectionProvider`：

```java
JdbcDriverLoader loader = new JdbcDriverLoader();
Properties connectionProperties = new Properties();
connectionProperties.setProperty("useSSL", "false");
DatabaseConnectionInfo sourceConfig = new DatabaseConnectionInfo(DatabaseType.MYSQL,
    "localhost", 3306, "source_db", System.getenv("MYSQL_USER"),
    System.getenv("MYSQL_PASSWORD"), null, connectionProperties); // null: 按 priority 自动选择
DatabaseConnectionInfo targetConfig = new DatabaseConnectionInfo(DatabaseType.MYSQL,
    "localhost", 3306, "target_db", System.getenv("MYSQL_USER"),
    System.getenv("MYSQL_PASSWORD"), "mysql8", connectionProperties); // 显式选择版本
ConnectionProvider sourceConnection = loader.connect(sourceConfig);
ConnectionProvider targetConnection = loader.connect(targetConfig);

try {
    EtlResult result = EtlTask.builder()
        .source(new JdbcTableSource(sourceConfig, "source_table", loader, 1000))
        .target(new JdbcTableTarget(targetConfig, "target_table", loader))
        .targetMode(TargetMode.REPLACE)
        .errorPolicy(ErrorPolicy.FAIL_FAST)
        .build()
        .run();
    if (result.getStatus() != EtlStatus.SUCCESS) {
        throw new IllegalStateException("ETL failed: " + result.getErrors());
    }
} finally {
    // EtlTask 会关闭 Source/Target 持有的 provider；loader 最后关闭。
    loader.close();
}
```

不指定 `driverId` 时可以使用自动模式：Loader 按 `databaseType`、URL 前缀和 `priority` 选择候选驱动，并在连接成功后校验 `serverVersionRange`。显式指定 `driverId` 时不会回退到其他驱动。

驱动 JAR 本质上可以执行任意代码。`drivers` 目录必须是集成环境信任和可控的目录，不应直接允许 Web 用户上传并加载驱动。

## 并发执行与取消

SchemaLoom 不在 `EtlTask` 内部创建线程。可以使用应用自己的线程池，或使用内置的有界 `LocalTaskExecutor`：

```java
try (LocalTaskExecutor executor = new LocalTaskExecutor(4, 100)) {
    Future<EtlResult> future = executor.submit(task);
    EtlResult result = future.get();
}
```

需要感知进度时可注册 `EtlTaskListener`。监听器回调在任务线程同步执行：

```java
EtlTask task = EtlTask.builder()
    .source(source)
    .target(target)
    .listener(new EtlTaskListener() {
        public void onProgress(Object context, EtlProgress progress) {
            System.out.println(progress.getRead() + "/" + progress.getTotal());
        }
    })
    .build();
```

调用 `Future.cancel(true)` 后，任务会在批次边界检查中断并返回 `CANCELLED`。队列满时会抛出明确的拒绝异常。调度、重试、超时和任务持久化由宿主应用负责。任务结束时会关闭 `Source` 和 `Target`；使用 `JdbcTableSource` / `JdbcTableTarget` 时不要再关闭它们内部的连接。

## 扩展接入

新增数据格式时，实现普通 `Source` 或 `Target` 即可：

```java
public final class MySource implements Source {
    public RecordSchema schema() { /* 返回稳定 Schema */ }
    public void read(BatchConsumer consumer) { /* 分批产生 RecordBatch */ }
    public void close() { /* 释放资源 */ }
}
```

扩展实现应遵守以下约定：

- `RecordBatch` 中的记录必须使用同一个 `RecordSchema`。
- `Target.prepare` 必须先于 `write` 调用。
- `write` 返回实际成功和失败的数量；不可恢复的错误通过异常报告。
- `Target.close` 是提交点：带两阶段语义的目标（临时表、`.part`）在 `close(boolean commit)` 时按 commit 决定「换表 / 覆盖正式文件」还是只做清理。`EtlTask` 以 `commit = 状态为 SUCCESS/PARTIAL` 单点决策并传给 `close`；commit 是唯一决策点，实现必须无条件服从，不得依据内部失败状态否决。不经 `EtlTask` 的直接调用方调无参 `close()` 时，采用保守默认：本目标发生过异常视为 `close(false)`，否则等价 `close(true)`——try-with-resources 的异常收尾路径因此不会提交半截数据。
- 重写 `close(boolean)` 的实现不得反过来调用 `close()`（会无限递归），应由 `close()` 委托 `close(!writeFailed)` 这类保守默认；`close` 应可重复调用，并释放连接、文件句柄等资源；commit 为 false 时不得改动已有数据。
- 不需要注册 SPI、`ServiceLoader` 或框架上下文。

## 数据类型归一化

`LogicalType` 只描述字段语义，不能保证不同 Source 返回相同的 Java 对象。例如同为 `TIMESTAMP`，JDBC 可能返回驱动对象，XLSX 可能返回日期序列号，CSV 只有文本。直接把 Source 值交给 Target 写入，会依赖目标驱动或文件库的猜测，容易出现写入失败、精度丢失或时区语义丢失。

SchemaLoom 将转换放在 Source 和 Target 边界，任务、Transformer 和 `DataRecord` 中间只流转标准 Java 类型：

例如，`TIMESTAMP` 在 CSV 中是 `2026-08-14T10:30:00` 这样的文本，在 XLSX 中可能是日期序列号，在 JDBC 中可能是 `Timestamp` 或驱动对象；进入 `DataRecord` 前都会变成 `LocalDateTime`。写出时再分别变成 ISO-8601 文本、Excel 日期值或 `setTimestamp` 参数。

同理，`BINARY` 在 CSV/XLSX 中使用 Base64 文本，在 `DataRecord` 中始终是 `byte[]`；`DECIMAL` 在外部可能是文本或数字单元格，在 `DataRecord` 中始终是 `BigDecimal`。

```text
CSV 文本 / XLSX 单元格 / JDBC 驱动对象
                  |
                  | Source：按 LogicalType 解码
                  v
        SchemaLoom 标准 Java 值
  LocalDate / LocalDateTime / BigDecimal / byte[] ...
                  |
                  | DataRecord：校验值类型
                  v
        Transformer：只处理标准值
                  |
                  | Target：按目标格式编码
                  v
CSV 文本 / XLSX 单元格 / JDBC 类型化参数
```

### 新增逻辑类型

新增类型必须先在 `LogicalTypeCatalog` 创建完整 `LogicalTypeDefinition`，明确标准 Java 类型、文本/XLSX/JDBC 的读写规则和 JDBC `NULL` 类型。随后在每个 `DatabaseDialect` 显式声明支持或 `unsupported()`。Catalog 和方言都有完整性检查：遗漏注册会立即失败，不能依赖 `default` 分支静默降级。

`DatabaseTypeMapping` 的声明分三档：`supported(ddlType)`（DDL 换类型名、绑定跟随逻辑类型）；`degraded(ddlType, to)`（语义有损，DDL 与绑定一起降级并输出告警）；在 `supported` 上追加 `nullBindAs(sqlType)`（语义无损、仅覆盖 null 绑定的 JDBC 类型码，用于目标老驱动不认识逻辑类型原生类型码的场景，如 Oracle `NUMBER(1)` 上的 BOOLEAN——ojdbc 19c 拒绝 `setNull(Types.BOOLEAN)`，实测见问题台账 C10）。

### 新增 Source 或 Target

新 Source 负责读取外部原始值，并按字段调用 `LogicalTypeCatalog.get(field.getLogicalType())` 解码后再创建 `DataRecord`。新 Target 只读取 `DataRecord` 的标准值，按字段调用 Catalog 编码，并在 `prepare` 阶段声明或检查不支持的逻辑类型。Source/Target 不应各自维护 `LogicalType` 的 `switch` 或重复实现类型转换。

## 测试

建议的调用测试清单：

1. 元数据：验证数据库信息、Catalog/Schema 列表、表模式筛选、单表列和主键读取。
2. ETL 成功：验证 `SUCCESS`、读取数、写入数和目标结构。
3. 字段映射：验证重命名、字段选择、顺序变化和主键映射。
4. 异常策略：分别验证三种 `ErrorPolicy` 及 `PARTIAL`/`FAILED` 状态。
5. 资源释放：验证正常结束、异常结束和取消后连接均已释放。
6. 安全：连接参数从环境变量或密钥管理系统注入，不在日志输出密码。

运行默认单元测试：

```bash
mvn test
```

容器集成测试按数据库依次执行，先在本地设置一次性测试密码。Oracle 与 SQL Server 同时运行可能超过 Podman 虚拟机的内存限制；测试驱动 JAR 须与 `drivers` 目录中的描述文件同目录。

MySQL 8：

```powershell
$env:SCHEMALOOM_IT_MYSQL_PASSWORD = "<本地一次性测试密码>"
.\scripts\start-mysql-integration.ps1
$env:SCHEMALOOM_IT_MYSQL_HOST = "localhost"
$env:SCHEMALOOM_IT_MYSQL_PORT = "13306"
$env:SCHEMALOOM_IT_MYSQL_DATABASE = "schemaloom_it"
$env:SCHEMALOOM_IT_MYSQL_USER = "schemaloom"
$env:SCHEMALOOM_IT_MYSQL_DRIVER_ID = "mysql8"
mvn -Pintegration "-Dtest=JdbcEtlIntegrationTest" test
.\scripts\stop-mysql-integration.ps1
```

MariaDB 11.4（独立的 `DatabaseType.MARIADB`，使用官方 Connector/J 3.5.10）：

将 `mariadb-java-client-3.5.10.jar` 放入仓库 `drivers` 目录，与 `mariadb114.properties` 同目录；不提交驱动 JAR。默认端口为 3306，URL 为 `jdbc:mariadb://host:port/database`。内置描述的服务端版本范围为 `[11.4,11.5)`；其他版本需提供对应描述并自行验证。

```powershell
$env:SCHEMALOOM_IT_MARIADB_PASSWORD = "<本地一次性测试密码>"
.\scripts\start-mariadb-integration.ps1
$env:SCHEMALOOM_IT_MARIADB_HOST = "localhost"
$env:SCHEMALOOM_IT_MARIADB_PORT = "13307"
$env:SCHEMALOOM_IT_MARIADB_DATABASE = "schemaloom_it"
$env:SCHEMALOOM_IT_MARIADB_USER = "schemaloom"
$env:SCHEMALOOM_IT_MARIADB_DRIVER_ID = "mariadb114"
try {
    mvn -Pintegration "-Dtest=MariaDbIntegrationTest" test
} finally {
    .\scripts\stop-mariadb-integration.ps1
}
```

容器绑定 `127.0.0.1:13307`，镜像为 `docker.io/library/mariadb:11.4`；该标签会随补丁更新，复现结果时应同时记录实际服务端版本与镜像摘要。脚本通过环境变量传递密码，不输出凭据。测试验证官方驱动、catalog 范围、主键/索引/注释/自增和生成列元数据、统计、REPLACE/APPEND、默认值、DECIMAL 和视图迁移；测试结束清理专用表和视图。MariaDB 使用独立方言，当前迁移表注释，字段注释仅采集、不迁移。本次通过 DaoCloud 代理取得 MariaDB 11.4.13 镜像，使用官方 Connector/J 3.5.10 完成本地 Podman 真实集成验证，全部断言通过；已覆盖主键 PRIMARY 索引不会重复创建的场景。未设置主机变量时跳过测试，设置主机后缺少其他必填配置会失败。

Oracle Free 26ai，测试密码至少 8 位，建议仅使用字母、数字和下划线（初始化脚本会将密码嵌入 SQL）；测试用户需有 `CREATE SEQUENCE` 权限以创建 identity 列：

```powershell
$env:SCHEMALOOM_IT_ORACLE_PASSWORD = "<本地一次性测试密码>"
.\scripts\start-oracle-integration.ps1
$env:SCHEMALOOM_IT_ORACLE_HOST = "localhost"
$env:SCHEMALOOM_IT_ORACLE_PORT = "11521"
$env:SCHEMALOOM_IT_ORACLE_DATABASE = "FREEPDB1"
$env:SCHEMALOOM_IT_ORACLE_DRIVER_ID = "oracle23"
$env:SC_WITHOUT_DATABASE_PLUGIN = "oracle"
mvn -Pintegration "-Dtest=OracleEtlIntegrationTest" test
.\scripts\stop-oracle-integration.ps1
```

SQL Server 2022：

```powershell
$env:SCHEMALOOM_IT_SQLSERVER_PASSWORD = "<本地一次性复杂密码>"
.\scripts\start-sqlserver-integration.ps1
$env:SCHEMALOOM_IT_SQLSERVER_HOST = "localhost"
$env:SCHEMALOOM_IT_SQLSERVER_PORT = "11433"
$env:SCHEMALOOM_IT_SQLSERVER_DATABASE = "master"
$env:SCHEMALOOM_IT_SQLSERVER_DRIVER_ID = "sqlserver2022"
Remove-Item Env:SC_WITHOUT_DATABASE_PLUGIN -ErrorAction SilentlyContinue
mvn -Pintegration "-Dtest=SqlServerEtlIntegrationTest" test
.\scripts\stop-sqlserver-integration.ps1
```

PostgreSQL 16：

```powershell
    .\scripts\start-postgresql-integration.ps1
$env:SCHEMALOOM_IT_POSTGRESQL_HOST = "localhost"
$env:SCHEMALOOM_IT_POSTGRESQL_PORT = "15432"
$env:SCHEMALOOM_IT_POSTGRESQL_DATABASE = "schemaloom_it"
$env:SCHEMALOOM_IT_POSTGRESQL_USER = "schemaloom"
$env:SCHEMALOOM_IT_POSTGRESQL_PASSWORD = "<本地一次性测试密码>"
$env:SCHEMALOOM_IT_POSTGRESQL_DRIVER_ID = "postgresql16"
mvn -Pintegration "-Dtest=PostgreSqlIntegrationTest" test
.\scripts\stop-postgresql-integration.ps1
```

DB2（IBM Db2 Community 容器，默认数据库 `BLUDB`，默认端口 `50000`）：

将 DB2 JDBC 驱动 JAR（如 `db2-jcc.jar`）放入仓库 `drivers` 目录，与 `db2.properties` 同目录；不提交驱动 JAR。默认端口为 50000，URL 为 `jdbc:db2://host:port/database`。内置描述的服务端版本范围为 `[11.0,12.0)`。

```powershell
$env:SCHEMALOOM_IT_DB2_PASSWORD = "<本地一次性测试密码>"
.\scripts\start-db2-integration.ps1
$env:SCHEMALOOM_IT_DB2_HOST = "localhost"
$env:SCHEMALOOM_IT_DB2_PORT = "15000"
$env:SCHEMALOOM_IT_DB2_DATABASE = "BLUDB"
$env:SCHEMALOOM_IT_DB2_USER = "db2inst1"
$env:SCHEMALOOM_IT_DB2_DRIVER_ID = "db2"
mvn -Pintegration "-Dtest=Db2IntegrationTest" test
.\scripts\stop-db2-integration.ps1
```

容器绑定 `127.0.0.1:15000`，镜像为 `icr.io/db2_community/db2:latest`；首次启动需要较长时间初始化（约 2-5 分钟）。DB2 容器需要 rootful Podman 或 Docker 环境（rootless 模式不支持 DB2 引擎启动），脚本已配置 `--privileged`、`--security-opt label=disable` 和 `--shm-size=2g`。脚本通过环境变量传递密码，不输出凭据。测试验证连接、表/Schema 元数据、identity 和生成列、DECIMAL/时间值、统计、APPEND/REPLACE、视图迁移及临时表清理。未设置主机变量时跳过测试。DB2 不支持 `TIME WITH TIME ZONE` 和 `TIMESTAMP WITH TIME ZONE`，时区类型降级为 `TIME` 和 `TIMESTAMP`。

DM（达梦，社区容器镜像，默认端口 `5236`）：

将 DM JDBC 驱动 JAR（`DmJdbcDriver8.jar`）放入仓库 `drivers` 目录，与 `dm.properties` 同目录；不提交驱动 JAR。默认端口为 5236，URL 为 `jdbc:dm://host:port/database`。内置描述的服务端版本范围为 `[7.0,)`。

```powershell
$env:SCHEMALOOM_IT_DM_PASSWORD = "<本地一次性测试密码>"
.\scripts\start-dm-integration.ps1
$env:SCHEMALOOM_IT_DM_HOST = "localhost"
$env:SCHEMALOOM_IT_DM_PORT = "15236"
$env:SCHEMALOOM_IT_DM_DATABASE = "DAMENG"
$env:SCHEMALOOM_IT_DM_USER = "SYSDBA"
$env:SCHEMALOOM_IT_DM_DRIVER_ID = "dm"
mvn -Pintegration "-Dtest=DmIntegrationTest" test
.\scripts\stop-dm-integration.ps1
```

容器绑定 `127.0.0.1:15236`，镜像为 `docker.io/xuxuclassmate/dameng:20251203`。启动脚本会自动从容器提取 JDBC 驱动到 `drivers` 目录。使用默认用户 `SYSDBA`，密码通过环境变量传递。测试验证连接、表/Schema 元数据、IDENTITY 自增列和生成列、DECIMAL 值、统计、APPEND/REPLACE、视图迁移及临时表清理。未设置主机变量时跳过测试。达梦支持 `TIME WITH TIME ZONE` 和 `TIMESTAMP WITH TIME ZONE`。

KingbaseES（人大金仓，本地镜像 `localhost/kingbase:V009R001C010`，默认端口 `54321`）：

将 KingbaseES JDBC 驱动 JAR（`kingbase8-8.6.0.jar`）放入仓库 `drivers` 目录，与 `kingbase8.properties` 同目录；不提交驱动 JAR。默认端口为 54321，URL 为 `jdbc:kingbase8://host:port/database`。内置描述的服务端版本范围为 `[8.0,)`。

```powershell
$env:SCHEMALOOM_IT_KINGBASE_PASSWORD = "<本地一次性测试密码>"
.\scripts\start-kingbase-integration.ps1
$env:SCHEMALOOM_IT_KINGBASE_HOST = "localhost"
$env:SCHEMALOOM_IT_KINGBASE_PORT = "14321"
$env:SCHEMALOOM_IT_KINGBASE_DATABASE = "kingbase"
$env:SCHEMALOOM_IT_KINGBASE_USER = "system"
$env:SCHEMALOOM_IT_KINGBASE_DRIVER_ID = "kingbase8"
mvn -Pintegration "-Dtest=KingbaseIntegrationTest" test
.\scripts\stop-kingbase-integration.ps1
```

容器绑定 `127.0.0.1:14321`，镜像为 `localhost/kingbase:V009R001C010`。使用默认用户 `system`，密码通过环境变量传递。测试验证连接、表/Schema 元数据、IDENTITY 自增列和生成列、DECIMAL 值、统计、APPEND/REPLACE、视图迁移及临时表清理。未设置主机变量时跳过测试。KingbaseES 支持 `TIME WITH TIME ZONE` 和 `TIMESTAMP WITH TIME ZONE`。

GBase 8a（本地镜像 `localhost/gbase8a:9.5.3-free`，默认端口 `5258`）：

将 GBase JDBC 驱动 JAR（`gbase-connector-java-9.5.0.10-build1-bin.jar`）放入仓库 `drivers` 目录，与 `gbase8a.properties` 同目录；不提交驱动 JAR。默认端口为 5258，URL 为 `jdbc:gbase://host:port/database`。内置描述的服务端版本范围为 `[9.5,)`。默认安装的 GBase 8a 为 root cluster 模式，连接与 DDL 均无需指定虚拟集群；若目标集群启用了虚拟集群（VC），则必须在 URL 追加 `?vcName=<vc名>`（否则服务端返回 `No VC selected.`），同时 `gbase8a.properties` 的 `urlTemplate`、集成测试的 `SCHEMALOOM_IT_GBASE_VC` 以及启动脚本中的 DDL 都需按该 VC 名调整。

```powershell
$env:SCHEMALOOM_IT_GBASE_PASSWORD = "<本地一次性测试密码>"
.\scripts\start-gbase-integration.ps1
$env:SCHEMALOOM_IT_GBASE_HOST = "localhost"
$env:SCHEMALOOM_IT_GBASE_PORT = "15258"
$env:SCHEMALOOM_IT_GBASE_DATABASE = "schemaloom_it"
$env:SCHEMALOOM_IT_GBASE_USER = "schemaloom"
$env:SCHEMALOOM_IT_GBASE_DRIVER_ID = "gbase8a"
# 仅当集群启用了虚拟集群时才需要设置（默认安装为 root cluster 模式，无 VC）
# $env:SCHEMALOOM_IT_GBASE_VC = "vc0"
mvn -Pintegration "-Dtest=GbaseIntegrationTest" test
.\scripts\stop-gbase-integration.ps1
```

容器绑定 `127.0.0.1:15258`，镜像为 `localhost/gbase8a:9.5.3-free`。容器需要 `--privileged` 模式运行。启动脚本会在容器内完成集群初始化、建立 distribution、初始化 nodedatamap，并创建测试库 `schemaloom_it` 与用户 `schemaloom`（可用 `SCHEMALOOM_IT_GBASE_DATABASE` / `SCHEMALOOM_IT_GBASE_USER` 覆盖），最后校验集群与测试库可用。密码通过环境变量传递，且不应包含单引号。测试验证连接、表/Schema 元数据、AUTO_INCREMENT 自增列、DECIMAL 值（精度上限 38）、统计、APPEND/REPLACE、视图迁移及临时表清理。未设置主机变量时跳过测试。

GBase 8a 存在以下限制，测试用例与方言实现已相应适配：

- 不支持生成列（`GENERATED ALWAYS AS` 语法直接报错）。`GBase8aDialect` 在迁移含生成列的表时显式抛出异常，而不是产出无法执行的 DDL；集成测试不使用生成列。
- 默认禁止在 `INSERT` 中显式指定自增列的取值（报 `auto-increment column should not be specified in insert`）。`GBase8aDialect` 通过会话级参数 `_gbase_auto_increment_allow_insert` 在写入前后成对开启/关闭（作用等价于 SQL Server 的 `SET IDENTITY_INSERT`），从而在迁移中保留源表主键值；该参数为会话级，依赖同一次写入复用同一连接。
- JDBC 驱动的 `DatabaseMetaData.getTables()` / `getColumns()` 不填充 `REMARKS`，表与列注释无法经元数据读取（`information_schema` 中有值），因此元数据测试不断言注释内容。
- 不支持 `TIME WITH TIME ZONE` 和 `TIMESTAMP WITH TIME ZONE`，时区类型降级为 `TIME` 和 `DATETIME`。
- 默认安装为 root cluster 模式，不存在虚拟集群 `vc0`；连接、DDL 与 `gcadmin distribution` 均无需指定 VC。
- 安装脚本生成的 gnode/gcluster 内存与线程参数按大内存物理机计算（如 `max_heap_table_size=160GB`、`thread_pool_size=512`），在受限容器内存下会导致排序类查询失败（报 `Failed to query in gnode` / `can't get datasession` / `Failed to get CommonTaskQueue`）。
- `gcadmin distribution` 只接受 `<rack><node ip="..."/></rack>` 形式的 `gcChangeInfo.xml`，写成 `<server ip="..."/>` 会被拒绝并报 `error format for distribution in xml file content`；`d 0`（不生成备份分片）会触发交互确认，必须喂入 `Y`，否则命令会一直等待标准输入直到超时。建库前必须执行 `initnodedatamap`，否则报 `nodedatamap is not initialized`。
- 实例目录为 `/opt/<节点 IP>`，而 podman 重启容器后 IP 可能漂移；一旦漂到别的地址，服务会加载历史残留的旧实例目录，导致库、用户全部「消失」（曾漂回 `10.88.0.2` 后加载了 VC 模式的旧实例。因此启动脚本用 `--ip` 固定容器 IP，默认为 `10.88.0.10`，可用 `SCHEMALOOM_IT_GBASE_NODE_IP` 覆盖。
- 重启已存在的容器**不会**自动拉起 GBase 服务，需手工执行（必须先加载 profile，否则 `gcluster_services` 会 `command not found`）：

  ```bash
  podman start schema-loom-gbase-it
  podman exec schema-loom-gbase-it bash -c "su - gbase -c '. /home/gbase/.gbase_profile; gcluster_services all start'"
  ```

以上容器侧问题（内存参数、XML 格式、喂 `Y`、`initnodedatamap`、实例目录探测、建库建用户）均已固化在 `start-gbase-integration.ps1` 中。

Oracle 和 SQL Server 的容器测试验证已存在目标表的 `APPEND`、表元数据及统计；MySQL 和 PostgreSQL 的测试验证 `REPLACE`、表元数据、统计及视图迁移。Oracle 的 `SC_WITHOUT_DATABASE_PLUGIN` 使当前 SchemaCrawler 使用通用 JDBC 模式，以便采集 Free 26ai 普通用户的表。Oracle 视图定义迁移仍受当前 SchemaCrawler/Oracle LONG 定义读取限制，未列为通过项。SQL Server 视图定义读取会提取纯 SELECT 定义后再创建目标视图。不要把真实凭据提交到仓库。

当前真实容器测试验证四库的连接、表迁移和命名空间元数据；MySQL、PostgreSQL 额外验证 `REPLACE`、DECIMAL 值、自增/生成列及索引或注释，SQL Server、Oracle 验证 identity 与计算/虚拟列元数据，XLSX→MySQL 验证时间值写入。`DialectTest` 和 `MetadataQueryTest` 补充 SQL 生成及命名空间规则。二进制、时区类型及四库完整类型值往返尚未纳入真实测试。
## 性能测试

```powershell
mvn -Pperformance test
```

该 Profile 生成并处理 1,000,000 条记录，只保留当前批次，默认单测不会执行此检查。


不要把真实凭据提交到仓库。配置 `SCHEMALOOM_IT_MYSQL_DRIVER_ID` 后，测试会从 classpath 的 `drivers` 资源目录加载 descriptor 和 JAR，并通过 `JdbcDriverLoader.connect(...)` 创建源连接、目标连接和校验连接。集成测试会创建并清理 `schemaloom_source`、`schemaloom_target` 测试表。

## 功能规划

以下内容属于规划，不代表当前版本已经实现：

1. 完善 CSV/XLSX 的边界测试、百万行内存占用测试和更多数据库契约测试。
2. 增加更多 JDBC 驱动共存场景和不同数据库版本的真实集成验证。
3. 补充自动重试、断点恢复、暂停和完整生命周期 Listener。
4. 增强 Schema 演进、默认值、identity、注释、索引、外键和检查约束的复制能力。
5. 发布稳定版本和版本化 API 文档，并评估 Java 17、SchemaCrawler 17 与 Spring JDBC 6 的升级。

Java 17 升级说明见 [`MIGRATING_TO_JAVA_17.md`](doc/MIGRATING_TO_JAVA_17.md)。

## 安全边界

- 连接字符串、用户名和密码由宿主应用提供；不要在日志、源码或提交记录中保存密钥。
- `JdbcQuerySource` 使用参数列表传值，不要通过字符串拼接构造用户输入的 SQL。
- 表名、Schema 名和驱动目录属于配置边界，应在进入任务前完成白名单校验。
- 错误消息会做有限脱敏，但集成方仍应审查日志与异常上报链路。
- 使用 `JdbcDriverLoader` 时，只加载经过审计、来源可信的驱动 JAR。
- 同一个 `ConnectionProvider` 不应被多个并发任务共享，除非调用方自行保证所有 JDBC 操作串行化。

## 贡献与许可

提交 Issue 或 Pull Request 前，请先确认改动范围、测试方式和兼容性影响。新增行为应补充对应测试，文档中的示例应与公开 API 保持一致。

本项目以 [Apache License 2.0](LICENSE) 发布。

## 关于catalog/schema
不同数据库对“库、模式、表”的定义不同：

| 数据库 | catalog | schema | 示例 |
|---|---|---|---|
| MySQL | 数据库名 | 通常为空 | `shop.orders` |
| Oracle | 通常为空 | 用户/模式 | `APP.ORDERS` |
| SQL Server | 数据库名 | 如 `dbo` | `shop.dbo.orders` |
| DB2 | 通常为空 | 用户/模式（未指定时回退到数据库名） | `BLUDB.MYSCHEMA.ORDERS` |
| DM（达梦） | 通常为空 | 用户/模式（未指定时回退到数据库名） | `DAMENG.SCHEMALOOM.ORDERS` |
| KingbaseES（人大金仓） | 数据库名 | `public`（与 PostgreSQL 一致） | `kingbase.public.ORDERS` |
| GBase 8a | 数据库名 | 通常为空 | `gbase.orders` |

### 标识符引用与大小写

各方言只声明「引用符 + 大小写策略」，具体处理（引用、剥引号、按点号切分、取末段、输入层规范化）统一由 `Identifiers` 完成，无需在调用侧区分数据库。

- **引用符**：MySQL / MariaDB / GBase 8a 用反引号；其余用双引号。SQL Server 生成 SQL 时仍用双引号，但**解析**时同时接受 T-SQL 惯用的 `[db].[dbo].[t]`。
- **大小写**：DB2 / 达梦 / Oracle 未加引号的标识符按大写存储，由 `DatabaseConnectionInfo` 对 **catalog、schema、table 三段统一大写化**（不只表名，否则形如 `"sl_source"."USER_INFO"` 的 SQL 在 Oracle 上会因大小写敏感报 `ORA-00942`）；PostgreSQL / KingbaseES / MySQL 系 / SQL Server 不改写。**需要精确保留大小写时用双引号（或 SQL Server 的方括号）包裹**（如 `info.table("\"mytable\"")`），此时跳过规范化。
- **限定名切分**：按点号切分时**引号内的点号不切**，且保留空段——`"a.b"."t"` 解析为 schema `a.b` + 表 `t`（不是三段），`db..t` 保留空模式段语义。
- **SQL Server 改名**：`sp_rename` 的源对象名保留逐段引号（`EXEC sp_rename N'"dbo"."E11.DOT_RN"', N'E11.DOT_NEW'`），否则裸点号会被当成「库.模式.表」而找不到对象；新名字必须是裸名，加方括号会被当成名字的一部分。


## 核心功能&BUG TODO
- CSV 配置：自定义quote、escape
- 代码审计：所有逻辑均正确关闭已打开资源
- 其他数据源支持：PGSQL、MONGO、JSON

## 优化TODO
- loader、provider、connection、source、target 、task，一环套一环，需简化资源释放和引用关系
- 资源配额：连接、内存、线程、文件限制
- CsvSource/CsvTarget 支持多行引号字段:CsvSource.read() 使用 r.readLine() 逐行读取，parse() 也只处理单行。当 CSV 字段包含换行符（如 "line1\nline2"），会导致解析错乱。同时 CsvTarget.escape() 不检测字段值中的换行符，也不会用引号包裹，导致写出的 CSV 不可被标准解析器读取。
- 支持指定数据库编码、内容编码
- 大字段深入：公开 API 见「EtlTask API 参考 / JDBC 大字段策略」（默认跳过标准二进制类型 BLOB、VARBINARY、LONGVARBINARY、BINARY）；未完成工作例如 STREAM，参考 [`doc/LARGE_FIELD_PROCESSING_STATUS.md`](doc/LARGE_FIELD_PROCESSING_STATUS.md)。

## 低优先级TODO
- 数据冲突处理：目标表已存在主键冲突的数据时，可选策略：忽略（ISOLATE_AND_CONTINUE已支持）、失败（FAIL_FAST已支持）、更新/覆盖（TODO）
- JDBC Source：指定部分字段、参数化WHERE过滤条件配置（包含增量ETL功能）
- 异库/跨数据库类型的视图定义迁移
- MYSQL 字段注释迁移
- 外键迁移：doc/FOREIGN_KEY_MIGRATION_PLAN.md
- 方言适配特殊类型的索引迁移：FULLTEXT、位图、函数索引等等
- 临时表/分区表/存储过程/函数/触发器/sequence，明确短期不支持
- XLS流式读取
