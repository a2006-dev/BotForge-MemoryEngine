# BotForge Memory Engine v0.2.4

独立记忆引擎（Kotlin/JVM + 协程），提供会话隔离的原始消息、结构化摘要、长期记忆、任务上下文、基于 Token 预算的自动上下文压缩和 SQLite FTS5 检索。

不依赖 QQ / UI / 具体 Agent，核心逻辑与存储实现分离，可嵌入 BotForge Android 应用（minSdk 26）或独立 JVM 服务。

## 模块结构

| 模块 | 内容 |
|---|---|
| `memory-core` | 数据模型、契约接口、记忆管理、压缩引擎、上下文管理、编排 API、Token 注册表。**不包含任何 `java.sql` 或存储实现**，可运行于 Android 与 JVM。 |
| `memory-storage-jvm` | JVM SQLite 实现（`org.xerial:sqlite-jdbc`），供桌面 / 服务端使用。 |
| `memory-storage-android` | Android 原生 `SQLiteDatabase` / `SQLiteOpenHelper` 实现（`minSdk 26`，FTS5 + 旧版降级），不依赖 sqlite-jdbc。 |

`memory-core` 只依赖 `kotlinx-coroutines-core`。两个存储模块实现同一个 `com.botforge.memory.MemoryDao` 契约。

## 构建与测试

    gradle :memory-core:test :memory-storage-jvm:test
gradle :memory-storage-android:testDebugUnitTest   # 需要 Android SDK 34

要求 JDK 17、Kotlin 1.9.22、Gradle 8.10+。GitHub Actions 会分别跑 JVM 与 Android 两个 job。

## 关键设计

- **会话隔离**：`SessionKey(platform, botAccountId, chatType, chatId)`；私聊、群聊、不同群聊、不同机器人账号、不同平台互不可见；同会话换 Agent 仍读原记忆。`GLOBAL` 记忆需显式授权才可读/写。
- **提取一致性**：`extractMemories()` / `extractMemoriesDetailed()` 先做模型提取与冲突判定，再在同一数据库事务内写入候选并通过 CAS 推进提取水位（`extraction_watermark`）；任何候选失败或水位不匹配都会回滚整个事务，水位不前进，可安全重试。
- **幂等写入**：每条记忆有 `dedup_key`（SHA-256）；相同作用域/分类/标题/内容合并来源与版本，不新增重复记录。`insertMessage` 以 `(session_id, message_id)` 唯一约束幂等。
- **Token 预算压缩**：`usage = 历史Token / 可用历史预算`，超过 `compactThreshold`（默认 0.60）或历史超预算时触发；保留最近原文按 **Token 预算** 而非固定条数决定；摘要超预算时由 `SummaryTrimmer` 逐级裁剪；压缩后目标使用率 `targetUsageAfterCompact`（默认 0.38，范围 35%–40%）；摘要生成/校验/存储失败不覆盖旧摘要，可重试。
- **安全提交**：每会话 `Mutex` 串行；同会话并发压缩去重（后到者 SKIPPED）；原始消息永不删除；工具调用参数/状态/结果引用与任务上下文独立保存。
- **当前消息去重（v0.2.4 加强）**：`buildContext()` 从历史中排除当前消息 ID（`currentUserMessageId` / `persistCurrentUserMessage`），并去除末尾同内容重复消息；自动压缩时这些排除 ID 通过 `CompactionParams.excludeMessageIds` 传入 `CompactionEngine`，压缩只处理第一个被排除消息之前的消息，摘要的 `coveredUntilMessageId` 不会跨过当前消息，因此当前消息不会同时出现在摘要和 `CURRENT_USER_MESSAGE` 块中，历史消息仍正常参与压缩。 `persistCurrentUserMessage = true` 且未显式传 `currentUserMessageId` 时，每次调用生成独立的 `cur:` 消息 ID（基于会话、内容、进程内单调序号与 `nanoTime`），同一会话中内容相同的两条消息不会被 `insertMessage` 的幂等约束吞掉；显式传入 `currentUserMessageId` 时仍保持原有幂等语义。
- **Tokenizer 注册**：`TokenizerRegistry.register(counter)` / `registerForModel(modelId, counter)` / `counterFor(modelId, name)`；默认保守估算（CJK 1 字≈1 token，其他 4 字符≈1 token），可接入模型官方 tokenizer。
- **存储升级**：schema 版本通过 `PRAGMA user_version` / `SQLiteOpenHelper.onUpgrade` 迁移。v1→v2 新增 `extraction_watermark` 与 `dedup_key`；v2→v3 在回填 `dedup_key` 后把同一去重键下较旧的历史记录标为 `SUPERSEDED`，再为活跃状态（`ACTIVE`/`PENDING_CONFIRM`/`CONFLICT`）创建部分唯一索引 `idx_memories_dedup_live`，新库建库时执行同一套逻辑，JVM/Android 行为一致。
- **Android FTS 降级**：检索优先级 FTS5 → FTS4 → 普通 `memory_index`。运行时 FTS 查询/写入抛异常或检索结果为空时自动切到普通索引，并完整重建 `memory_index`（覆盖全部未删除历史记忆与后续新记忆），不会出现已有记录搜不到的状态。
- **上下文预算安全**：`buildContext()` 对 system prompt、tool definitions、long-term memory、task context、current user message、reserved output 全部计入 Token 预算；长期记忆和任务上下文按预算比例裁剪；固定内容超出窗口时返回 `ContextStatus.BUDGET_INSUFFICIENT`（带 `budgetExceededByTokens`），不会假装构建成功；正常返回时 `estimatedRequestTokens` 一定不超过 `contextWindow`。`ContextRequest.tokenBudget > 0` 时取 `min(modelContextWindow, tokenBudget)` 作为有效窗口。
- **压缩目标校验**：`SummaryTrimmer` 在目标预算为 0 或很小时同样会裁剪摘要；无法满足目标时 `CompactionResult.succeeded` 为 false（`withinBudget` 校验），不把超预算结果标为压缩成功，也不覆盖旧摘要。
- **提取并发重试**：水位 CAS 冲突（并发提取）时自动重读水位并重试（最多 3 次），避免并发下丢失提取结果。
- **提取失败不推进水位（v0.2.2）**：`PromptMemoryExtractor` 遇到无 JSON 数组、非法 JSON、非数组、全部候选校验失败时抛出 `ExtractionOutputException`，提取返回 `RETRYABLE_FAILURE`，消息不会被跳过；只有合法的 `[]` 才视为成功且无新记忆。
- **Top-K 只取指定状态（v0.2.2）**：`MemoryQuery.statuses` 默认只含 `ACTIVE`，`MemoryManager.retrieve()` 在打分前按状态过滤，非 ACTIVE 记忆不会占用 Top-K 名额也不参与 FTS 排序；需要其他状态时显式传入 `statuses`。
- **Tokenizer 一致（v0.2.2）**：`ContextRequest.tokenizer`、`EngineConfig.tokenizer` 默认改为 `null`（未显式指定时按 `modelId` 走 `TokenizerRegistry.forModel`）；`ContextManager` 把本次构建解析出的 tokenizer 通过 `CompactionParams.tokenizer` 传给 `CompactionEngine`，上下文构建与压缩使用同一个计数器。
- **摘要乐观并发（v0.2.2）**：`MemoryDao.insertSummary(summary, expectedActiveVersion, expectedCoveredUntil)` 在事务内重读当前活跃摘要的版本与覆盖水位，不匹配则不写入并返回 `null`；`CompactionEngine` 在版本变化时把本次压缩记为 `FAILED`（错误包含 `concurrent summary update`），不会覆盖其他实例刚提交的摘要。JVM 与 Android 两套 DAO 语义一致。

## 公开 API

```kotlin
val dao = SqliteMemoryDao("memengine.db")               // JVM
// val dao = AndroidMemoryDao(context)                  // Android
val engine: MemoryEngine = MemoryEngines.create(dao, EngineConfig(modelId = "my-model"), invoker = myModelInvoker)
engine.appendMessage(session, MemoryMessage(role = MessageRole.USER, content = "记住 我喜欢深色模式"))
engine.extractMemories(session)
val ctx = engine.buildContext(ContextRequest(session = session, currentUserMessage = "你好"))
engine.retrieve(MemoryQuery(session, "深色模式"))
engine.compactContext(session)
```

## 接入 BotForge Android 主项目

1. 发布模块到本地 / 私有 Maven，或在主项目 `settings.gradle.kts` 里 `include` 本仓库的 `memory-core` 与 `memory-storage-android`。
2. 主项目模块依赖：`implementation(project(":memory-storage-android"))`（会传递 `memory-core`）。
3. 在应用启动时用 `AndroidMemoryDao(applicationContext)` 创建 DAO，注入模型 `ModelInvoker` 构造 `MemoryEngine`。
4. **不要**加入 `memory-storage-jvm`（`sqlite-jdbc` 不含 Android 原生库，会导致运行时崩溃）。
5. 引擎的 suspend API 自带 IO 调度（默认 `Dispatchers.Default`），从 `Dispatchers.IO`/主协程调用不会阻塞主线程。

## 测试

- JVM：`MemoryEngineTest`（21 项）+ `V02ConsistencyTest`（13 项）+ `V021BudgetSafetyTest`（6 项：长系统提示词/大量工具定义预算不足、长期记忆裁剪、任务上下文裁剪、target=0 摘要裁剪与不虚报成功、极端长消息与摘要裁剪、tokenBudget 优先级）+ `V021DedupMigrationTest`（2 项：新库唯一去重约束、v2 历史重复迁移）+ `V022StabilityFixTest`（5 项：提取非法输出不推进水位、检索排除非 ACTIVE、压缩与上下文使用同一 tokenizer、过期摘要提交被拒绝、并发覆盖时压缩失败）+ `V023CurrentMessageTest`（6 项：持久化当前消息在 keepRecent=0/1 下不被重复注入、不被摘要覆盖、历史仍被压缩、非持久化路径保持原行为、显式压缩仍覆盖全历史、被排除尾部消息不阻断历史压缩）+ `V024CurrentMessageIdTest`（5 项：同会话内容相同的多条消息均持久化且 ID 唯一、显式 messageId 仍幂等、相同内容仍被自动压缩排除且只注入一次、会话间仍隔离、未持久化时不写库）。
- Android：`AndroidMemoryDaoTest`（Robolectric，sdk 26：消息幂等、记忆 CRUD 与隔离、FTS 中文/英文检索、事务回滚、摘要版本与任务上下文、schema 迁移、引擎端到端流程、新装库 dedup 唯一约束、v2 历史重复迁移、FTS 运行时/写入故障降级后历史与新记忆可检索、摘要乐观并发拒绝过期提交、同内容多条消息持久化且 ID 唯一、相同内容仍被自动压缩排除）。
