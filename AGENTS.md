# AGENTS.md

面向 AI agent 的协作指南。2026-09-10 对照代码及本地审查更新。代码永远比文档更可信；“目标职责”不代表当前实现已满足。

当前修复范围与验收标准见 [docs/development-plan.md](docs/development-plan.md)。本次更新仅修改文档，计划中的代码修复均未实施。

## 设计哲学(最高优先级,违反即架构腐化)

1. **模块独立** - 模块边界即依赖边界,严禁跨层。
2. **IR 是唯一真相源** - 每个后端必须消费 IR,任何后端不得直接依赖 Spark ParseTree / ANTLR tree。
3. **Parser 只 parse** - 只产 parse-tree,不做任何逻辑。
4. **Analyzer 只 resolve** - 标识符解析、类型推导、函数解析、Catalog 查询。**Generator 默认 IR 已被 Analyzer 解析过。**
5. **Generator 只 serialize** - IR -> SQL 串,无状态,不查 Catalog、不解名、不重写。
6. **Executor 只 execute** - 跑 SQL,返回结果,不碰 IR。
7. **Catalog 只存元数据** - databases/schemas/tables/columns/function lookup。**禁止**执行 SQL、访问 JDBC、生成 DuckDB SQL、存 runtime 执行状态。
8. **Metadata 与 Runtime 分离** - Catalog 是逻辑元数据(Table/Column/View);DuckDB 是物理执行(CREATE TABLE/INSERT/SELECT)。两层不混。

## 这是什么

LocalSQL:解析 Spark SQL 3.2.0 并在 DuckDB 中执行的本地 SQL Sandbox，不是 Spark 执行引擎。当前流水线:

```
Spark SQL
   ↓
ANTLR parse
   ↓
Common IR (唯一真相源)
   ↓
Analyzer (已接入，名称与类型绑定未完成)
   ↓
Rewrite (已接入，转换逻辑仍有一部分位于 Generator)
   ↓
DuckDB SQL
   ↓
DuckDB execute
```

目标是无需部署 Spark/Hadoop/Hive 服务即可在本地跑数据仓库 SQL。已有 DQL、基础 DML/DDL、文件库导入/加载、进程内 UDF/UDTF 路径；仍有正确性及打包缺口，不能声称与 Spark 语义一致。

**StarRocks 方言（M0–M4 已完成）**：连接时经 JDBC URL session var 指定（`;sql_dialect=starrocks`），独立前端（3.5.21 双 g4 verbatim + `localsql-starrocks` 三 builder）产出同一 IR，下游 Analyzer/Rewrite/Generator/Executor 方言无感知。前端仅 DQL；管理语句由 `AdminStatementHandler` 按方言优先分发。三态兼容矩阵与验证证据见 [docs/starrocks-compat.md](docs/starrocks-compat.md)，设计决策见 [docs/starrocks-compat-plan.md](docs/starrocks-compat-plan.md)。

本地说明以 README、README.zh-CN、docs/usage.md 和开发计划为入口；。代码优先，不要求先访问外部设计文档。

## 构建与运行

- **必须 Java 21**(`maven.compiler.release=21`)。IntelliJ 的 `.idea/misc.xml` 可能显示 JDK 24 - 忽略,以 Maven 配置为准。
- 同时检查 `java -version` 与 `mvn -version`；两者可能使用不同 JDK，审查中 Maven 默认使用了 Java 24，需显式选择 Java 21。
- 多模块 Maven,根目录有父 pom。完整构建:`mvn clean package -DskipTests`
- 运行 demo(启动运行时,在 10000 端口监听 HiveServer2 Thrift,跑一个 JOIN/GROUP BY 样例查询):
  ```
  java -jar localsql-app/target/runtime.jar
  ```
  进程持续监听 Thrift 端口（Main 阻塞等待，shutdown hook 调用 stop）。可用参数覆盖默认端口 10000。
- `Main` 支持 `--import-ddl` / `--out` / `--load` / `--schema` / `--manifest` / `--failures` / `--udf-config` / `--function-map`。导入失败清理基于导入前物理表快照，只使用可丢弃副本。打包的 `runtime.jar` 已携带 Hive 运行依赖（shade 产物含 hive-exec/hadoop-common/woodstox；compile 模块不引入 Hive），`RuntimeJarUdfArtifactIT`（failsafe，`integration-test` 阶段）以真实子 JVM + 外置 fixture UDF JAR 验证。

## 模块边界

主要内部依赖关系（省略重复直依赖与通用日志/测试依赖；实际以各模块 pom 为准）:

```
app -> {thrift, udf-runtime, parser, ir, spark, analyzer, rewrite, catalog, duckdb}
thrift -> {spark, starrocks, parser, duckdb, catalog, analyzer, rewrite, udf-api}
spark -> {parser, ir}
starrocks -> {parser, ir}
analyzer -> {ir, catalog}
rewrite -> {ir, udf-api}
duckdb -> {ir, catalog}
catalog -> ir
udf-api -> ir
udf-runtime -> udf-api (+ Hive API provided, YAML)
parser -> (antlr runtime only)
ir -> (nothing)
```

- `localsql-parser` - ANTLR4 语法 + `SparkSqlParser` 入口。**只有 parse-tree,不做任何逻辑。**
- `localsql-ir` - 公共 IR。`Relation` 和 `Expression` 当前是 abstract class，不是 sealed 层级；`Statement` 表示顶层语句；`IrVisitor` 做开放递归。**严禁依赖 Spark 或 ANTLR。** IR 是唯一真相源，任何后端不得绕过 IR 直接读 parse-tree。
- `localsql-spark` - `SparkAstBuilder` 把 ParseTree 转成 IR。`SparkExpressionBuilder` 和 `SparkDataTypeBuilder` 是 package-private 辅助类。
- `localsql-starrocks` - StarRocks ParseTree -> IR 的镜像三 builder（Ast/Expression/Type，均 DQL-only）。方言差异在前端归一（双引号字符串、`LIMIT a,b`、`MINUS`、DATETIME/LARGEINT、CONVERT、三段名剥 catalog 前缀）；专属语法（QUALIFY/PIVOT/LATERAL/时态查询/BITMAP 族）显式拒绝。
- `localsql-catalog` - 纯逻辑元数据 + 持久化抽象，`LinkedHashMap` 缓存，配置 `CatalogStore` 后持久化。A2 已完成：`RuntimeInfo` 独立为 `RuntimeStore` 接口（Catalog 只存逻辑元数据）；`renameTable` 只做逻辑重命名，不再修补 SQL 字符串；写路径统一走 `CatalogService`（SET/UNSET TBLPROPERTIES 已收编），`registerTable` 对重复注册显式报错。
- `localsql-duckdb` - Generator、JDBC Executor、`DuckDbCatalogStore` 和内置 Java 函数注册。当前 Generator 仍包含表达式重写；目标迁移至 Rewrite 后只序列化 IR。
- `localsql-udf-api` - UDF 定义、注册表、批数据与 Gateway 接口，不包含 Hive 执行实现。
- `localsql-udf-runtime` - 进程内 Hive UDF/GenericUDF/GenericUDTF 适配。独立 Gateway JVM 尚未实现，不能把 classloader 当作进程隔离或可靠超时机制。
- `localsql-thrift` - `SqlPipeline` 编排 SQL；`ThriftServer` 和 `LocalSqlThriftService` 提供 HiveServer2 RPC。已有 smoke test，但接口方法存在不等于类型、状态、取消与资源回收行为正确。
- `localsql-app` - `Main`、DDL 导入、函数配置加载，打包为 `runtime.jar`。

## ANTLR codegen - 关键坑

- 语法文件:`localsql-parser/src/main/antlr4/org/apache/spark/sql/catalyst/parser/SqlBase.g4`。**这是从 apache/spark `v3.2.0` tag 逐字复制的 Spark 3.2.0 SqlBase.g4。**
- **语法只改了一处**:`fragment LETTER` 从 `[A-Z]` 改成 `[a-zA-Z]`。原版只能匹配大写,因为 Spark 的 runtime lexer 在我们没有的 Java 代码里做大小写折叠。不改这个的话,小写标识符会被 tokenize 成 `UNRECOGNIZED`,任何真实查询都会在 `SELECT <小写>` 处失败。**不要"恢复"成上游版本。**
- **关键字大小写折叠靠 `UpperCaseCharStream`**:关键字规则(`SELECT: 'SELECT'` 等)仍是全大写,`SparkSqlParser.toCharStream` 用 `UpperCaseCharStream`(parser 模块内自写)包输入流:tokenize 时 `LA()` 返回大写、`getText()` 返回原文,从而关键字大小写不敏感、字符串字面量保持原样。这两个机制缺一不可,缺关键字折叠则 `select 1` 都会解析失败。
- 生成的 parser/lexer 类落在 `localsql-parser/target/generated-sources/antlr4/...` 下,package 是 `org.apache.spark.sql.catalyst.parser`。这个 package 故意和真 Spark 撞名(这样 g4 不改就能编);不要重命名。
- ANTLR 插件在 `compile` 时自动跑。只想重新生成:`mvn -pl localsql-parser antlr4:antlr4`。
- `SqlBase.g4` 里 parser 用了成员字段(`legacy_setops_precedence_enabled`、`SQL_standard_keyword_behavior` 等)默认 `false` - 保持原样,MVP 不动它们。

## 流水线执行顺序

执行查询时(见 `ThriftServer.executeSparkSql` 与 `LocalSqlThriftService.ExecuteStatement`,两者都经 `SqlPipeline.execute` 收敛):
1. `SparkSqlParser.parseStatement` -> `SingleStatementContext`
2. `SparkAstBuilder.buildStatement` -> IR `Statement`(`QueryStatement` / `Insert` / `CreateTable` / `CreateView` / `DropTable` / `CreateDatabase` / `Alter*` / `RenameTable` ...)
3. DQL(`QueryStatement`):`SemanticAnalyzer.analyze(rel)` -> `RewriteEngine.rewrite(rel)` -> `DuckDbSqlGenerator.generate` -> `DuckDbExecutor.execute`
4. DML/DDL 由 `SqlPipeline` 按类型编排(见下节)

补充：SHOW/DESCRIBE/USE 等管理语句由 `AdminStatementHandler` 先行处理；配置 Java UDF 后，查询可能走 UDF/UDTF 分阶段执行路径。修改缓存或会话行为时必须覆盖这些入口，不能只测试 `SqlPipeline.execute`。

### DML/DDL 编排(SqlPipeline)

- `Insert`:analyzer 校验目标表存在 + 列清单 ⊆ 表列;rewrite query;生成 `INSERT INTO tbl [(cols)] <query>`;`executeUpdate` 返回受影响行数,结果集为单列 `count`。
- `Insert.overwrite`:DuckDB 无 OVERWRITE,用 `BEGIN; DELETE FROM tbl; INSERT ...; COMMIT` 包裹(失败 ROLLBACK),替换整表数据。
- `CreateTable`(纯 DDL):`CREATE TABLE tbl (col TYPE [NOT NULL], ...)`;之后 `DESCRIBE tbl` 取物理 schema,经 `Catalog.parseDataType` 反推 IR 类型,`CatalogService.registerTable` 写元数据 + `saveRuntimeInfo` 写 `runtime_table`。
- `CreateTable` CTAS:`CREATE TABLE tbl AS <query>`(物理 schema 同样 DESCRIBE 反推);列定义 + AS query 组合 = 先建空表再走 Insert 路径。
- `CreateTable` LIKE:`tbl LIKE src`,从 Catalog 读源表 schema 生成 DDL。
- `CreateTable` PARTITIONED BY:纯 DDL 时分区字段带类型 -> AST builder 追加到列定义末尾(Spark 分区列在最后),裸引用 -> 校验已存在不改变 schema;`PARTITIONED BY + AS query`(CTAS)与 `CLUSTERED BY/SKEWED BY` 在 DuckDB 无对应概念,接受为无操作提示(直接按查询结果建表)。DuckDB 无分区概念,分区列就是普通列。
- `CreateView`:analyzer 校验 + rewrite query;生成 `CREATE [OR REPLACE] VIEW v AS <query>`;注册 tableType=`VIEW`。OR REPLACE 时先 `CatalogService.dropTable`(清 store 4 张表)+ `DROP VIEW IF EXISTS` 再建。
- `DropTable`:校验存在 + 类型匹配(DROP TABLE 不能删 VIEW,反之亦然);`IF EXISTS` 缺失时报错、存在则 no-op;`CatalogService.dropTable` 清 store + `DROP TABLE/VIEW IF EXISTS` 清 DuckDB 物理对象。
- `CreateDatabase`/`AlterDatabase`:当前仅更新内存，数据库级属性与空库尚未持久化。数据库是逻辑命名空间，无独立 DuckDB SCHEMA；`DropDatabase CASCADE` 编排物理表与元数据删除，无 `CASCADE` 且非空则报错；`default` 库不可删。
- `RenameTable`(`ALTER TABLE/VIEW RENAME TO`):校验跨库不支持;`DuckDbSqlGenerator` 生成 `ALTER TABLE/VIEW ... RENAME TO ...`;`CatalogService.renameTable` 更新 4 张表 + `runtime_table`。
- `AddColumns`/`DropColumns`/`RenameColumn`/`AlterColumn`/`ReplaceColumns`:校验列存在性;生成对应 DuckDB `ALTER TABLE ... ADD/DROP/RENAME/ALTER COLUMN` 语句,执行后 `DESCRIBE` + `refreshTable` 更新 Catalog;`REPLACE COLUMNS` 按新 schema 增删改列(保留重叠列数据),刷新后回填 comment/nullability。

**语义注意**:`INSERT INTO t VALUES (1,'a')` 的每一行在语法上是 `#rowConstructor`(`struct(...)`),AST builder 的 `visitInlineTable` 必须把它**展开成列**(`StructExpr.fields()` 当行内容),否则每行只算 1 列(DuckDB 报 "n columns but 1 values")。

**失败恢复（F2 已完成）**：DDL 通过 `inCatalogTransaction` + `inTransaction` 把物理操作与 store 写入包在同一 DuckDB 事务。已知失败（work 失败或 COMMIT 被拒且 ROLLBACK 成功）回滚物理对象并恢复内存快照；提交结果**未知**（COMMIT 后事务已不存在）时用 ROLLBACK 探针判定，无法判定则从已提交 store 原子重载（`CatalogService.reloadFromStore` 先读全再替换），重载失败 latch `recoveryFailed` 阻断后续所有执行。内存模式回落预语句快照。旁路读者（SHOW/DESCRIBE/Thrift 元数据）尚未纳入同一快照协议（A2 残留）。

## SQL 生成约定(不要破坏)

`DuckDbSqlGenerator` 把 relation 拆成两类:
- **Query 节点**(`Project` / `Filter` / `Aggregate` / `Sort` / `Limit` / `Union` / `With` / `Generate`)- 发完整的 `SELECT ...`。当它们作为 `FROM` 子句的 source 时,**必须**通过 `emitChildSource` 加 `(...)` 包裹。
- **Source 节点**(`TableScan` / `Join` / `Values` / `SubqueryAlias`)- 直接发表表达式,不加 `SELECT *` 前缀。`Join` 直接发 `left JOIN right ON ...`;`SubqueryAlias` 发 `(query) AS alias`。

`emitJoin` **不**加 `SELECT * FROM` 前缀 - 之前是 bug。`FROM` 子句必须走 `emitChildSource`,永远不要裸用 `emit`。

`DuckDbSqlGenerator` 是无执行状态、无函数语义的序列化器（A1 已完成：`FN_MAP`/`emitMappedFunction`/`REFLECT_MAP` 均已删除，函数改名归 `FunctionNameRewriter`、降级归 `ExpressionLowering`，均在 rewrite 模块）。**禁止新增**:
- 查 Catalog
- 解析名称(标识符解析是 Analyzer 的活)
- 重写表达式

目标职责是 IR -> SQL 序列化。当前 Analyzer 尚未保证输入全部已解析；需要逐步建立已解析 IR 校验闸门，不能在 Generator 中用裸表名或默认类型掩盖未解析节点。

## Analyzer 职责(名字解析的唯一归属)

Analyzer 的目标职责:
- **标识符解析** - `SELECT name FROM user` 里 `name` 到底是 `user.name` 还是 `dept.name`,由 Analyzer 解析,Generator 不查 Catalog。
- **类型推导** - 给 `AttributeReference` 设 DataType(用 `IrNode.setDataType`)。
- **函数解析** - 函数签名/重载。
- **Catalog 查询** - 把 `TableScan.output` 填上真实列。

Generator 永远不用查 Catalog。

当前仅填充能查到的 TableScan.output 并做部分语句检查；找不到表不会报错，普通 Identifier 尚未绑定，AttributeReference 的未知类型会被默认设为 STRING。不能把这些行为当作完整解析的实现或继续依赖它们。

## 函数映射归属(避免双重映射)

现状（A1 完成后）：Rewrite 独占函数转换——`FunctionNameRewriter` 做 1:1 改名（62 对），`ExpressionLowering` 做参数重排/包装降级（含 reflect/java_method 白名单、array_join/map_from_arrays、全部 lambda 高阶函数与字面量模板族）。Generator 只按 IR 原名发射，无任何函数映射表。

M2 已落地 A3 元数据契约：analyzer 模块新增 `FunctionCatalog`(只读 SPI)、`FunctionInfo`(name/aliases/arity/kind)、`FunctionKind`(SCALAR/AGGREGATE/WINDOW/TABLE)、`BuiltInFunctionCatalog`(Spark 3.2 内置名单,别名 substr→substring、ceiling→ceil、power→pow、char_length→length)。`SemanticAnalyzer(catalog, functions, strictFunctions)` 在解析 `FunctionCall` 时查目录；strict 模式拒绝未知函数，lenient 模式(SqlPipeline 当前默认)透传。别名重定向是元数据层行为,不影响 Rewrite/Generator 的翻译归属。

目标：Analyzer 绑定函数身份、签名、类型；Rewrite 独占函数降级与表达式转换；Generator 仅输出已降级 IR；Executor/Gateway 只注册或执行运行时函数。

迁移按函数族进行，先补回归、把规则迁入 Rewrite、切换调用方，再删除对应 Generator 分支。`FN_MAP` 与 Generator 的原始模板替换入口已移除；`--function-map` 模板在载入期编译为受限 IR（`CustomFunctionRules` + `ArgumentPlaceholder`），由 Rewrite 独占应用，Generator 只序列化。每个函数只能有一个生效的转换归属。具体规则与配置兼容方案见开发计划 A1/A3。

## 已知 MVP 缺口

- DML/DDL 支持:`INSERT INTO/OVERWRITE`、`CREATE TABLE`(含 CTAS / LIKE / PARTITIONED BY)、`CREATE VIEW`、`DROP TABLE/VIEW`、`CREATE/DROP/ALTER DATABASE`、`ALTER TABLE` (ADD/DROP/RENAME COLUMN, ALTER COLUMN TYPE/NOT NULL, REPLACE COLUMNS, RENAME TO, SET/UNSET TBLPROPERTIES) 已实现;`DELETE/UPDATE/MERGE`、multi-INSERT 未实现
- `Aggregate.aggregateExpressions` 被重载成整个 select list(分组列 + 聚合在一起)- 不是干净的 Spark 风格拆分
- 命名窗口(`WINDOW w AS ...`)、聚合 `FILTER` 子句、`NATURAL JOIN`(需要同名列解析)抛 `UnsupportedOperationException`
- 位运算/整数除法/`<=>`/`JOIN USING` 已正确映射(`INT_DIV` -> `//`、`BIT_XOR` -> `xor()`、`EQ_NULL_SAFE` -> `IS NOT DISTINCT FROM`)
- Catalog 已有内存缓存 + DuckDB store；缺口是失败一致性、runtime 职责分离和数据库级持久化，不是尚未接入 store
- Analyzer 严格名称解析已落地（M2/F1）：分层 Scope、错库/错表/缺列/歧义执行前拒绝、Star 展开、ORDER BY/HAVING 别名可见性（select 输出优先）、lambda 变量绑定、alias 屏蔽表名；类型传播已落地：`TypeInference` 为 CAST/数值提升/比较/CASE/IS NULL/聚合与标量返回类型/Decimal 精度推导类型，未识别函数保持 Unknown（F1TypePropagationTest 10 项）；Generator 解析闸门已落地：`ResolutionGate` 在 DQL/EXPLAIN/INSERT/CTAS/VIEW 生成前拒绝残留 Identifier（F1ResolutionGateTest 3 项），并修复 FunctionCall 内 `OVER (...)` 窗口 spec 未解析与 `IGNORE NULLS` 丢失。DDL 失败恢复（F2）与 UDF 兼容（F3）已修复，F2 含提交结果未知的 store 重载恢复；F3 打包依赖与产物级 IT 已落地（Gateway 资源清理/强超时声明未验收）；语法静默丢失（F4）已修复；Thrift（F5）主体修复——结果类型按 JDBC 元数据（含 DECIMAL 精度）、状态区分 FINISHED/ERROR、无效 session/operation 句柄显式拒绝、CloseSession 级联游标、Cancel 明确拒绝、GetQueryId 按 operation 稳定、GetColumns 真实类型/精度、GetTables 类型过滤、`ThriftServer.start` 同步绑定失败抛错（不再 System.exit），F5ProtocolLifecycleTest 11 项 + ThriftWireTypeAndPaginationTest 3 项真实端口类型/分页验证
- 2026-10-02 审查修复：SqlPipeline INSERT/CTAS/CREATE VIEW 三处已消费 RewriteEngine 返回值（函数降级对 DML/DDL 生效）；builtin explode LATERAL VIEW 修复——FunctionNameRewriter 在 Generate 生成器位置跳过 explode/posexplode 改名、ExpressionLowering 把 explode 解包为纯列表实参、Generator 以 `FROM <child>, UNNEST(list) AS <viewAlias>(<col>)` 表函数形式内联发射（child 经 emitChildSource 括号保护），posexplode 显式拒绝；UdfProjectionSplitter 解包/重建按实际嵌套形状（Limit(Sort(Project))）还原；DdlImporter 失败清理基于导入前物理表快照（快照失败则只做 qualified 逻辑 DROP），varchar/char 预处理正则补 `\b` 不再破坏含 char/varchar 字样的标识符
- 导入异常清理已改为只回滚本次导入新建的物理表（基于导入前快照），不再按裸表名误删其他库已有对象

## TPC-DS 统一测试

`TpcdsQueryPipelineTest` 参数化跑每个查询的完整流水线(parse -> analyze -> rewrite -> generate),不执行。两组资源:
- `localsql-thrift/src/test/resources/tpcds-v2.7.0/` - 32 个查询,apache/spark `a2da2926` 的 `sql/core/src/test/resources/tpcds-v2.7.0`
- `localsql-thrift/src/test/resources/tpcds/` - 103 个查询,apache/spark `master` 的 `sql/core/src/test/resources/tpcds`(完整 q1..q99 + a/b 变体)

StarRocks 侧对称三层：
- **L1** `StarRocksFrontendPipelineTest` - `tpcds-starrocks/` 官方基准 99 条（103 份，q14/23/24 拆 a/b）经 StarRocks 前端完整翻译，strict `StarRocksFunctionCatalog` 绑定全绿
- **L3 孪生差分** `StarRocksTwinDifferentialTest` - **同一文本**双方言会话执行（不能配对两份语料，StarRocks 基准文档改写过部分查询常量/列清单），双向 `EXCEPT ALL` 为 0；8 份双引号别名查询（q16/32/50/62/92/94/95/99）Spark 语法本就拒绝，`SPARK_UNPARSEABLE` 豁免、仅断言 StarRocks 侧成功
- 探针 `StarRocksLexerProbeTest` / 注入 `DialectSessionTest` / 方言作用域 `DialectScopeRewriteTest`

测试资源共 135 份 SQL；`TpcdsQueryPipelineTest` 另有 1 个汇总测试，因此该类为 136 项测试，不是 136 条查询。`UNSUPPORTED` 当前为空。窗口函数（含 frame）与 ROLLUP/CUBE/GROUPING SETS 已有实现；命名窗口和聚合 FILTER 仍显式拒绝。L1 已接入 `TpcdsCatalogFixture`（24 表 v2.7.0 全 schema 元数据，内嵌在测试代码；customer 表额外补 v2.7 的 `c_last_review_date`），严格 Analyzer 在此 fixture 上绑定全部 135 个查询，不能回退到空 Catalog。

### 分层测试架构

- **L1 翻译回归** - `TpcdsQueryPipelineTest`:parse -> analyze -> rewrite -> generate,不执行
- **L3 结果一致性(手工 golden)** - `TpcdsGoldenResultTest`:走真实 Thrift 端点执行,结果与 Spark 语义的手工校准期望对比
- **L3 结果一致性（DuckDB 差分）** - `TpcdsConsistencyTest`：同一份数据（`dsdgen(sf=0.01)` 生成 24 表）、同一条 SQL，期望侧 DuckDB 原生执行，实际侧 Thrift 管线。字符串化后用双向 `EXCEPT ALL` 比较多重集；不验证结果类型、行顺序，也不是 Spark oracle。原文不能执行的查询只验证 Thrift 成功，不能计为语义一致通过。

L3 组件(全部 DuckDB 自举):
- `ThriftQueryRunner` - Thrift 客户端封装,启动 in-process server 并执行查询取回行
- `TpcdsMiniData` - 确定性 mini 数据集(手工 golden 用),带干扰行;同时注册 Catalog 元数据 + DuckDB 物理表
- `TpcdsConsistencyTest` - 差分测试本体;`ORACLE_UNAVAILABLE` 列出原文在 DuckDB 无法执行的查询(保留字别名 `returns`/`at`),只断言 thrift 侧成功;dsdgen 的 customer 表是 1.x schema,会 `ALTER TABLE ADD COLUMN c_last_review_date DATE` 补 2.7 的列
- 对比 - 实际/期望都灌成 DuckDB VARCHAR 表,双向 `EXCEPT ALL` 计数为 0 即通过

差分测试暴露并修复的翻译 bug(全部有回归保护):
- `INTERSECT`/`EXCEPT` 被当 `UNION DISTINCT`(Union IR 加 `Kind`,之前是 critical 语义错误)
- 负数字面量丢符号(Spark grammar 的 `number: MINUS? INTEGER_VALUE` 把负号折进 number,`visitNumber` 现在读 `MINUS()`)
- `SELECT DISTINCT` 被静默丢弃(Project 加 `distinct`)
- `DECIMAL(p,s)` cast 变 VARCHAR(新增 `DecimalType` IR 类型)
- 反引号标识符保留 `` ` `` 当名字一部分(统一 `unquote`)
- DuckDB 保留字(`null`/`returns`/`at`/`order` 等)不引号化(`quote()` 加保留字集合)
- `SubqueryAlias` 别名为 Java null 时生成 `AS null`
- FROM 聚合子查询时外层投影被丢(`visitQuerySpecification` 的 `instanceof Aggregate` 短路误伤,改显式 `aggregated` 标志)
- `LIKE`/`RLIKE` 生成不存在的 `like()` 函数(改 `x LIKE y` / `x REGEXP y` 语法)

`DuckDbSqlGenerator` 的 `emitProject`/`emitAggregate` 会把直接子 `Filter` **内联为自身 WHERE**(不包子查询),否则子查询作用域会丢掉表别名限定(`FROM date_dim AS dt` 在派生表里会让外层 `dt.d_year` 失效)。

## MVP 不做什么(不要主动加)

- optimizer / cost model / statistics
- materialized view
- 用户级 transaction / ACID / snapshot（不排除修复现有内部事务的原子性）
- distributed execution
- 权限/认证

## 当前持久化布局与下一阶段

现有 4 张内部表（已实现，不是待接入设计）：

- `catalog_table`：table_id、catalog/database/schema/table 名、类型、注释、properties 兼容列、metadata_json。
- `catalog_column`：table_id、ordinal、列名、类型、nullable、注释、default_value、expression。
- `catalog_property`：table_id、property_key、property_value；表属性实际从这里加载。
- `runtime_table`：table_id、duck_table_name、create_sql、last_refresh；这是物理运行信息，目标从 CatalogStore 接口分离。

`metadata_json` 是可选原始元数据快照，不保证所有入口都会填充。`--load` 直接打开已有 DuckDB 文件并从 store 加载 Catalog；当前没有启动时统一重放 `create_sql` 的流程，不能宣称 DDL 重放能恢复数据或全部依赖对象。

已完成的基础接入：

- `DuckDbCatalogStore` 已实现；`CatalogService(store)` 启动时加载表元数据。
- `TableScan.setOutput` 与 Analyzer 填充输出已存在，不需要再次实现接入。
- `SqlPipeline` 已统一调用 Analyzer/Rewrite，Thrift 与直接执行入口复用它。
- Main 已支持 typed 样例、DDL 文件导入、持久化库加载、UDF 与函数映射配置。

**F2 收尾已完成（2026-11-17）**：DDL 提交结果未知时从已提交 store 原子重载，重载失败阻断后续执行（`F2UnknownCommitRecoveryTest` 4 项）；`runtime.jar` 携带 Hive 运行依赖并以真实子 JVM + 外置 fixture UDF JAR 验证（`RuntimeJarUdfArtifactIT` 2 项，failsafe）。**F3 已完成（2026-12-02）**：产物级验证 + 未使用 UDF 的 SELECT*/CTE/排序/LIMIT 回归 + UDTF 临时表 finally 清理；强超时仍只做网关级 deadline，不宣称可中断阻塞 evaluate。**F5 已完成（2026-11-30）**：句柄校验、状态/错误、CloseSession 级联、Cancel 显式拒绝、GetQueryId 稳定、GetColumns/GetTables 元数据、start 同步绑定抛错（`F5ProtocolLifecycleTest` 11 项）+ 真实端口类型/分页验证（`ThriftWireTypeAndPaginationTest` 3 项）。**A2 已完成**（旁路元数据读者 GetSchemas/GetTables/GetColumns 纳入 pipeline 同步协议，`A2MetadataSnapshotTest` 2 项）；**F1 类型传播已落地**（`TypeInference`，`F1TypePropagationTest` 10 项）。**F1 已完成**（类型传播 `TypeInference` + 解析闸门 `ResolutionGate`）。**A3 已完成（2026-12-02）**：UDF 同名冲突策略（analyzer 解析期报歧义，`A3UdfConflictPolicyTest` 4 项）；`--function-map` 模板改为载入期编译受限 IR（`CustomFunctionRules`/`ArgumentPlaceholder`），Rewrite 独占替换、Generator 删除字符串模板路径，`CustomFunctionRulesTest` 8 项 + `CustomFunctionMapTest` 4 项（含 INSERT/CTAS/VIEW）与迁移清单落地。下一阶段按 [开发计划](docs/development-plan.md) 执行剩余残留项。**F6 数据库级持久化已完成**（catalog_database/catalog_db_property/catalog_schema_version 三表 + 旧库从 catalog_table 推导迁移 + ensureDefaultDatabase；重启保留/迁移幂等/未知版本拒绝均有回归）。**A2 主体已完成****A1 已完成**；**A2 主体已完成**（rename 的 replay DDL 改为从 DuckDB 物理元数据 `duckdb_views()`/`duckdb_tables()` 读取（`readPhysicalCreateSql`），删除 `replayDdlAfterRename` 正则修补；RuntimeStore 接口分离早已落地；SET/UNSET TBLPROPERTIES 旁路写收编进 `CatalogService.updateTable`；registerTable 重复注册显式拒绝）（Generator 的 `FN_MAP` 139 entry、`emitMappedFunction` 全部 case、`REFLECT_MAP` 死代码已全部删除；函数转换唯一归属 rewrite 模块）。迁移批次记录：`FunctionNameRewriter`（rewrite 模块）持有 62 个 1:1 改名对（Spark 源名→DuckDB 名，如 instr→strpos、size→array_length、mean→avg）；`ExpressionLowering`（rewrite 模块）把 40 个参数重排/包装函数降级为纯 IR（if→CASE WHEN、isnull→IS NULL、datediff→date_diff 重排、to_date→CAST/strptime、count_if→count(CASE)、collect_set→list(DISTINCT)、current_catalog→字面量等），关系树经 RewriteEngine 重建返回新树，`SqlPipeline` 已改为使用返回值（A1 验收：调用方必须用返回值）。Generator 的 `FN_MAP` 已删除这 62+1 对、`emitMappedFunction` 已删除对应 34 个 case；第六批（收尾）：nvl2/equal_null/mod/pmod（pmod 符号修正）/array_union/locate/map/octet_length/slice/date_from_unix_date/unix_date/months_between + 字面量模板族迁 `SparkDialectFormats`（named_struct/substring_index/next_day/format_number/date_format 含 SSS 毫秒分段/from_json 含 json_valid 守卫与 SchemaParser 迁移）+ from/to_utc_timestamp 纯函数形式 + initcap/bround/conv/parse_url 连接级 UDF。最后一批：FN_MAP 137 个 identity entry 删除（getOrDefault 等价）、array_join 2参与 map_from_arrays 迁入 ExpressionLowering（后者发射裸 `map` 避免与 k/v 对重排冲突）。已知坑：lambda 族必须先 lower body 再 substitute，否则替换表达式里的 `map(lv,lv)` 会被二次重排。A1 第三批已迁：CAST 类型函数（string/tinyint/.../decimal(x,p,s)→Cast IR）、sort_array、sequence、date_trunc（unit 字面量翻译）、sha2、reflect/java_method（REFLECT_MAP 移入 Rewrite）、array_repeat。lambda 高阶函数（A1 第五批已迁：exists/forall→len(list_filter)、aggregate→list_reduce+zero 前置、array_except→list_distinct(list_filter NOT contains)、array_remove→list_filter NOT EQ_NULL_SAFE、array_join 3参→array_to_string+COALESCE、zip_with→range 索引迭代+变量替换、transform_values/transform_keys/map_filter→map_entries 双变量 lambda 降级、map_zip_with→map_extract 值查找+并键迭代；IR StructExpr 新增 fieldNames 支持 struct_pack(name := v) 带名形式）、字面量模板族（date_format/from_json/named_struct/next_day/substring_index/format_number）、位运算/溢出（A1 第四批已迁：shiftleft/shiftright→Binary SHIFT_LEFT/RIGHT、shiftrightunsigned→UBIGINT 掩码+SHIFT_RIGHT、getbit/bit_get→(x>>b)&1、bit_and/bit_or→&/|、bit_xor→xor()、try_add→TRY_CAST(x AS HUGEINT) 求和；IR 新增 BinaryExpression.SHIFT_LEFT/RIGHT、Cast.tryCast、IntegralType UBIGINT/HUGEINT 类型名）、时区（from/to_utc_timestamp，AT TIME ZONE 语法）、bround/conv/parse_url（连接级 Java UDF）。新增数据库元数据表与存储版本迁移是拟议方案，尚未实现；正式迁移前必须确认旧库兼容与备份策略。

## 验证基线（2026-12-02）

- Java 21 下 `mvn -o package -DskipTests` 成功（`runtime.jar` 约 137 MB，含 Hive 运行依赖）。
- 排除三个 L3 端口测试（`TpcdsConsistencyTest`/`TpcdsGoldenResultTest`/`StarRocksTwinDifferentialTest`，需真实端口；差分类另需 DuckDB tpcds 扩展）后 `mvn -o test '-Dtest=!TpcdsConsistencyTest,!TpcdsGoldenResultTest,!StarRocksTwinDifferentialTest' -Dsurefire.failIfNoSpecifiedTests=false` 全量 850 项通过。
- 产物级：`mvn -o verify -pl localsql-app -Dit.test=RuntimeJarUdfArtifactIT` 通过 2 项（failsafe，真实子 JVM + 外置 fixture UDF JAR）。
- Spark 侧 TPC-DS 翻译 136 项（135 SQL + 汇总）含 24 表 fixture 绑定全绿；StarRocks 侧 L1 104 项全绿、孪生差分 103 项全绿（95 双方言等价 + 8 SPARK_UNPARSEABLE 仅断言 StarRocks 侧成功）。
- M2 验收与 F2/F3 收尾覆盖：F1AnalyzerBindingTest 20 项、FunctionCatalogContractTest 11 项、SemanticAnalyzerContractTest 4 项、F2UnknownCommitRecoveryTest 4 项、F5ProtocolLifecycleTest 11 项、ThriftWireTypeAndPaginationTest 3 项、F1TypePropagationTest 10 项、F1ResolutionGateTest 3 项、A2MetadataSnapshotTest 2 项、A3UdfConflictPolicyTest 4 项、CustomFunctionRulesTest 8 项、CustomFunctionMapTest 4 项、UdfPipelineTest/UdtfPipelineTest 新增普通查询与临时表清理回归、RuntimeJarUdfArtifactIT 2 项。

## 约定

- 没有明确要求时不加代码函数注释，仅添加类注释
- IR 节点类：一个文件一个 public 顶层类；`DataType.java` 只放类型接口，具体类型单独放在 `ir/type/`
- `FunctionCall.name` 是可变的(通过 `rename()`),专门为 rewrite 层原地改名字设计
- `Main` 样例数据使用真实数值/字符串类型；不要退回全部 VARCHAR 掩盖类型问题
