package com.botforge.memory

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.exp
import kotlin.math.ln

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

class SuspendMemoryDao(
    val raw: MemoryDao,
    val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    suspend fun <T> run(block: (MemoryDao) -> T): T = withContext(dispatcher) { block(raw) }
}

class MemoryManager(
    private val dao: MemoryDao,
    private val tokenizer: TokenCounter = TokenizerRegistry.get(),
) {

    fun findConflictTarget(session: SessionKey, candidate: MemoryCandidate): MemoryRecord? {
        val sessionId = session.stableId()
        val title = candidate.title.trim()
        val content = candidate.content.trim()
        if (title.isEmpty() || content.isEmpty()) return null
        val scopeId = if (candidate.scope == MemoryScope.GLOBAL) GLOBAL_SCOPE_ID else sessionId
        val normContent = normalizeMemoryText(content)
        val inScope = dao.memoriesInScope(sessionId, includeGlobal = true)
            .filter { it.scope == candidate.scope && it.scopeId == scopeId }
        val key = normalizeMemoryText(title)
        val live = inScope.filter {
            it.category == candidate.category && normalizeMemoryText(it.title) == key &&
                it.status in LIVE_MEMORY_STATUSES
        }
        return live.firstOrNull { normalizeMemoryText(it.content) != normContent }
    }

    fun ingest(
        session: SessionKey,
        candidate: MemoryCandidate,
        decision: ConflictDecision?,
        allowGlobalWrite: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): MemoryRecord? {
        val sessionId = session.stableId()

        if (candidate.scope == MemoryScope.GLOBAL && !allowGlobalWrite) return null

        val title = candidate.title.trim()
        val content = candidate.content.trim()
        if (title.isEmpty() || content.isEmpty()) return null
        if (SecretGuard.containsSecret(title) || SecretGuard.containsSecret(content)) return null

        val importance = candidate.importance.coerceIn(0.0, 1.0)
        val baseConfidence = candidate.sourceType.baseConfidence
        val confidence = (candidate.confidence ?: baseConfidence).coerceIn(0.0, 1.0)
        val scopeId = if (candidate.scope == MemoryScope.GLOBAL) GLOBAL_SCOPE_ID else sessionId
        val sourceIds = candidate.sourceMessageIds.distinct()
        val dedupKey = dedupKeyOf(candidate.scope, scopeId, candidate.category, title, content)

        val existingExact = dao.findMemoryByDedupKey(dedupKey)
        if (existingExact != null) {
            return dao.mergeMemorySources(existingExact.memoryId, sourceIds, confidence, importance, now) ?: existingExact
        }

        val inScope = dao.memoriesInScope(sessionId, includeGlobal = true)
            .filter { it.scope == candidate.scope && it.scopeId == scopeId }
        val key = normalizeMemoryText(title)
        val live = inScope.filter {
            it.category == candidate.category && normalizeMemoryText(it.title) == key &&
                it.status in LIVE_MEMORY_STATUSES
        }
        val existing = live.firstOrNull()

        if (existing == null) {
            val status = if (candidate.sourceType == SourceType.MODEL_INFERRED &&
                confidence < MODEL_INFERRED_CONFIRM_THRESHOLD && !candidate.explicitCorrection
            ) MemoryStatus.PENDING_CONFIRM else MemoryStatus.ACTIVE
            return dao.insertMemory(
                MemoryRecord(
                    memoryId = newMemoryId(), scope = candidate.scope, scopeId = scopeId,
                    category = candidate.category, title = title, content = content, importance = importance,
                    confidence = confidence, sourceType = candidate.sourceType, sourceMessageIds = sourceIds,
                    status = status, version = 1, supersedesId = null, conflictGroup = null,
                    sessionId = sessionId, dedupKey = dedupKey, createdAt = now, updatedAt = now,
                )
            )
        }

        val effectiveDecision = when {
            candidate.explicitCorrection -> ConflictDecision.SUPERSEDE
            decision != null -> decision
            else -> ConflictDecision.AMBIGUOUS
        }

        return when (effectiveDecision) {
            ConflictDecision.SUPERSEDE -> {
                dao.updateMemory(existing.copy(status = MemoryStatus.SUPERSEDED, version = existing.version + 1, updatedAt = now))
                dao.insertMemory(
                    MemoryRecord(
                        memoryId = newMemoryId(), scope = candidate.scope, scopeId = scopeId,
                        category = candidate.category, title = title, content = content, importance = importance,
                        confidence = confidence, sourceType = candidate.sourceType, sourceMessageIds = sourceIds,
                        status = MemoryStatus.ACTIVE, version = 1, supersedesId = existing.memoryId, conflictGroup = null,
                        sessionId = sessionId, dedupKey = dedupKey, createdAt = now, updatedAt = now,
                    )
                )
            }
            ConflictDecision.NO_CONFLICT -> dao.insertMemory(
                MemoryRecord(
                    memoryId = newMemoryId(), scope = candidate.scope, scopeId = scopeId,
                    category = candidate.category, title = title, content = content, importance = importance,
                    confidence = confidence, sourceType = candidate.sourceType, sourceMessageIds = sourceIds,
                    status = MemoryStatus.ACTIVE, version = 1, supersedesId = null, conflictGroup = null,
                    sessionId = sessionId, dedupKey = dedupKey, createdAt = now, updatedAt = now,
                )
            )
            ConflictDecision.CONFIRM, ConflictDecision.AMBIGUOUS -> {
                val group = existing.conflictGroup ?: "conflict:${existing.memoryId}"
                if (existing.conflictGroup == null) {
                    dao.updateMemory(existing.copy(conflictGroup = group, updatedAt = now))
                }
                dao.insertMemory(
                    MemoryRecord(
                        memoryId = newMemoryId(), scope = candidate.scope, scopeId = scopeId,
                        category = candidate.category, title = title, content = content, importance = importance,
                        confidence = confidence, sourceType = candidate.sourceType, sourceMessageIds = sourceIds,
                        status = MemoryStatus.PENDING_CONFIRM, version = 1, supersedesId = null,
                        conflictGroup = group, sessionId = sessionId, dedupKey = dedupKey, createdAt = now, updatedAt = now,
                    )
                )
            }
        }
    }

    fun newMemoryId(): String = java.util.UUID.randomUUID().toString()

    fun update(record: MemoryRecord, now: Long = System.currentTimeMillis()): MemoryRecord {
        val existing = dao.getMemory(record.memoryId) ?: throw IllegalArgumentException("memory not found: ${record.memoryId}")
        require(!SecretGuard.containsSecret(record.title) && !SecretGuard.containsSecret(record.content)) {
            "refusing to store secret material in memory"
        }
        val title = record.title.trim()
        val content = record.content.trim()
        val updated = existing.copy(
            category = record.category, title = title, content = content,
            importance = record.importance.coerceIn(0.0, 1.0), confidence = record.confidence.coerceIn(0.0, 1.0),
            sourceType = record.sourceType, sourceMessageIds = record.sourceMessageIds.distinct(),
            status = record.status, version = existing.version + 1,
            dedupKey = dedupKeyOf(existing.scope, existing.scopeId, record.category, title, content),
            updatedAt = now,
        )
        val ok = dao.updateMemory(updated)
        if (!ok) {
            val canonical = dao.findMemoryByDedupKey(updated.dedupKey)
            if (canonical != null && canonical.memoryId != existing.memoryId) {
                return dao.mergeMemorySources(canonical.memoryId, updated.sourceMessageIds, updated.confidence, updated.importance, now) ?: canonical
            }
            throw IllegalStateException("failed to update memory ${record.memoryId}")
        }
        return updated
    }

    fun delete(memoryId: String, now: Long = System.currentTimeMillis()): Boolean {
        val existing = dao.getMemory(memoryId) ?: return false
        if (existing.status == MemoryStatus.DELETED) return true
        val deleted = existing.copy(status = MemoryStatus.DELETED, version = existing.version + 1, updatedAt = now)
        return dao.updateMemory(deleted)
    }

    fun get(memoryId: String): MemoryRecord? = dao.getMemory(memoryId)

    fun list(session: SessionKey, includeGlobal: Boolean = false): List<MemoryRecord> =
        dao.memoriesInScope(session.stableId(), includeGlobal)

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

    companion object {
        val LIVE_MEMORY_STATUSES = setOf(MemoryStatus.ACTIVE, MemoryStatus.PENDING_CONFIRM, MemoryStatus.CONFLICT)
    }
}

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

object SummaryTrimmer {
    fun trim(summary: StructuredSummary, maxTokens: Int, tokenizer: TokenCounter): StructuredSummary {
        val budget = maxTokens.coerceAtLeast(1)
        fun tokens(s: StructuredSummary): Int = tokenizer.count(StructuredSummaryJson.render(s))
        var cur = summary
        if (tokens(cur) <= budget) return cur

        val shrinkSteps: List<(StructuredSummary) -> StructuredSummary> = listOf(
            { s -> s.copy(unresolvedConflicts = s.unresolvedConflicts.dropLast(1)) },
            { s -> s.copy(importantEntities = s.importantEntities.dropLast(1)) },
            { s -> s.copy(importantEvents = s.importantEvents.dropLast(1)) },
            { s -> s.copy(userPreferences = s.userPreferences.dropLast(1)) },
            { s -> s.copy(pendingQuestions = s.pendingQuestions.dropLast(1)) },
            { s -> s.copy(activeTasks = s.activeTasks.dropLast(1)) },
            { s -> s.copy(decisions = s.decisions.dropLast(1)) },
            { s -> s.copy(userFacts = s.userFacts.dropLast(1)) },
            { s -> s.copy(recentContext = shrinkText(s.recentContext, 0.5)) },
            { s -> s.copy(conversationSummary = shrinkText(s.conversationSummary, 0.5)) },
        )
        var guard = 0
        while (tokens(cur) > budget && guard < 4000) {
            guard++
            var changed = false
            for (step in shrinkSteps) {
                if (tokens(cur) <= budget) break
                val next = step(cur)
                if (next != cur) { cur = next; changed = true }
            }
            if (!changed) break
        }
        if (tokens(cur) > budget) {
            cur = cur.copy(
                userFacts = emptyList(), userPreferences = emptyList(), importantEvents = emptyList(),
                decisions = emptyList(), activeTasks = emptyList(), pendingQuestions = emptyList(),
                importantEntities = emptyList(), recentContext = "", unresolvedConflicts = emptyList(),
            )
            var text = cur.conversationSummary
            while (tokens(cur) > budget && text.isNotEmpty()) {
                text = text.dropLast(1)
                cur = cur.copy(conversationSummary = text)
            }
        }
        return cur
    }

    private fun shrinkText(text: String, factor: Double): String {
        if (text.isEmpty()) return text
        val newLen = (text.length * factor).toInt()
        return text.substring(0, newLen.coerceAtLeast(0))
    }
}

data class CompactionParams(
    val keepRecentMessagesCap: Int,
    val targetHistoryTokens: Int,
    val modelId: String,
    val now: Long = System.currentTimeMillis(),
)

class CompactionEngine(
    private val dao: SuspendMemoryDao,
    private val generator: SummaryGenerator,
    private val tokenizer: TokenCounter,
) {
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val maxMessagesPerPass = 4000
    private val maxAttempts = 3

    private companion object {
        const val SUMMARY_RESERVE_FRACTION = 0.40
    }

    private fun lockFor(sessionId: String): Mutex = locks.computeIfAbsent(sessionId) { Mutex() }

    suspend fun compact(session: SessionKey, params: CompactionParams): CompactionResult {
        val sessionId = session.stableId()
        return lockFor(sessionId).withLock { compactLocked(session, sessionId, params) }
    }

    private suspend fun compactLocked(session: SessionKey, sessionId: String, params: CompactionParams): CompactionResult {
        val now = params.now
        var active = dao.run { it.activeSummary(sessionId) }
        val initialCovered = active?.coveredUntilMessageId ?: 0L
        val lastId = dao.run { it.lastMessageId(sessionId) }
        if (lastId <= initialCovered) {
            return CompactionResult(CompactionStatus.SKIPPED, session, active?.version, null, initialCovered, 0, 0)
        }
        var lastResult: CompactionResult? = null
        var attempt = 0
        while (attempt < maxAttempts) {
            attempt++
            val covered = active?.coveredUntilMessageId ?: 0L
            val pending = dao.run { it.messagesUpTo(sessionId, covered, lastId, maxMessagesPerPass) }
            if (pending.isEmpty()) break
            val beforeTokens = (active?.tokenEstimate ?: 0) + pending.sumOf { tokenizer.count(formatMessageForPrompt(it)) }
            val keepCap = params.keepRecentMessagesCap.coerceAtLeast(0)
            val summaryReserve = (params.targetHistoryTokens * SUMMARY_RESERVE_FRACTION).toInt().coerceAtLeast(1)
            val keepBudget = (params.targetHistoryTokens - summaryReserve).coerceAtLeast(0)
            val kept = ArrayList<MessageRecord>()
            var keptTokens = 0
            for (m in pending.asReversed()) {
                if (kept.size >= keepCap) break
                val t = tokenizer.count(formatMessageForPrompt(m))
                if (keptTokens + t > keepBudget) break
                kept.add(0, m)
                keptTokens += t
            }
            if (kept.size >= pending.size) {
                if (attempt == 1) {
                    return CompactionResult(CompactionStatus.SKIPPED, session, active?.version, null, covered, beforeTokens, beforeTokens)
                }
                break
            }
            val compactCount = pending.size - kept.size
            val toCompact = pending.subList(0, compactCount)
            val untilId = toCompact.last().id
            if (untilId <= covered) {
                return CompactionResult(CompactionStatus.SKIPPED, session, active?.version, null, covered, beforeTokens, beforeTokens)
            }
            val task = dao.run { it.taskContext(sessionId) } ?: TaskContextRecord(sessionId)
            val input = SummaryInput(
                session = session, previousSummary = active?.summary, previousCoveredUntil = covered,
                newMessages = toCompact, keepRecentMessages = kept, taskContext = task, modelId = params.modelId,
            )
            val raw = try {
                generator.generate(input)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                return fail(session, active, covered, beforeTokens, "generator error: ${e.javaClass.simpleName}: ${SecretGuard.forLog(e.message ?: "")}")
            }
            if (raw.isNullOrBlank()) return fail(session, active, covered, beforeTokens, "empty summary output")
            val parsed = StructuredSummaryJson.parseAndValidate(raw)
                ?: return fail(session, active, covered, beforeTokens, "invalid structured summary JSON")
            if (parsed.isEmpty()) return fail(session, active, covered, beforeTokens, "summary content is empty")

            val allowedSummaryTokens = params.targetHistoryTokens - keptTokens
            val finalSummary = if (allowedSummaryTokens > 0) {
                SummaryTrimmer.trim(parsed, allowedSummaryTokens, tokenizer)
            } else parsed
            val rendered = StructuredSummaryJson.render(finalSummary)
            val tokenEstimate = tokenizer.count(rendered)
            if (tokenEstimate <= 0 || rendered.isBlank()) {
                return fail(session, active, covered, beforeTokens, "empty rendered summary")
            }
            val saved = try {
                dao.run { tx ->
                    val recheckLast = tx.lastMessageId(sessionId)
                    if (untilId <= covered || untilId > recheckLast) {
                        throw IllegalStateException("invalid coverage range")
                    }
                    tx.insertSummary(
                        SessionSummaryRecord(
                            id = 0, sessionId = sessionId, version = 0, coveredFromMessageId = covered + 1,
                            coveredUntilMessageId = untilId, summary = finalSummary, renderedText = rendered,
                            tokenEstimate = tokenEstimate, isActive = true, generatorModel = params.modelId, createdAt = now,
                        )
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                return fail(session, active, covered, beforeTokens, "storage error: ${e.javaClass.simpleName}")
            }
            val afterTokens = tokenEstimate + keptTokens
            lastResult = CompactionResult(
                CompactionStatus.COMPACTED, session, active?.version, saved.version, untilId,
                beforeTokens, afterTokens, null,
            )
            active = saved
            if (afterTokens <= params.targetHistoryTokens || params.targetHistoryTokens <= 0) {
                return lastResult
            }
        }
        return lastResult ?: CompactionResult(
            CompactionStatus.SKIPPED, session, active?.version, null, active?.coveredUntilMessageId ?: initialCovered, 0, 0,
        )
    }

    private fun fail(session: SessionKey, active: SessionSummaryRecord?, covered: Long, before: Int, reason: String) =
        CompactionResult(CompactionStatus.FAILED, session, active?.version, null, covered, before, before, reason)
}

class ContextManager(
    private val dao: SuspendMemoryDao,
    private val memoryManager: MemoryManager,
    private val compactionEngine: CompactionEngine? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    suspend fun buildContext(request: ContextRequest): ContextResult {
        val sessionId = request.session.stableId()
        val tokenizer = TokenizerRegistry.counterFor(request.modelId, request.tokenizer)
        val reservedOut = request.maxOutputTokens.coerceIn(0, request.modelContextWindow / 2)
        val systemTokens = tokenizer.count(request.systemPrompt)
        val toolTokens = request.toolDefinitions.sumOf { tokenizer.count(it) }
        val currentTokens = tokenizer.count(request.currentUserMessage)
        val taskCtx = dao.run { it.taskContext(sessionId) }
        val taskText = PromptRender.renderTaskContext(taskCtx)
        val taskTokens = if (taskText.isEmpty()) 0 else tokenizer.count(taskText)

        val limit = request.longTermMemoryLimit.coerceAtLeast(0)
        val keywordHits = dao.run { memoryManager.retrieve(
            MemoryQuery(
                session = request.session, text = request.currentUserMessage,
                includeGlobal = request.includeGlobalMemory, limit = limit,
            )
        ) }.map { it.record }.filter { it.status == MemoryStatus.ACTIVE }
        val memories = if (keywordHits.isNotEmpty()) keywordHits.take(limit) else dao.run { memoryManager.retrieve(
            MemoryQuery(session = request.session, text = "", includeGlobal = request.includeGlobalMemory, limit = limit)
        ) }.map { it.record }.filter { it.status == MemoryStatus.ACTIVE }.take(limit)
        val memoryText = memoryManager.renderForPrompt(memories)
        val memoryTokens = tokenizer.count(memoryText)

        val budget = TokenBudget(
            contextWindow = request.modelContextWindow, systemPromptTokens = systemTokens,
            toolDefinitionTokens = toolTokens, longTermMemoryTokens = memoryTokens,
            taskContextTokens = taskTokens, currentUserTokens = currentTokens, reservedOutputTokens = reservedOut,
        )
        val availableHistory = budget.availableHistoryTokens
        val usableBudget = availableHistory.coerceAtLeast(1)

        val excludeIds = request.excludeMessageIds.toMutableSet()
        if (request.currentUserMessageId != null) excludeIds += request.currentUserMessageId
        if (request.persistCurrentUserMessage) {
            val mid = request.currentUserMessageId ?: stableCurrentMessageId(sessionId, request.currentUserMessage)
            val now = clock()
            dao.run { d ->
                d.ensureSession(request.session, now)
                d.insertMessage(
                    sessionId,
                    MemoryMessage(
                        role = MessageRole.USER, content = request.currentUserMessage, messageId = mid,
                        agentId = request.agentId, createdAt = now,
                    ),
                )
            }
            excludeIds += mid
        }

        var activeSummary = dao.run { it.activeSummary(sessionId) }
        var recent = loadRecent(sessionId, activeSummary, excludeIds, request)
        var historyTokens = (activeSummary?.tokenEstimate ?: 0) + recent.sumOf { tokenizer.count(formatMessageForPrompt(it)) }
        var usage = historyTokens.toDouble() / usableBudget
        var compactionTriggered = false

        if (request.autoCompact && compactionEngine != null &&
            (usage > request.compactThreshold || historyTokens > availableHistory)
        ) {
            compactionTriggered = true
            val targetHistory = (availableHistory * request.targetUsageAfterCompact).toInt()
            val result = compactionEngine.compact(
                session = request.session,
                params = CompactionParams(
                    keepRecentMessagesCap = request.keepRecentMessages,
                    targetHistoryTokens = targetHistory,
                    modelId = request.modelId,
                    now = clock(),
                ),
            )
            if (result.succeeded) {
                activeSummary = dao.run { it.activeSummary(sessionId) }
                recent = loadRecent(sessionId, activeSummary, excludeIds, request)
                historyTokens = (activeSummary?.tokenEstimate ?: 0) + recent.sumOf { tokenizer.count(formatMessageForPrompt(it)) }
                usage = historyTokens.toDouble() / usableBudget
            }
        }

        val blocks = ArrayList<ContextBlock>()
        if (request.systemPrompt.isNotBlank()) blocks += ContextBlock(ContextBlockType.SYSTEM_PROMPT, request.systemPrompt, systemTokens)
        if (taskText.isNotEmpty()) blocks += ContextBlock(ContextBlockType.TASK_CONTEXT, taskText, taskTokens, listOf("task:$sessionId"))
        if (memoryText.isNotEmpty()) blocks += ContextBlock(ContextBlockType.LONG_TERM_MEMORY, memoryText, memoryTokens, memories.map { it.memoryId })
        var remaining = availableHistory.coerceAtLeast(0)
        if (activeSummary != null) {
            blocks += ContextBlock(
                ContextBlockType.SUMMARY, activeSummary.renderedText, activeSummary.tokenEstimate,
                listOf("summary:$sessionId:v${activeSummary.version}"),
            )
            remaining -= activeSummary.tokenEstimate
        }

        val chosen = ArrayList<MessageRecord>()
        var used = 0
        for (m in recent.asReversed()) {
            val t = tokenizer.count(formatMessageForPrompt(m))
            if (t <= remaining) {
                chosen += m
                remaining -= t
                used += t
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
        val recentIds = chosen.map { it.messageId }.toSet()
        val currentIdInRecent = request.currentUserMessageId != null && request.currentUserMessageId in recentIds
        val currentBlocks = blocks.count { it.type == ContextBlockType.CURRENT_USER_MESSAGE }

        return ContextResult(
            session = request.session, blocks = blocks, renderedPrompt = rendered,
            estimatedRequestTokens = finalTokens, budget = budget, contextUsage = finalUsage,
            activeSummaryVersion = activeSummary?.version,
            coveredUntilMessageId = activeSummary?.coveredUntilMessageId ?: 0L,
            compactionTriggered = compactionTriggered, injectedMemoryIds = memories.map { it.memoryId },
            tokenizer = tokenizer.name, currentUserMessageInjectedOnce = currentBlocks == 1 && !currentIdInRecent,
        )
    }

    private fun stableCurrentMessageId(sessionId: String, content: String): String =
        "cur:" + sha256Hex("$sessionId|$content").take(32)

    private suspend fun loadRecent(
        sessionId: String,
        activeSummary: SessionSummaryRecord?,
        excludeIds: Set<String>,
        request: ContextRequest,
    ): List<MessageRecord> {
        val after = activeSummary?.coveredUntilMessageId ?: 0L
        var list = dao.run { it.messages(sessionId, after, 4000) }.filter { it.messageId !in excludeIds }
        if (request.currentUserMessageId == null && !request.persistCurrentUserMessage) {
            val trailing = list.lastOrNull()
            if (trailing != null && trailing.role == MessageRole.USER && trailing.type == MessageType.TEXT &&
                trailing.content == request.currentUserMessage
            ) {
                list = list.dropLast(1)
            }
        }
        return list
    }
}
