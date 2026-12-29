# Athena Backend 编码规范

## 1. 适用范围、技术栈与规则分级

### 1.1 适用范围与技术栈

本规范适用于 `backend/` 目录下的 Java 后端代码，涵盖业务源码（`backend/src/main/java`）及数据库迁移脚本（`backend/src/main/resources/db/migration`）；不再对测试源码（`backend/src/test/java`）执行编码规范审查（Checkstyle 已配置 `includeTestSourceDirectory=false`，测试目录仅受第 7.1 节 `TestStrategyGuardrailTest` 门禁约束）。

核心技术栈版本以 [pom.xml](file:///Users/udouble/Documents/code/Athena_Java/backend/pom.xml) 为准：
- JDK 25（仅使用正式稳定 API，不启用 `--enable-preview`）
- Spring Boot 3.5.13
- MyBatis-Plus 3.5.9
- Flyway 11.20.0（PostgreSQL）
- Redis / MinIO / Qdrant
- Checkstyle 10.26.1（`maven-checkstyle-plugin:3.6.0`）
- ArchUnit 1.4.1

### 1.2 与代码审核规程的衔接

合并前评审流程与风险分级遵循 [code-review-sop.md](file:///Users/udouble/Documents/code/Athena_Java/docs/code-review-sop.md)。本规范作为 Java 后端的细化检查标准，所有条目按执行强度划分为三级：

| 级别 | 含义 | 处置方式 |
| :--- | :--- | :--- |
| `[强制门禁]` | 由 Checkstyle 或 ArchUnit 在本地构建及 CI 自动校验 | 未通过即阻塞构建与合并，禁止新增豁免或基线记录 |
| `[评审红线]` | 难以通过纯静态规则完整覆盖的关键工程约束 | 对应代码审核 SOP 的 P0 级别，人工与 AI 评审发现后必须修复 |
| `[推荐实践]` | 提升可读性、一致性与长期可维护性的约定 | 对应代码审核 SOP 的 P1/P2 级别，新代码优先遵守 |

---

## 2. 模块边界与架构约束

### 2.1 顶层包依赖与解耦

- **`[强制门禁]` 顶层包无循环依赖**：`com.athena.<module>` 各顶层业务与基础包之间必须保持严格 DAG（0 条循环依赖边）。由 `ArchitectureGuardrailTest.no_new_top_level_package_cycles` 校验，当前基线 [legacy-cycle-edges-baseline.txt](file:///Users/udouble/Documents/code/Athena_Java/backend/src/test/resources/architecture/legacy-cycle-edges-baseline.txt) 为空。
- **`[推荐实践]` 跨模块解耦采用 SPI 契约**：两个模块需要双向协作时，在被调用方或公共包提取接口与只读视图（参考 `com.athena.tool.runtime` 中的 `ToolExecutionBridge`、`ToolRunView`、`ToolRunResolver`），由上层编排模块提供实现。
- **`[强制门禁]` 外部 LLM SDK 隔离**：`com.athena.llm` 及其子包之外的业务包禁止直接依赖 `com.athena.llm.provider`、`com.openai` 或 `com.anthropic`。由 `ArchitectureGuardrailTest.business_packages_must_not_depend_on_llm_provider_or_sdks` 校验。

### 2.2 分层依赖约束

- **`[强制门禁]` Controller 禁止直接依赖 Mapper**：标注 `@RestController` 或 `@Controller` 的类禁止直接依赖 `.mapper` 包或标注 `@Mapper` 的接口，数据访问必须经由 Service 层。由 `ArchitectureGuardrailTest.controllers_must_not_depend_on_mappers` 校验（当前 0 违规）。
- **`[强制门禁]` 禁止新增跨模块 Mapper 直接依赖**：业务模块禁止绕过属主模块的 Service 直接访问其他模块的 Mapper。由 `ArchitectureGuardrailTest.no_new_cross_module_mapper_dependencies` 校验；存量依赖锁定在 [legacy-cross-module-mapper-baseline.txt](file:///Users/udouble/Documents/code/Athena_Java/backend/src/test/resources/architecture/legacy-cross-module-mapper-baseline.txt)，只减不增。

### 2.3 依赖注入与配置边界

- **`[强制门禁]` 强制构造器注入**：禁止在字段上标注 `@Autowired`、`jakarta.annotation.Resource` 或 `javax.annotation.Resource`。由 `ArchitectureGuardrailTest.no_field_injection` 校验（当前 0 违规）。
- **`[强制门禁]` 无条件内部 Bean 禁止可空注入**：DI 构造器或 `@Autowired` 方法参数引用无条件注册的内部 `@Service`、`@Component` 或 `@Mapper` 时，禁止标注 `@Nullable` 或 `required = false`。由 `ArchitectureGuardrailTest.unconditional_internal_beans_must_not_be_nullable_in_di_constructors` 校验。
- **`[强制门禁]` 禁止新增根 `AthenaProperties` 全量注入**：`com.athena.config` 与 `com.athena.AthenaApplication` 之外的类禁止新增对 `com.athena.config.AthenaProperties` 的直接依赖，统一按职责注入最小配置切片 `*Properties`。由 `ArchitectureGuardrailTest.business_classes_must_not_inject_root_athena_properties` 校验；存量 5 个类锁定在 [legacy-full-properties-baseline.txt](file:///Users/udouble/Documents/code/Athena_Java/backend/src/test/resources/architecture/legacy-full-properties-baseline.txt)。
- **`[评审红线]` 默认值收敛在外部边界**：默认值仅允许出现在外部 Controller 接口（例如 `@RequestParam(defaultValue = ...)`）与 `*Properties` 配置边界；内部 Service 与协作者禁止定义 `DEFAULT_*` 隐式默认值兜底。
- **`[评审红线]` 显式暴露核心运行状态**：调度器、限流器、熔断器与缓存组件须提供只读状态查询方法（例如 `isRunning()`、`getConfig()`）。

**正反例（配置切片与构造器注入）：**

```java
// 正例：构造器注入最小配置切片与必需依赖
@Service
public class ExampleWorkerService {

    private final KnowledgeWorkerProperties workerProperties;
    private final KnowledgeJobExecutor jobExecutor;

    public ExampleWorkerService(
            KnowledgeWorkerProperties workerProperties,
            KnowledgeJobExecutor jobExecutor) {
        this.workerProperties = workerProperties;
        this.jobExecutor = jobExecutor;
    }
}

// 反例：字段注入、全量配置依赖、内部隐式默认值
@Service
public class BadExampleWorkerService {

    private static final int DEFAULT_BATCH_SIZE = 20;

    @Autowired
    private AthenaProperties properties;
}
```

---

## 3. 控制流、复杂度与代码组织

### 3.1 量化阈值

以下阈值配置于 [checkstyle.xml](file:///Users/udouble/Documents/code/Athena_Java/backend/config/checkstyle/checkstyle.xml)，豁免文件 [checkstyle-suppressions.xml](file:///Users/udouble/Documents/code/Athena_Java/backend/config/checkstyle/checkstyle-suppressions.xml) 保持 0 条豁免：

| 指标 | Checkstyle 模块 | 硬上限 | 推荐上限 | 级别 |
| :--- | :--- | :--- | :--- | :--- |
| 单文件行数 | `FileLength` | 1000 行 | 业务类 600 行 | `[强制门禁]` |
| 单方法非空行数 | `MethodLength`（`countEmpty=false`） | 120 行 | 60 行 | `[强制门禁]` |
| 圈复杂度 | `CyclomaticComplexity` | 15 | 10 | `[强制门禁]` |
| `if` 嵌套深度 | `NestedIfDepth` | 3 层 | 2 层 | `[强制门禁]` |
| `for` / `while` 嵌套深度 | `NestedForDepth` | 2 层 | 1 层 | `[强制门禁]` |
| `try` 嵌套深度 | `NestedTryDepth` | 2 层 | 1 层 | `[强制门禁]` |

### 3.2 线性控制流与拆分策略

- **`[推荐实践]` 卫语句早返回**：先校验异常分支并立即返回或抛出异常，使主干逻辑保持在最外层缩进。
- **`[强制门禁]` 控制流基础约束**：所有条件与循环分支必须使用花括号（`NeedBraces`）；禁止空代码块（`EmptyBlock` 允许仅包含注释说明的空块）；禁止空语句（`EmptyStatement`）；`switch` 语句的 `default` 分支位于末尾（`DefaultComesLast`）；禁止冗余布尔返回（`SimplifyBooleanReturn`）。
- **`[推荐实践]` 包级协作者拆分**：单一 Service 接近 600 行或承担多项子职责时，按职责拆分为包级可见或同模块协作者，命名遵循既有约定：`*Support`、`*Projector`、`*Validator`、`*Executor`、`*Normalizer`。

**正反例（卫语句降嵌套）：**

```java
// 正例：卫语句保持线性控制流
public void cancelRun(String runId, String operatorId) {
    if (runId == null || runId.isBlank()) {
        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "run_id_required");
    }
    RunEntity entity = runMapper.selectById(runId);
    if (entity == null) {
        throw new DomainException(HttpStatus.NOT_FOUND, "run_not_found");
    }
    if (entity.isTerminal()) {
        return;
    }
    transitionToCancelled(entity, operatorId);
}

// 反例：深层嵌套
public void cancelRunBad(String runId, String operatorId) {
    if (runId != null && !runId.isBlank()) {
        RunEntity entity = runMapper.selectById(runId);
        if (entity != null) {
            if (!entity.isTerminal()) {
                transitionToCancelled(entity, operatorId);
            }
        }
    }
}
```

### 3.3 分包与 Java 25 语言特性

- **`[推荐实践]` 模块标准分包**：按职责划分为 `controller`、`service`、`mapper`、`entity`、`model`、`runtime`、`worker`、`client`、`provider` 等子包；新增包结构优先与相邻模块保持一致。
- **`[推荐实践]` Java 25 特性使用**：
  - 不可变 DTO、值对象、查询投影优先使用 `record`。
  - 有限状态分支与协议事件优先使用 `sealed interface` 配合穷举 `switch` 表达式。
  - `var` 仅用于右侧构造表达式或字面量已直接表明类型的局部变量。
  - 禁止依赖 JDK 预览特性（`--enable-preview`），并发与上下文传播统一使用 JDK 25 正式 API（如虚拟线程与已转正的 `ScopedValue`）。

---

## 4. 代码可读性规范

### 4.1 结构与抽象层级（SLAP 与阅读顺序）

- **`[评审红线]` 单一抽象层级原则（SLAP）**：高层编排方法只表达业务步骤序列，不与字节编解码、JSON 解析、字符串拼装或底层字段映射细节混写。参考 `AthenaToolInterceptorAdapter.buildInvocation`，将描述检索、参数解析、元数据构造与对象装配分别下沉至独立私有方法。
- **`[推荐实践]` 自顶向下阅读顺序**：调用方法位于上方，被调用的 `private` 辅助方法按首次调用顺序紧随其后，减少阅读时的跨区域跳转。
- **`[推荐实践]` 类内成员固定排列顺序**：`static final` 常量 → 实例字段 → 构造器 → `public` 方法 → 包级可见方法 → `private` 辅助方法 → 嵌套 `record` 与内部类型。

### 4.2 方法签名与参数清晰度

- **`[评审红线]` 参数个数上限**：新编写的普通业务方法参数建议 `<= 4` 个、硬性评审红线 `<= 5` 个（不含 DI 构造器、`record` 声明与 Controller 路由映射）。超过阈值时封装为具名 `record` 参数对象。
- **`[评审红线]` 避免连续同类型参数混淆**：同一方法签名出现 3 个及以上连续同类型参数（尤其是连续 `String`、`boolean`、`int`）时，封装为具名 `record` 或值对象，防止调用方传参错位。
- **`[评审红线]` 避免 `boolean` 标志参数**：用于切换执行分支的 `boolean` 参数优先拆分为独立具名方法（例如 `publishDraft` 与 `publishImmediately`），或改用语义化枚举。

**正反例（参数对象与独立方法）：**

```java
// 正例：参数封装为 record，分支拆分为独立具名方法
public record DispatchCommand(
        String sessionId,
        String branchId,
        String runId,
        String operatorId,
        CapabilityPolicy effectivePolicy) {}

public void dispatchImmediately(DispatchCommand command) {
    // ...
}

public void dispatchAsDraft(DispatchCommand command) {
    // ...
}

// 反例：超过 5 个参数、连续同类型 String 易传错、boolean 切换分支
public void dispatch(
        String sessionId,
        String branchId,
        String runId,
        String operatorId,
        String traceId,
        CapabilityPolicy effectivePolicy,
        boolean draftMode) {
    // ...
}
```

### 4.3 表达式与逻辑可读性

- **`[强制门禁]` 基础表达式约束**：禁止冗余布尔表达式（Checkstyle `SimplifyBooleanExpression`，例如 `flag == true`）与表达式内部赋值（Checkstyle `InnerAssignment`，例如 `if ((x = next()) != null)`）。
- **`[评审红线]` 消除魔法数字与魔法字符串**：除 `0`、`1`、`-1`、空字符串等显而易见的字面量外，业务状态码、协议键名、工具名称与阈值须提取为具名常量或枚举（参考 `AthenaToolInterceptorAdapter` 中的 `TOOL_SANDBOX_EXECUTE`、`ARG_SCRIPT`、`META_SCRIPT_SHA256`）。
- **`[评审红线]` 复杂布尔条件具名化**：包含 3 个及以上逻辑运算符或嵌套否定的条件表达式，提取为具名局部 `boolean` 变量或 `private boolean isXxx(...)` 谓词方法；优先使用正向条件表达，避免多重否定（例如 `!isNotEmpty`）。注：`BooleanExpressionComplexity`（`max=3`）在存量代码中命中 51 处，未启用为强制门禁，按评审红线逐次收敛。
- **`[评审红线]` 禁止嵌套三元运算符**：三元运算符仅用于单层简单赋值；涉及多分支或副作用时改用 `if-else` 或 `switch` 表达式。
- **`[推荐实践]` 限制 Stream / Lambda 链复杂度**：单条 Stream 流水线建议不超过 3~4 个中间操作；Lambda 体超过 3 行或包含异常处理时，提取为具名方法并通过方法引用（`this::xxx`）调用。

**正反例（谓词提取与方法引用）：**

```java
// 正例：提取具名谓词，Stream 使用方法引用
List<ToolInvocation> pendingApprovals = invocations.stream()
        .filter(this::requiresManualApproval)
        .toList();

private boolean requiresManualApproval(ToolInvocation invocation) {
    boolean isHighRisk = invocation.sideEffectLevel() == SideEffectLevel.WRITE;
    boolean isUnapproved = !invocation.approved();
    return isHighRisk && isUnapproved;
}

// 反例：内联多重条件与复杂 Lambda 逻辑
List<ToolInvocation> pendingApprovalsBad = invocations.stream()
        .filter(inv -> inv != null && !(inv.sideEffectLevel() != SideEffectLevel.WRITE) && !inv.approved())
        .toList();
```

### 4.4 语义化命名规范

- **`[评审红线]` 禁止模糊泛化命名**：避免无上下文区分度的类名、方法名与变量名（如 `handle`、`process`、`doWork`、`data`、`info`、`temp`、`obj`、`flag`、`result2`）；方法名须直接体现动作与结果。
- **`[推荐实践]` 方法动词前缀约定**：
  - 查询必存在或抛异常：`get*` / `require*`
  - 查询可能为空：`find*`（返回 `Optional<T>` 或 `@Nullable T`）
  - 列表或批量查询：`list*` / `search*`
  - 布尔判断：`is*`、`has*`、`can*`、`should*`、`supports*`
  - 转换与装配：`to*`、`from*`、`build*`、`parse*`、`format*`
  - 状态变更与校验：`create*`、`update*`、`delete*`、`transition*`、`validate*`、`ensure*`
- **`[评审红线]` 领域术语一致性**：同一业务概念在数据库列名、Entity 字段、DTO 字段、Service 方法与错误码中保持统一术语，避免混用同义词（例如在同一链路混用 `userId`、`accountId`、`operatorUid` 指代同一用户标识）。
- **`[推荐实践]` 避免生僻缩写**：除业界通用缩写（`id`、`url`、`http`、`json`、`llm`、`mcp`、`sse`、`sql`、`dto`、`ttl`）外，使用完整英文单词。

### 4.5 空值（`@Nullable`）与 `Optional` 表达规范

- **`[评审红线]` 显式 `@Nullable` 契约**：统一使用 `org.springframework.lang.Nullable` 标注允许为 `null` 的方法参数、返回值与字段；未标注 `@Nullable` 的位置默认视为非空。
- **`[评审红线]` `Optional` 使用边界**：`Optional<T>` 仅用于查询或查找方法的返回值，禁止作为类字段、集合元素或方法参数；禁止在判空后直接调用无保护的 `Optional.get()`，改用 `orElse`、`orElseThrow` 或 `map`。
- **`[评审红线]` 集合与数组不返回 `null`**：返回 `List`、`Set`、`Map` 的方法在无数据时返回空集合（`List.of()`、`Set.of()`、`Map.of()`），避免调用方编写冗余判空。
- **`[推荐实践]` 避免深层 `null` 判空链**：通过前置卫语句或不可变默认值对象收敛空值分支。

### 4.6 行宽、垂直留白与逻辑分段

- **`[推荐实践]` 单行长度**：建议控制在 `<= 120` 字符以内（SQL Text Block、长 URL、`import` 语句除外）；长方法签名或链式调用按参数或操作符边界垂直折行对齐。
- **`[推荐实践]` 逻辑分段留白**：方法体内按“参数校验 → 数据加载 → 核心计算 → 持久化/返回”等语义段落以单个空行分隔，段落内部保持紧凑，不在无语义边界处插入多余空行。

---

## 5. 数据层与 API 契约

### 5.1 API 边界隔离与 PATCH 语义

- **`[强制门禁]` Controller 禁止直接暴露 `@TableName` 实体**：所有标注 `@RestController` 或 `@Controller` 的 `public` 方法，其参数类型与返回值类型（含 `ResponseEntity<T>`、`List<T>`、`Map<K, V>` 等泛型参数与通配符边界）禁止引用标注 `@TableName` 的实体类。由 `ArchitectureGuardrailTest.controllers_must_not_expose_table_entities` 校验；当前存量基线 [legacy-controller-entity-baseline.txt](file:///Users/udouble/Documents/code/Athena_Java/backend/src/test/resources/architecture/legacy-controller-entity-baseline.txt) 为空。
- **`[评审红线]` 显式区分读写模型与入参校验**：Controller 请求体与查询参数须启用 Jakarta Bean Validation（`@Valid`、`@Validated`、`@NotBlank` 等），显式区分创建请求、更新请求与响应模型。
- **`[评审红线]` PATCH 语义显式区分“未传”与“置空”**：需要支持局部清空字段的 PATCH 接口统一使用 [PatchField.java](file:///Users/udouble/Documents/code/Athena_Java/backend/src/main/java/com/athena/common/PatchField.java) 表达三态语义（未提供 / 显式为 `null` / 显式新值）。

### 5.2 Entity 与 MyBatis-Plus

- **`[强制门禁]` Entity 禁止新增无类型动态字段**：标注 `@TableName` 的实体类禁止新增 `Map<String, Object>` 或 `List<Map<String, Object>>` 类型字段。由 `ArchitectureGuardrailTest.entities_must_not_declare_untyped_map_or_list_map_fields` 校验，已有 JSONB 载荷字段在测试白名单中受控维护。
- **`[评审红线]` 可空字段清空策略**：MyBatis-Plus 默认更新策略忽略 `null` 值。业务允许通过更新接口显式清空为 `NULL` 的可空字段，必须在对应实体属性标注 `@TableField(updateStrategy = FieldStrategy.ALWAYS)`。

**正例（可空字段显式更新策略）：**

```java
@TableField(updateStrategy = FieldStrategy.ALWAYS)
private String ownerDepartmentId;
```

### 5.3 Flyway 数据库迁移

- **`[评审红线]` 迁移脚本命名与不可变性**：
  - 文件置于 `backend/src/main/resources/db/migration/`，命名遵循 `V<递增整数>__<snake_case描述>.sql`（例如 `V30__add_branch_graph_version_binding.sql`）。
  - 已合并发布的迁移脚本禁止修改，后续 Schema 或数据修正一律追加新版本迁移文件。
  - 新增字段与约束须评估历史数据回填与滚动发布兼容性；涉及高频查询、回收或排序的新条件须同步补充索引。

### 5.4 事务与并发幂等

- **`[评审红线]` 事务边界收敛**：`@Transactional` 仅标注在 Service 层编排方法；禁止在事务内持有数据库连接发起外部 HTTP、LLM 推理、MinIO 对象上传或长耗时文件解析。
- **`[评审红线]` 幂等与并发控制**：创建/提交类写接口与重试动作须设计幂等键或唯一约束冲突处理；后台异步 Worker 抢占任务须采用租约（Lease）或原子状态更新防止多实例重复执行。

### 5.5 异常与错误契约

- **`[评审红线]` 统一领域异常**：业务校验失败与可预期错误统一抛出 [DomainException.java](file:///Users/udouble/Documents/code/Athena_Java/backend/src/main/java/com/athena/web/DomainException.java)，传入精确的 `HttpStatus` 与稳定蛇形错误码 `code`（可选 `field`、`memberPath`）。由 [GlobalExceptionHandler.java](file:///Users/udouble/Documents/code/Athena_Java/backend/src/main/java/com/athena/web/GlobalExceptionHandler.java) 统一序列化为 `{"detail": ...}`。
- **`[评审红线]` 校验错误脱敏**：参数校验返回 422 时禁止回显用户提交的原始输入值（`GlobalExceptionHandler.handleMethodArgumentNotValid` 已仅输出 `loc`、`msg`、`type`），避免泄露 API Key 或密码。
- **`[评审红线]` 禁止静默吞异常**：禁止无日志、无恢复说明的空 `catch` 块。确实需要忽略预期异常时，须在 `catch` 块内注明忽略原因并补充对应注释。

**正例（领域异常）：**

```java
throw new DomainException(HttpStatus.CONFLICT, "mcp_server_name_conflict", "name", null);
```

---

## 6. 代码格式、命名、注释与可观测性

### 6.1 导入、修饰符与命名约束

以下约束均由 [checkstyle.xml](file:///Users/udouble/Documents/code/Athena_Java/backend/config/checkstyle/checkstyle.xml) 自动拦截：
- **`[强制门禁]` 导入规范**：禁止未使用导入（`UnusedImports`）、冗余导入（`RedundantImport`）、通配符导入（`AvoidStarImport`）与非法 JDK 内部包导入（`IllegalImport`）。
- **`[强制门禁]` 基础语法与修饰符**：单行单语句（`OneStatementPerLine`）、覆写 `equals` 时必须覆写 `hashCode`（`EqualsHashCode`）、修饰符顺序符合 JLS（`ModifierOrder`）、禁止冗余修饰符（`RedundantModifier`）。
- **`[强制门禁]` 命名规范**：包名全小写（`PackageName`）、类名大驼峰（`TypeName`）、方法名/成员字段/参数/局部变量小驼峰（`MethodName`、`MemberName`、`ParameterName`、`LocalVariableName`）；常量全大写加下划线，日志字段允许命名为 `log`（`ConstantName`，正则 `^log$|^[A-Z][A-Z0-9]*(_[A-Z0-9]+)*$`）。

### 6.2 Javadoc 与注释标准

- **`[评审红线]` 对外契约必写 Javadoc**：新编写的 `public` 类、SPI 接口及 Controller 端点方法必须编写完整 Javadoc，说明职责、核心参数语义、返回值含义与会抛出的关键领域异常。
- **`[评审红线]` 内部实现仅写 Why 注释**：内部方法与包级实现类不编写复述代码行为（What）的注释；仅在阐明设计动因（Why）、非显式并发/事务不变量或外部协议兼容性陷阱时编写简短注释。
- **`[推荐实践]` 存量注释保持稳定**：不要求为历史存量代码批量补齐或删除既有 Javadoc，变更仅覆盖本次新增或实质性重构的接口边界。

### 6.3 日志与可观测性

- **`[强制门禁]` 禁止标准输出与堆栈直打**：`com.athena.cli` 及其子包之外的生产代码禁止访问 `System.out`、`System.err` 或调用 `Throwable.printStackTrace()`，统一使用 SLF4J。由 `ArchitectureGuardrailTest.no_stdout_stderr_or_print_stack_trace` 校验（当前 0 违规）。
- **`[评审红线]` 参数化日志与敏感信息脱敏**：统一使用 `log.info("event_name key={}", value)` 参数化格式，禁止字符串拼接构建日志；严禁日志输出密码、API Key、访问令牌、Session Cookie、Authorization 头及未脱敏的敏感请求体。

---

## 7. 测试策略与门禁体系

### 7.1 无 Mock 集成测试边界

- **`[强制门禁]` 禁用 Mock 框架与动态代理**：全仓测试代码禁止依赖 `org.mockito`、`okhttp3.mockwebserver` 与 `java.lang.reflect.Proxy`。由 `TestStrategyGuardrailTest.no_new_mock_frameworks_in_tests` 校验，当前基线 [legacy-mock-tests-baseline.txt](file:///Users/udouble/Documents/code/Athena_Java/backend/src/test/resources/architecture/legacy-mock-tests-baseline.txt) 为空。
- **`[评审红线]` 禁止为方便测试编写或改动正式代码**：生产代码中禁止新增仅供测试使用的构造器、方法、配置开关或分支判断，禁止为测试放宽正式类与成员的访问修饰符；测试须通过正式接口、标准配置边界及既定协议桩完成验证。
- **`[评审红线]` 内部依赖走真实实现**：PostgreSQL（隔离 Schema + Flyway 迁移）、Redis、MinIO、Qdrant 以及模块间 Service / Mapper 必须使用真实依赖执行集成测试。
- **`[推荐实践]` 外部 HTTP 与回调替身边界**：
  - 无法在本地部署的外部第三方 HTTP API（OpenAI/Anthropic/飞书/OCR 等）允许使用本地 JDK `com.sun.net.httpserver.HttpServer` 协议桩验证请求格式、流式解析、超时与错误分支。
  - 验证调度器、异步回调或故障注入时，允许使用少量无框架的手写记录器/Fake（例如 `RecordingRunExecutor`）。

### 7.2 文档驱动端到端（E2E）测试

- **`[评审红线]`**：涉及核心主流程、权限边界、多阶段编排或外部接口契约变更时，按设计文档/测试用例文档执行完整的端到端验证并留存测试报告（参考 `docs/e2e-test-report-*.md`）。

### 7.3 本地自查与 CI 门禁命令

本机默认 JDK 为 26 时，需显式指定 Homebrew 安装的 JDK 25 运行 Maven（`pom.xml` 配置了 `release=25`）：

```bash
# 1. Checkstyle 静态检查（0 违规）
mvn -f backend/pom.xml -B checkstyle:check

# 2. ArchUnit 架构与测试策略门禁（11 条测试）
JAVA_HOME=/opt/homebrew/opt/openjdk@25 mvn -f backend/pom.xml -B test \
  -Dtest=ArchitectureGuardrailTest,TestStrategyGuardrailTest -Dcheckstyle.skip=true

# 3. 按模块执行目标集成测试（示例）
JAVA_HOME=/opt/homebrew/opt/openjdk@25 mvn -f backend/pom.xml -B test \
  -Dtest="com.athena.run.**.*Test" -Dcheckstyle.skip=true
```

CI 流水线定义见 [backend-ci.yml](file:///Users/udouble/Documents/code/Athena_Java/.github/workflows/backend-ci.yml)，自动拉起 PostgreSQL 16、Redis 7、Qdrant 与 MinIO 服务执行全量门禁与集成测试。

---

## 8. 自动化门禁映射总表

### 8.1 Checkstyle 门禁（`backend/config/checkstyle/checkstyle.xml`）

| 规则模块 | 关键参数 | 存量状态 |
| :--- | :--- | :--- |
| `FileLength` | `max=1000` | 0 违规 |
| `MethodLength` | `max=120, countEmpty=false` | 0 违规 |
| `CyclomaticComplexity` | `max=15` | 0 违规 |
| `NestedIfDepth` | `max=3` | 0 违规 |
| `NestedForDepth` | `max=2` | 0 违规 |
| `NestedTryDepth` | `max=2` | 0 违规 |
| `UnusedImports` / `RedundantImport` / `AvoidStarImport` / `IllegalImport` | 默认 | 0 违规 |
| `NeedBraces` / `EmptyBlock` / `EmptyStatement` | `EmptyBlock.option=TEXT` | 0 违规 |
| `EqualsHashCode` / `DefaultComesLast` / `OneStatementPerLine` / `SimplifyBooleanReturn` | 默认 | 0 违规 |
| `SimplifyBooleanExpression` / `InnerAssignment` | 默认 | 0 违规 |
| `ModifierOrder` / `RedundantModifier` | 默认 | 0 违规 |
| `PackageName` / `TypeName` / `MethodName` / `MemberName` / `ParameterName` / `LocalVariableName` | 默认 | 0 违规 |
| `ConstantName` | `format=^log$\|^[A-Z][A-Z0-9]*(_[A-Z0-9]+)*$` | 0 违规 |

### 8.2 ArchUnit 门禁

| 测试类 | 测试方法 | 约束摘要 | Baseline 文件 |
| :--- | :--- | :--- | :--- |
| `ArchitectureGuardrailTest` | `no_new_top_level_package_cycles` | 顶层包无循环依赖（DAG） | `legacy-cycle-edges-baseline.txt`（空） |
| `ArchitectureGuardrailTest` | `business_packages_must_not_depend_on_llm_provider_or_sdks` | 业务包禁直接依赖 LLM Provider/SDK | 无（0 违规） |
| `ArchitectureGuardrailTest` | `entities_must_not_declare_untyped_map_or_list_map_fields` | `@TableName` 实体禁新增无类型 Map 字段 | 类内白名单 |
| `ArchitectureGuardrailTest` | `unconditional_internal_beans_must_not_be_nullable_in_di_constructors` | 无条件内部 Bean 禁可空注入 | 无（0 违规） |
| `ArchitectureGuardrailTest` | `no_new_cross_module_mapper_dependencies` | 禁新增跨模块 Mapper 直接依赖 | `legacy-cross-module-mapper-baseline.txt`（锁定存量） |
| `ArchitectureGuardrailTest` | `business_classes_must_not_inject_root_athena_properties` | 禁新增根 `AthenaProperties` 注入 | `legacy-full-properties-baseline.txt`（锁定 5 个存量类） |
| `ArchitectureGuardrailTest` | `no_field_injection` | 禁 `@Autowired` / `@Resource` 字段注入 | 无（0 违规） |
| `ArchitectureGuardrailTest` | `controllers_must_not_depend_on_mappers` | Controller 禁直接依赖 Mapper | 无（0 违规） |
| `ArchitectureGuardrailTest` | `no_stdout_stderr_or_print_stack_trace` | 禁 `System.out`/`err`/`printStackTrace`（`cli` 除外） | 无（0 违规） |
| `ArchitectureGuardrailTest` | `controllers_must_not_expose_table_entities` | Controller 禁暴露 `@TableName` 实体 | `legacy-controller-entity-baseline.txt`（空） |
| `TestStrategyGuardrailTest` | `no_new_mock_frameworks_in_tests` | 禁 Mockito / MockWebServer / `Proxy` | `legacy-mock-tests-baseline.txt`（空） |

> 所有 Baseline 文件仅允许减少，禁止通过 `-Darchitecture.updateBaseline=true` 新增违规条目。
