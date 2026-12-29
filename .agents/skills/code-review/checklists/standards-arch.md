# 视角清单 1：规范与架构（Standards & Architecture）

对齐依据：`docs/backend-coding-standards.md` 第 2~6 节（排除 Checkstyle 与 ArchUnit 已拦截项）。
审查范围：仅审查本次新增或修改的 `backend/src/main/java` 与 `backend/src/main/resources/db/migration`；不审查 `backend/src/test/java` 的编码风格细节。

## P0 级（`[评审红线]`）

1. **默认值与状态边界**
   - 内部 Service / 协作者中是否新增了 `DEFAULT_*` 隐式默认值兜底（默认值仅允许出现在 Controller `@RequestParam(defaultValue=...)` 与 `*Properties` 配置边界）。
   - 新增调度器、限流器、熔断器或缓存组件是否显式暴露只读状态查询方法（如 `isRunning()`、`getConfig()`）。
2. **结构与方法签名**
   - 高层编排方法是否混写字节编解码、JSON 解析、字符串拼装等底层细节（违反 SLAP）。
   - 新增普通业务方法参数是否超过 5 个（不含 DI 构造器、`record` 与 Controller 路由）；是否出现 3 个以上连续同类型参数未封装为 `record`。
   - 是否使用 `boolean` 标志参数切换核心执行分支（应拆为具名方法或枚举）。
3. **表达式与命名**
   - 是否存在魔法数字或魔法字符串（状态码、协议键名、工具名、阈值应提取常量或枚举）。
   - 是否存在含 3 个以上逻辑运算符或嵌套否定的内联条件（应提取具名变量或谓词方法）；是否存在嵌套三元运算符。
   - 是否使用模糊泛化命名（`handle`、`process`、`doWork`、`data`、`info`、`temp`、`obj`、`flag`）或在同一链路混用同义领域术语。
4. **空值与 `Optional` 契约**
   - 允许为 `null` 的参数、返回值或字段是否标注 `org.springframework.lang.Nullable`。
   - `Optional` 是否被误用作类字段、集合元素或方法参数；是否存在无保护的 `Optional.get()`。
   - 返回 `List` / `Set` / `Map` 的方法是否在无数据时返回了 `null`。
5. **API 与数据层契约**
   - Controller 请求体与查询参数是否启用 Jakarta Bean Validation（`@Valid`、`@Validated`、`@NotBlank` 等），读写模型是否显式区分。
   - 支持局部清空为 `NULL` 的 PATCH 接口是否使用 `PatchField`，对应可空实体字段是否标注 `@TableField(updateStrategy = FieldStrategy.ALWAYS)`。
   - 是否修改了已合并发布的 Flyway 迁移脚本（仅允许追加 `V<序号>__<snake_case>.sql`）。
6. **Javadoc 与注释**
   - 新编写的 `public` 类、SPI 接口与 Controller 端点是否缺少 Javadoc。
   - 内部实现中是否编写了大量复述代码行为（What）的冗余注释（仅保留阐明设计动因 Why 的简短注释）。
7. **禁止为测试改动生产代码**
   - 正式代码中是否新增了仅供测试使用的构造器、方法、配置开关、分支判断，或为测试放宽了访问修饰符。

## P1 / P2 级（`[推荐实践]`）

- 卫语句早返回、自顶向下阅读顺序与类内成员排列顺序。
- 单条 Stream 链超过 3~4 个中间操作或超 3 行 Lambda 未提取为具名方法引用。
- 接近 600 行的 Service 是否适合按 `*Support` / `*Projector` / `*Validator` / `*Executor` / `*Normalizer` 拆分。
- 方法动词前缀一致性与非通用缩写。
