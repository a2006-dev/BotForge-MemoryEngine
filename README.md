# BotForge Memory Engine v0.1

独立于 Agent / QQ 接入层的记忆基础设施（Kotlin/JVM + 协程 + JDBC SQLite + FTS5）。
不做 UI、不做聊天、不做 Agent、不绑定模型供应商；供 BotForge 等宿主作为库依赖嵌入。

## 模块结构

| 模块 | 文件 | 职责 |
|---|---|---|
| 数据模型 | `Models.kt` | `SessionKey` / `ChatType`、`MessageRecord`、`MemoryRecord`、`StructuredSummary`、`SessionSummaryRecord`、`TaskContextRecord`、`ContextRequest`、`TokenBudget`、`MemoryQuery`、`ScoredMemory`、`MemoryCandidate` |
| JSON 与校验 | `Json.kt` | 极简 JSON 解析/序列化；`StructuredSummaryJson` 对 10 个固定键做严格校验（缺键/类型不符即判无效） |
| 契约接口 | `Contracts.kt` | `TokenCounter`、`ModelInvoker`、`SummaryGenerator`、`MemoryExtractor`、`MemoryConflictResolver`、`MemoryEngine`、`SecretGuard` |
| 存储层 | `Storage.kt` | `MemoryDao` 接口 + `SqliteMemoryDao`（其他模块不直接执行 SQL）；`FtsTokenizer` 负责中文分词 |
| 引擎 | `Engines.kt` | `MemoryManager`（作用域/去重/冲突/评分）、`CompactionEngine`（互斥压缩+安全提交）、`ContextManager`（预算与上下文重建） |
| 编排与适配 | `Orchestrator.kt` | `MemoryOrchestrator`（公开 API 唯一入口）、`PromptSummaryGenerator` / `PromptMemoryExtractor` / `PromptConflictResolver`（基于 `ModelInvoker`）、`MemoryEngines` 装配工厂 |

## 关键设计

- **会话隔离**：`SessionKey(platform, botAccountId, chatType, chatId)`，`stableId()` 是数据库主键。`ChatType.PRIVATE/GROUP` 分开，私聊与群聊互不可见；同一会话换 Agent 仍读原记忆（消息保留 `agentId`）。
- **GLOBAL 记忆**：作用域过滤永远先于相关性检索；`MemoryQuery.includeGlobal` 默认 false，写入 GLOBAL 需 `allowGlobalMemoryWrite=true`，未授权的读/写均被拒绝。
- **消息追加式**：`appendMessage` 幂等（同会话 `messageId` 唯一）。压缩不删除消息，只推进摘要覆盖水位。工具调用参数、执行状态、结果引用均保留在独立列。
- **60% 压缩**：`usage = 预计请求 Token / (窗口 - 输出预留)`，超过 `compactThreshold`（默认 0.60）或历史超预算时触发。`TokenCounter` 是可替换抽象（默认 `conservative`：CJK 1 字≈1 token，其他 4 字符≈1 token，向上取整）。
- **安全提交**：每会话一个 `Mutex`（同会话并发压缩串行、后到者看到水位直接 SKIPPED）；快照 → 生成 → JSON 结构校验 → 覆盖范围校验 → 事务写新版本并激活；任何一步失败返回 `FAILED`，旧摘要保持有效，可重试。压缩期间新消息照常追加且不会被提前覆盖。
- **摘要版本**：每次压缩插入新版本，`is_active` 标记唯一生效版本，旧版本永久保留；`covered_from_message_id` / `covered_until_message_id` 连续推进。
- **检索**：SQLite FTS5 虚表 `memory_fts`（`unicode61`）+ CJK 逐字空格分词，`bm25()` 得相关性 R；排序公式 `S = 0.35R + 0.25I + 0.20T + 0.20C`，T 按半衰期指数衰减。支持分类、时间、重要度过滤与 limit。
- **记忆写入**：提取器只产出 `MemoryCandidate`，必须经 `MemoryManager.ingest()`：作用域校验 → 敏感凭据过滤（`SecretGuard`）→ 同作用域同分类同标题同内容去重合并 → 冲突处理（明确纠正 SUPERSEDE / 解析器判定 / 不确定则旧记忆保持 ACTIVE、新候选 PENDING_CONFIRM 并共享 `conflictGroup`）。`MODEL_INFERRED` 且可信度低于 0.60 默认 PENDING_CONFIRM。
- **来源追溯**：记忆保留 `sourceMessageIds`、`sourceType`、`confidence`；上下文块 `sourceIds` 指向被注入的记忆。
- **安全**：API Key / 密码 / 令牌 / 手机号等均不会进入长期记忆；`SecretGuard.redact/forLog` 供日志脱敏。
- **模型抽象**：引擎不访问网络、不绑定供应商，只依赖 `ModelInvoker`（超时 + `withTimeout`），并支持注入 `SummaryGenerator` / `MemoryExtractor` / `MemoryConflictResolver` 实现。

## 公开 API

```kotlin
val dao = SqliteMemoryDao("memengine.db")
val engine: MemoryEngine = MemoryEngines.create(dao, EngineConfig(modelId = "my-model"), invoker = myModelInvoker)
engine.appendMessage(session, MemoryMessage(role = MessageRole.USER, content = "记住 我喜欢深色模式"))
val ctx = engine.buildContext(ContextRequest(session = session, currentUserMessage = "你好"))
engine.extractMemories(session)
engine.retrieve(MemoryQuery(session, "深色模式"))
engine.compactContext(session)
engine.updateMemory(record); engine.deleteMemory(memoryId)
```

## 构建与测试

    gradle test         # 需要 JDK 17 与 Gradle 8.10+；GitHub Actions 会自动跑

21 个测试覆盖：SessionKey 唯一性、私聊/群聊/不同群聊隔离、同会话换 Agent、消息持久化（含工具调用字段）、长期记忆增改删、摘要版本与覆盖区间、60% 触发、压缩后上下文重建、失败不覆盖旧摘要并可重试、压缩期间新消息不丢、并发压缩互斥去重与并发追加、FTS5 检索与过滤、评分公式、来源追溯、跨会话不交叉与 GLOBAL 授权、敏感凭据阻断、冲突保留历史、模型抽象与失败回退、TokenCounter、任务上下文分离。
