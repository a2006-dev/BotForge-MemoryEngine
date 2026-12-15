package com.botforge.memory

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.exp
import kotlin.math.ln

/** 引擎默认配置（用于 compactContext(session) 这种只有会话参数的公开 API）。 */
data class EngineConfig(
    val modelContextWindow: Int = 8192,
    val maxOutputTokens: Int = 1024,
    val compactThreshold: Double = 0.60,
    val targetUsageAfterCompact: Double = 0.38,
    val keepRecentMessages: Int = 8,
    val tokenizer: String = TokenizerRegistry.DEFAULT,
    val modelId: String = "default",
)

fun formatMessageForPrompt(m: MessageRecord): String {
    val label = when (m.role) {
        MessageRole.SYSTEM -> "system"
        MessageRole.USER -> "user"
        MessageRole.ASSISTANT -> "assistant"
        MessageRole.TOOL -> "tool"
    }
    val tool = buildString {
        if (m.type == MessageType.TOOL_CALL) {
            append(" [tool_call name=").append(m.toolName ?: "?").append(" id=").append(m.toolCallId ?: "?")
            append(" args=").append(m.toolArguments ?: "{}").append(" status=").append(m.toolStatus?.name ?: "UNKNOWN").append("]")
        } else if (m.type == MessageType.TOOL_RESULT) {
            append(" [tool_result id=").append(m.toolCallId ?: "?").append(" status=").append(m.toolStatus?.name ?: "UNKNOWN")
            append(" resultRef=").append(m.toolResultRef ?: "-").append("]")
        }
    }
    return "$label(${m.type.name}): ${m.content}$tool"
}

/**
 * 长期记忆管理：所有写入/更新/删除/检索都经过作用域校验、敏感信息过滤、去重与冲突处理。
 * 提取器和模型永远不能直接操作存储。
 */
class MemoryManager(
    private val dao: MemoryDao,
    private val tokenizer: TokenCounter = TokenizerRegistry.get(),
) {

    /** 写入候选。返回落库（或合并到已有）的记录；被安全策略/作用域拒绝时返回 null。 */
    suspend fun ingest(
        session: SessionKey,
        candidate: MemoryCandidate,
        resolver: MemoryConflictResolver?,
        allowGlobalWrite: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): MemoryRecord? {
        val sessionId = session.stableId()
        // 1) 作用域校验：GLOBAL 必须显式授权
        if (candidate.scope == MemoryScope.GLOBAL && !allowGlobalWrite) return null
        // 2) 敏感凭据绝不进入长期记忆
        val title = candidate.title.trim()
        val content = candidate.content.trim()
        if (title.isEmpty() || content.isEmpty()) return null
        if (SecretGuard.containsSecret(title) || SecretGuard.containsSecret(content)) return null
        // 3) 字段规范化
        val importance = candidate.importance.coerceIn(0.0, 1.0)
        val baseConfidence = candidate.sourceType.baseConfidence
        val confidence = (candidate.confidence ?: baseConfidence).coerceIn(0.0, 1.0)
        val scopeId = if (candidate.scope == MemoryScope.GLOBAL) GLOBAL_SCOPE_ID else sessionId
        val sourceIds = candidate.sourceMessageIds.distinct()

        // 4) 只在该候选作用域内查找同名记忆（跨会话/跨作用域不参与去重与冲突）
        val inScope = dao.memoriesInScope(sessionId, includeGlobal = true)
            .filter { it.scope == candidate.scope && it.scopeId == scopeId }
        val key = normalizeKey(title)
        val normContent = normalizeKey(content)
        val live = inScope.filter {
            it.category == candidate.category && normalizeKey(it.title) == key &&
                it.status in setOf(MemoryStatus.ACTIVE, MemoryStatus.PENDING_CONFIRM, MemoryStatus.CONFLICT)
        }

        // 5a) 去重（优先于冲突）：同作用域 + 分类 + 标题 + 内容完全相同 → 合并来源与可信度，状态不变，不新增记录
        val exact = live.firstOrNull { normalizeKey(it.content) == normContent }
        if (exact != null) {
            val merged = exact.copy(
                sourceMessageIds = (exact.sourceMessageIds + sourceIds).distinct(),
                confidence = maxOf(exact.confidence, confidence),
                importance = maxOf(exact.importance, importance),
                version = exact.version + 1,
                updatedAt = now,
            )
            dao.updateMemory(merged)
            return merged
        }
        val existing = live.firstOrNull()

        if (existing == null) {
            // 低可信度的模型推断默认进入待确认，不能直接生效
            val status = if (candidate.sourceType == SourceType.MODEL_INFERRED &&
                confidence < MODEL_INFERRED_CONFIRM_THRESHOLD && !candidate.explicitCorrection
            ) MemoryStatus.PENDING_CONFIRM else MemoryStatus.ACTIVE
            val record = MemoryRecord(
                memoryId = java.util.UUID.randomUUID().toString(), scope = candidate.scope, scopeId = scopeId,
                category = candidate.category, title = title, content = content, importance = importance,
                confidence = confidence, sourceType = candidate.sourceType, sourceMessageIds = sourceIds,
                status = status, version = 1, supersedesId = null, conflictGroup = null,
                sessionId = sessionId, createdAt = now, updatedAt = now,
            )
            dao.insertMemory(record)
            return record
        }

        // 6) 冲突：同名不同内容。用户明确纠正优先，否则交给冲突解析器
        val decision = if (candidate.explicitCorrection) ConflictDecision.SUPERSEDE else try {
            resolver?.resolve(existing, candidate) ?: ConflictDecision.AMBIGUOUS
        } catch (_: Throwable) {
            // 模型不可用或异常：保守处理，保留旧记忆，新候选待确认
            ConflictDecision.AMBIGUOUS
        }

        return when (decision) {
            ConflictDecision.SUPERSEDE -> {
                dao.updateMemory(existing.copy(status = MemoryStatus.SUPERSEDED, version = existing.version + 1, updatedAt = now))
                val record = MemoryRecord(
                    memoryId = java.util.UUID.randomUUID().toString(), scope = candidate.scope, scopeId = scopeId,
                    category = candidate.category, title = title, content = content, importance = importance,
                    confidence = confidence, sourceType = candidate.sourceType, sourceMessageIds = sourceIds,
                    status = MemoryStatus.ACTIVE, version = 1, supersedesId = existing.memoryId, conflictGroup = null,
                    sessionId = sessionId, createdAt = now, updatedAt = now,
                )
                dao.insertMemory(record)
                record
            }
            ConflictDecision.NO_CONFLICT -> {
                val record = MemoryRecord(
                    memoryId = java.util.UUID.randomUUID().toString(), scope = candidate.scope, scopeId = scopeId,
                    category = candidate.category, title = title, content = content, importance = importance,
                    confidence = confidence, sourceType = candidate.sourceType, sourceMessageIds = sourceIds,
                    status = MemoryStatus.ACTIVE, version = 1, supersedesId = null, conflictGroup = null,
                    sessionId = sessionId, createdAt = now, updatedAt = now,
                )
                dao.insertMemory(record)
                record
            }
            ConflictDecision.CONFIRM, ConflictDecision.AMBIGUOUS -> {
                // 保留旧记忆（ACTIVE），新候选 PENDING_CONFIRM 并标记同一冲突组，等待用户确认
                val group = existing.conflictGroup ?: "conflict:${existing.memoryId}"
                if (existing.conflictGroup == null) {
                    dao.updateMemory(existing.copy(conflictGroup = group, updatedAt = now))
                }
                val record = MemoryRecord(
                    memoryId = java.util.UUID.randomUUID().toString(), scope = candidate.scope, scopeId = scopeId,
                    category = candidate.category, title = title, content = content, importance = importance,
                    confidence = confidence, sourceType = candidate.sourceType, sourceMessageIds = sourceIds,
                    status = MemoryStatus.PENDING_CONFIRM, version = 1, supersedesId = null,
                    conflictGroup = group, sessionId = sessionId, createdAt = now, updatedAt = now,
                )
                dao.insertMemory(record)
                record
            }
        }
    }

    private fun normalizeKey(s: String): String = s.trim().lowercase().replace(Regex("\\s+"), " ")

    /** 更新记忆：只能更新已存在的记忆；作用域保持不变，禁止跨作用域改写。 */
    fun update(record: MemoryRecord, now: Long = System.currentTimeMillis()): MemoryRecord {
        val existing = dao.getMemory(record.memoryId) ?: throw IllegalArgumentException("memory not found: ${record.memoryId}")
        require(!SecretGuard.containsSecret(record.title) && !SecretGuard.containsSecret(record.content)) {
            "refusing to store secret material in memory"
        }
        val updated = existing.copy(
            category = record.category, title = record.title.trim(), content = record.content.trim(),
            importance = record.importance.coerceIn(0.0, 1.0), confidence = record.confidence.coerceIn(0.0, 1.0),
            sourceType = record.sourceType, sourceMessageIds = record.sourceMessageIds.distinct(),
            status = record.status, version = existing.version + 1, updatedAt = now,
        )
        dao.updateMemory(updated)
        return updated
    }

    /** 删除记忆：标记 DELETED、同步移除检索索引，并使其不再被检索/注入。 */
    fun delete(memoryId: String, now: Long = System.currentTimeMillis()): Boolean {
        val existing = dao.getMemory(memoryId) ?: return false
        if (existing.status == MemoryStatus.DELETED) return true
        val deleted = existing.copy(status = MemoryStatus.DELETED, version = existing.version + 1, updatedAt = now)
        return dao.updateMemory(deleted)
    }

    fun get(memoryId: String): MemoryRecord? = dao.getMemory(memoryId)

    fun list(session: SessionKey, includeGlobal: Boolean = false): List<MemoryRecord> =
        dao.memoriesInScope(session.stableId(), includeGlobal)

    /**
     * 检索：先做 Session 作用域过滤（只取本会话 + 显式授权时的 GLOBAL），再做条件过滤，
     * 然后在小范围内做 FTS5 全文相关性检索，最后按 S = 0.35R + 0.25I + 0.20T + 0.20C 排序。
     */
    fun retrieve(query: MemoryQuery): List<ScoredMemory> {
        val sessionId = query.session.stableId()
        val scoped = dao.memoriesInScope(sessionId, query.includeGlobal)
            .filter { query.categories.isEmpty() || it.category in query.categories }
            .filter { query.fromTime == null || it.updatedAt >= query.fromTime }
            .filter { query.toTime == null || it.updatedAt <= query.toTime }
            .filter { it.importance >= query.minImportance }
        if (scoped.isEmpty()) return emptyList()

        val relevance = if (query.text.isBlank()) emptyMap()
        else dao.ftsSearch(scoped.map { it.memoryId }, query.text)
        // 有关键词时只返回真正命中 FTS 的记忆；无障碍降级由调用方自行处理
        val candidates = if (query.text.isBlank()) scoped else scoped.filter { (relevance[it.memoryId] ?: 0.0) > 0.0 }
        if (candidates.isEmpty()) return emptyList()

        val halfLifeMs = query.recencyHalfLifeDays.coerceAtLeast(0.001) * 86_400_000.0
        val scored = candidates.map { m ->
            val r = (relevance[m.memoryId] ?: 0.0).coerceIn(0.0, 1.0)
            val i = m.importance.coerceIn(0.0, 1.0)
            val ageMs = (query.now - m.updatedAt).coerceAtLeast(0).toDouble()
            val t = exp(-ln(2.0) * ageMs / halfLifeMs).coerceIn(0.0, 1.0)
            val c = m.confidence.coerceIn(0.0, 1.0)
            ScoredMemory(m, r, i, t, c, 0.35 * r + 0.25 * i + 0.20 * t + 0.20 * c)
        }
        return scored.sortedWith(compareByDescending<ScoredMemory> { it.score }.thenByDescending { it.record.updatedAt })
            .take(query.limit.coerceAtLeast(1))
    }

    fun renderForPrompt(memories: List<MemoryRecord>): String {
        if (memories.isEmpty()) return ""
        return memories.joinToString("\n") { m -> "- [${m.category.name}/v${m.version}/${m.sourceType.name}] ${m.title}: ${m.content} (conf=${fmt(m.confidence)}, imp=${fmt(m.importance)})" }
    }

    private fun fmt(d: Double): String = "%.2f".format(d)
}

/** 会话摘要渲染 + 任务上下文渲染。 */
object PromptRender {
    fun renderTaskContext(ctx: TaskContextRecord?): String {
        if (ctx == null) return ""
        val lines = ArrayList<String>()
        ctx.goal?.takeIf { it.isNotBlank() }?.let { lines += "goal: $it" }
        if (ctx.completedSteps.isNotEmpty()) lines += "completed_steps: ${ctx.completedSteps.joinToString("; ")}"
        ctx.currentStep?.takeIf { it.isNotBlank() }?.let { lines += "current_step: $it" }
        if (ctx.decisions.isNotEmpty()) lines += "decisions: ${ctx.decisions.joinToString("; ")}"
        if (ctx.pendingQuestions.isNotEmpty()) lines += "pending_questions: ${ctx.pendingQuestions.joinToString("; ")}"
        if (ctx.toolStates.isNotEmpty()) lines += "tool_states: ${ctx.toolStates.entries.joinToString("; ") { "${it.key}=${it.value}" }}"
        lines += "status: ${ctx.status}"
        return lines.joinToString("\n")
    }
}

/**
 * 压缩引擎。
 * - 每会话独立互斥，同会话并发压缩串行、重复请求去重（后到的看到已覆盖水位直接 SKIPPED）。
 * - 安全提交：读快照 → 生成 → 校验 JSON 结构 → 校验覆盖范围 → 事务内写新版本并激活 → 返回成功。
 * - 任一步失败：不写库，旧摘要保持有效，可重试。
 * - 压缩只推进摘要覆盖水位，不删除原始消息。
 */
class CompactionEngine(
    private val dao: MemoryDao,
    private val generator: SummaryGenerator,
    private val tokenizer: TokenCounter,
) {
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val maxMessagesPerPass = 4000

    private fun lockFor(sessionId: String): Mutex = locks.computeIfAbsent(sessionId) { Mutex() }

    suspend fun compact(
        session: SessionKey,
        keepRecentMessages: Int,
        modelId: String,
        now: Long = System.currentTimeMillis(),
    ): CompactionResult {
        val sessionId = session.stableId()
        val mutex = lockFor(sessionId)
        return mutex.withLock {
            val active = dao.activeSummary(sessionId)
            val oldCovered = active?.coveredUntilMessageId ?: 0L
            val lastId = dao.lastMessageId(sessionId)
            if (lastId <= oldCovered) {
                return@withLock CompactionResult(
                    CompactionStatus.SKIPPED, session, active?.version, null, oldCovered, 0, 0,
                )
            }
            val pending = dao.messagesUpTo(sessionId, oldCovered, lastId, maxMessagesPerPass)
            val keep = keepRecentMessages.coerceAtLeast(0)
            if (pending.size <= keep) {
                return@withLock CompactionResult(
                    CompactionStatus.SKIPPED, session, active?.version, null, oldCovered, 0, 0,
                )
            }
            val toCompact = pending.dropLast(keep)
            val untilId = toCompact.last().id
            if (untilId <= oldCovered) {
                return@withLock CompactionResult(
                    CompactionStatus.SKIPPED, session, active?.version, null, oldCovered, 0, 0,
                )
            }
            val beforeTokens = (active?.tokenEstimate ?: 0) + pending.sumOf { tokenizer.count(formatMessageForPrompt(it)) }
            val kept = pending.takeLast(keep)
            val task = dao.taskContext(sessionId) ?: TaskContextRecord(sessionId)
            val input = SummaryInput(
                session = session, previousSummary = active?.summary, previousCoveredUntil = oldCovered,
                newMessages = toCompact, keepRecentMessages = kept, taskContext = task, modelId = modelId,
            )
            val raw = try {
                generator.generate(input)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                return@withLock fail(session, active, oldCovered, beforeTokens, "generator error: ${e.javaClass.simpleName}: ${SecretGuard.forLog(e.message ?: "")}")
            }
            if (raw.isNullOrBlank()) return@withLock fail(session, active, oldCovered, beforeTokens, "empty summary output")
            val parsed = StructuredSummaryJson.parseAndValidate(raw)
                ?: return@withLock fail(session, active, oldCovered, beforeTokens, "invalid structured summary JSON")
            if (parsed.isEmpty()) return@withLock fail(session, active, oldCovered, beforeTokens, "summary content is empty")
            // 覆盖范围校验：必须严格向前推进且不超过当前最后一条消息
            val recheckLast = dao.lastMessageId(sessionId)
            if (untilId <= oldCovered || untilId > recheckLast) {
                return@withLock fail(session, active, oldCovered, beforeTokens, "invalid coverage range")
            }
            val rendered = StructuredSummaryJson.render(parsed)
            val tokenEstimate = tokenizer.count(rendered)
            if (tokenEstimate <= 0) return@withLock fail(session, active, oldCovered, beforeTokens, "empty rendered summary")
            val record = SessionSummaryRecord(
                id = 0, sessionId = sessionId, version = 0, coveredFromMessageId = oldCovered + 1,
                coveredUntilMessageId = untilId, summary = parsed, renderedText = rendered,
                tokenEstimate = tokenEstimate, isActive = true, generatorModel = modelId, createdAt = now,
            )
            return@withLock try {
                val saved = dao.insertSummary(record)
                val afterTokens = tokenEstimate + kept.sumOf { tokenizer.count(formatMessageForPrompt(it)) }
                CompactionResult(
                    CompactionStatus.COMPACTED, session, active?.version, saved.version, untilId,
                    beforeTokens, afterTokens, null,
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                fail(session, active, oldCovered, beforeTokens, "storage error: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun fail(session: SessionKey, active: SessionSummaryRecord?, oldCovered: Long, before: Int, reason: String) =
        CompactionResult(CompactionStatus.FAILED, session, active?.version, null, oldCovered, before, before, reason)
}

/**
 * 上下文管理器：计算 Token 预算、判断 60% 阈值、触发压缩，并在预算内重建上下文。
 */
class ContextManager(
    private val dao: MemoryDao,
    private val memoryManager: MemoryManager,
    private val compactionEngine: CompactionEngine? = null,
) {
    suspend fun buildContext(request: ContextRequest): ContextResult {
        val sessionId = request.session.stableId()
        val tokenizer = TokenizerRegistry.get(request.tokenizer)
        val reservedOut = request.maxOutputTokens.coerceIn(0, request.modelContextWindow / 2)
        val systemTokens = tokenizer.count(request.systemPrompt)
        val toolTokens = request.toolDefinitions.sumOf { tokenizer.count(it) }
        val currentTokens = tokenizer.count(request.currentUserMessage)
        val taskCtx = dao.taskContext(sessionId)
        val taskText = PromptRender.renderTaskContext(taskCtx)
        val taskTokens = if (taskText.isEmpty()) 0 else tokenizer.count(taskText)

        val limit = request.longTermMemoryLimit.coerceAtLeast(0)
        val keywordHits = memoryManager.retrieve(
            MemoryQuery(
                session = request.session, text = request.currentUserMessage,
                includeGlobal = request.includeGlobalMemory, limit = limit,
            )
        ).map { it.record }.filter { it.status == MemoryStatus.ACTIVE }
        // 关键词无命中时，退化为按重要性/新鲜度召回仍在作用域内的活跃记忆
        val memories = if (keywordHits.isNotEmpty()) keywordHits.take(limit) else memoryManager.retrieve(
            MemoryQuery(session = request.session, text = "", includeGlobal = request.includeGlobalMemory, limit = limit)
        ).map { it.record }.filter { it.status == MemoryStatus.ACTIVE }.take(limit)
        val memoryText = memoryManager.renderForPrompt(memories)
        val memoryTokens = tokenizer.count(memoryText)

        val budget = TokenBudget(
            contextWindow = request.modelContextWindow, systemPromptTokens = systemTokens,
            toolDefinitionTokens = toolTokens, longTermMemoryTokens = memoryTokens,
            taskContextTokens = taskTokens, currentUserTokens = currentTokens, reservedOutputTokens = reservedOut,
        )
        val usableBudget = (request.modelContextWindow - reservedOut).coerceAtLeast(1)
        val availableHistory = budget.availableHistoryTokens

        var activeSummary = dao.activeSummary(sessionId)
        var recent = loadRecent(sessionId, activeSummary)
        var historyTokens = (activeSummary?.tokenEstimate ?: 0) + recent.sumOf { tokenizer.count(formatMessageForPrompt(it)) }
        var estimatedRequestTokens = systemTokens + toolTokens + memoryTokens + taskTokens + currentTokens + historyTokens
        var usage = estimatedRequestTokens.toDouble() / usableBudget
        var compactionTriggered = false

        if (request.autoCompact && compactionEngine != null &&
            (usage > request.compactThreshold || historyTokens > availableHistory)
        ) {
            compactionTriggered = true
            val result = compactionEngine.compact(
                session = request.session, keepRecentMessages = request.keepRecentMessages, modelId = request.modelId,
            )
            if (result.succeeded) {
                activeSummary = dao.activeSummary(sessionId)
                recent = loadRecent(sessionId, activeSummary)
                historyTokens = (activeSummary?.tokenEstimate ?: 0) + recent.sumOf { tokenizer.count(formatMessageForPrompt(it)) }
                estimatedRequestTokens = systemTokens + toolTokens + memoryTokens + taskTokens + currentTokens + historyTokens
                usage = estimatedRequestTokens.toDouble() / usableBudget
            }
            // 失败：保留旧摘要与旧上下文，仅按预算裁剪近期原文
        }

        val blocks = ArrayList<ContextBlock>()
        if (request.systemPrompt.isNotBlank()) blocks += ContextBlock(ContextBlockType.SYSTEM_PROMPT, request.systemPrompt, systemTokens)
        if (taskText.isNotEmpty()) blocks += ContextBlock(ContextBlockType.TASK_CONTEXT, taskText, taskTokens, listOf("task:${request.session.stableId()}"))
        if (memoryText.isNotEmpty()) blocks += ContextBlock(ContextBlockType.LONG_TERM_MEMORY, memoryText, memoryTokens, memories.map { it.memoryId })
        var remaining = availableHistory.coerceAtLeast(0)
        if (activeSummary != null) {
            blocks += ContextBlock(
                ContextBlockType.SUMMARY, activeSummary.renderedText, activeSummary.tokenEstimate,
                listOf("summary:${request.session.stableId()}:v${activeSummary.version}"),
            )
            remaining -= activeSummary.tokenEstimate
        }
        // 近期原文：从最新往前装，超出预算的旧消息被丢弃（摘要已覆盖的仍保留在摘要中）
        val chosen = ArrayList<MessageRecord>()
        var used = 0
        for (m in recent.asReversed()) {
            val t = tokenizer.count(formatMessageForPrompt(m))
            if (t <= remaining) {
                chosen += m; remaining -= t; used += t
            } else break
        }
        chosen.reverse()
        val recentTokens = used
        if (chosen.isNotEmpty()) {
            blocks += ContextBlock(
                ContextBlockType.RECENT_MESSAGES,
                chosen.joinToString("\n") { formatMessageForPrompt(it) }, recentTokens, chosen.map { it.messageId },
            )
        }
        blocks += ContextBlock(ContextBlockType.CURRENT_USER_MESSAGE, request.currentUserMessage, currentTokens)

        val summaryTokens = activeSummary?.tokenEstimate ?: 0
        val finalTokens = systemTokens + toolTokens + memoryTokens + taskTokens + currentTokens + summaryTokens + recentTokens
        val finalUsage = finalTokens.toDouble() / usableBudget
        val rendered = blocks.joinToString("\n\n") { "[${it.type.name}]\n${it.text}" }

        return ContextResult(
            session = request.session, blocks = blocks, renderedPrompt = rendered,
            estimatedRequestTokens = finalTokens, budget = budget, contextUsage = finalUsage,
            activeSummaryVersion = activeSummary?.version,
            coveredUntilMessageId = activeSummary?.coveredUntilMessageId ?: 0L,
            compactionTriggered = compactionTriggered, injectedMemoryIds = memories.map { it.memoryId },
            tokenizer = tokenizer.name,
        )
    }

    private fun loadRecent(sessionId: String, activeSummary: SessionSummaryRecord?): List<MessageRecord> {
        val after = activeSummary?.coveredUntilMessageId ?: 0L
        return dao.messages(sessionId, after, 4000)
    }
}
