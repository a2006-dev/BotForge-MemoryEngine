package com.botforge.memory

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.UUID

class PromptSummaryGenerator(
    private val invoker: ModelInvoker,
    private val timeoutMs: Long = 15_000,
) : SummaryGenerator {
    override suspend fun generate(input: SummaryInput): String? {
        val sys = """你是会话上下文压缩器。只输出一个 JSON 对象，不要输出任何其他文字。必须包含以下键：
conversation_summary(string), user_facts(string[]), user_preferences(string[]), important_events(string[]),
decisions(string[]), active_tasks(string[]), pending_questions(string[]), important_entities(string[]),
recent_context(string), unresolved_conflicts(string[])。
规则：在旧摘要基础上增量合并新消息，不要遗漏旧摘要中的事实；不得编造；不要输出密钥/密码/令牌等敏感信息。""".trimIndent()
        val user = buildString {
            appendLine("## 旧摘要")
            appendLine(input.previousSummary?.let { Json.stringify(StructuredSummaryJson.toMap(it)) } ?: "(无)")
            appendLine("## 任务状态")
            appendLine(PromptRender.renderTaskContext(input.taskContext).ifEmpty { "(无)" })
            appendLine("## 待压缩消息（已覆盖到消息 id ${input.previousCoveredUntil}）")
            input.newMessages.forEach { appendLine(formatMessageForPrompt(it)) }
            if (input.keepRecentMessages.isNotEmpty()) {
                appendLine("## 保留在摘要之外、不得遗漏其要点但无需逐条记录的最近原文")
                input.keepRecentMessages.forEach { appendLine(formatMessageForPrompt(it)) }
            }
        }
        val response = withTimeout(timeoutMs) {
            invoker.invoke(ModelRequest(modelId = input.modelId, systemPrompt = sys, userPrompt = user, timeoutMs = timeoutMs))
        }
        return response.text
    }
}

class PromptMemoryExtractor(
    private val invoker: ModelInvoker,
    private val timeoutMs: Long = 15_000,
) : MemoryExtractor {
    override suspend fun extract(input: ExtractionInput): List<MemoryCandidate> {
        val sys = """你是长期记忆提取器。只输出一个 JSON 数组，不要输出任何其他文字。
每个元素形如 {"category":"PROFILE|FACT|EPISODIC|PREFERENCE|RELATIONSHIP|PROJECT|PROCEDURAL",
"title":"短标题","content":"内容","importance":0..1, "sourceType":"EXPLICIT_USER|TOOL_VERIFIED|ASSISTANT_DERIVED|MODEL_INFERRED",
"sourceMessageIds":["消息messageId"],"scope":"SESSION|GLOBAL"}。
规则：只提取值得长期记住的信息；不要输出密钥/密码/令牌/手机号等敏感信息；依据不足的推断 sourceType 用 MODEL_INFERRED。""".trimIndent()
        val user = buildString {
            appendLine("## 已有记忆（供去重参考）")
            input.existingMemories.forEach { appendLine("- [${it.category}] ${it.title}: ${it.content}") }
            appendLine("## 待提取消息")
            input.messages.forEach { appendLine(formatMessageForPrompt(it)) }
        }
        val response = withTimeout(timeoutMs) {
            invoker.invoke(ModelRequest(modelId = input.modelId, systemPrompt = sys, userPrompt = user, timeoutMs = timeoutMs))
        }
        return parseCandidates(response.text, input)
    }

    private fun parseCandidates(text: String, input: ExtractionInput): List<MemoryCandidate> {
        val jsonText = JsonArrayExtractor.extractArray(text)
            ?: throw ExtractionOutputException("model output has no JSON array")
        val parsed = try { Json.parse(jsonText) } catch (_: Exception) { throw ExtractionOutputException("model output is not valid JSON") }
        val arr = parsed as? List<*> ?: throw ExtractionOutputException("model output JSON is not an array")
        val knownMessageIds = input.messages.map { it.messageId }.toSet()
        if (arr.isEmpty()) return emptyList()
        val out = ArrayList<MemoryCandidate>()
        var invalidItems = 0
        for (item in arr) {
            val map = item as? Map<*, *>
            if (map == null) { invalidItems++; continue }
            val category = (map["category"] as? String)?.let { runCatching { MemoryCategory.valueOf(it) }.getOrNull() }
            if (category == null) { invalidItems++; continue }
            val title = (map["title"] as? String)?.trim().orEmpty()
            val content = (map["content"] as? String)?.trim().orEmpty()
            if (title.isEmpty() || content.isEmpty()) { invalidItems++; continue }
            val sourceType = (map["sourceType"] as? String)?.let { runCatching { SourceType.valueOf(it) }.getOrNull() } ?: SourceType.MODEL_INFERRED
            val scope = (map["scope"] as? String)?.let { runCatching { MemoryScope.valueOf(it) }.getOrNull() } ?: MemoryScope.SESSION
            val listed = (map["sourceMessageIds"] as? List<*>)?.filterIsInstance<String>()?.filter { it in knownMessageIds } ?: emptyList()
            val sourceIds = listed.ifEmpty { input.messages.map { it.messageId }.takeLast(1) }
            val importance = (map["importance"] as? Number)?.toDouble()?.coerceIn(0.0, 1.0) ?: 0.5
            if (SecretGuard.containsSecret(title) || SecretGuard.containsSecret(content)) continue
            out += MemoryCandidate(category, title, content, importance, sourceType, sourceIds, scope)
        }
        if (out.isEmpty() && invalidItems > 0) {
            throw ExtractionOutputException("all $invalidItems candidate(s) are invalid")
        }
        return out
    }
}

object JsonArrayExtractor {
    fun extractArray(raw: String): String? {
        val start = raw.indexOf('[')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until raw.length) {
            val c = raw[i]
            if (inString) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') inString = false
                continue
            }
            when (c) {
                '"' -> inString = true
                '[' -> depth++
                ']' -> { depth--; if (depth == 0) return raw.substring(start, i + 1) }
            }
        }
        return null
    }
}

class MemoryOrchestrator(
    dao: MemoryDao,
    private val config: EngineConfig = EngineConfig(),
    private val summaryGenerator: SummaryGenerator? = null,
    private val memoryExtractor: MemoryExtractor? = null,
    private val conflictResolver: MemoryConflictResolver? = null,
    private val allowGlobalMemoryWrite: Boolean = false,
    private val clock: () -> Long = { System.currentTimeMillis() },
    ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Default,
) : MemoryEngine {
    private val rawDao: MemoryDao = dao
    private val sdao = SuspendMemoryDao(dao, ioDispatcher)
    private val ioDispatcherRef = ioDispatcher
    private val tokenizer: TokenCounter = TokenizerRegistry.counterFor(config.modelId, config.tokenizer)
    private val memoryManager = MemoryManager(dao, tokenizer)
    private val compactionEngine = if (summaryGenerator != null) CompactionEngine(sdao, summaryGenerator, tokenizer) else null
    private val contextManager = ContextManager(sdao, memoryManager, compactionEngine, clock)

    override suspend fun appendMessage(session: SessionKey, message: MemoryMessage): MessageRecord {
        val now = clock()
        return sdao.run { d -> d.ensureSession(session, now); d.insertMessage(session.stableId(), message) }
    }

    override suspend fun buildContext(request: ContextRequest): ContextResult = contextManager.buildContext(request)

    override suspend fun retrieve(query: MemoryQuery): List<ScoredMemory> = sdao.run { memoryManager.retrieve(query) }

    override suspend fun extractMemories(session: SessionKey, modelId: String): List<MemoryRecord> =
        extractMemoriesDetailed(session, modelId).records

    suspend fun extractMemoriesDetailed(session: SessionKey, modelId: String): ExtractionReport {
        var report = extractOnce(session, modelId)
        var attempts = 1
        while (report.status == ExtractionStatus.PARTIAL_FAILURE &&
            report.error?.contains("watermark conflict") == true && attempts < 3
        ) {
            attempts++
            report = extractOnce(session, modelId)
        }
        return report
    }

    private suspend fun extractOnce(session: SessionKey, modelId: String): ExtractionReport {
        val sessionId = session.stableId()
        val extractor = memoryExtractor
        val watermark = sdao.run { it.extractionWatermark(sessionId) }
        if (extractor == null) return ExtractionReport(ExtractionStatus.EMPTY, emptyList(), 0, watermark)
        val messages = sdao.run { it.messages(sessionId, watermark, 200) }
        if (messages.isEmpty()) return ExtractionReport(ExtractionStatus.EMPTY, emptyList(), 0, watermark)
        val existing = sdao.run { it.memoriesInScope(sessionId, includeGlobal = false) }
        val candidates = try {
            extractor.extract(ExtractionInput(session, messages, existing, modelId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return ExtractionReport(
                ExtractionStatus.RETRYABLE_FAILURE, emptyList(), 0, watermark,
                "extractor error: ${e.javaClass.simpleName}",
            )
        }
        val lastId = messages.last().id
        val decisions = HashMap<Int, ConflictDecision>()
        for ((idx, c) in candidates.withIndex()) {
            if (c.explicitCorrection) continue
            val resolver = conflictResolver ?: continue
            val target = sdao.run { memoryManager.findConflictTarget(session, c) } ?: continue
            val decision = try {
                resolver.resolve(target, c)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                ConflictDecision.AMBIGUOUS
            }
            decisions[idx] = decision
        }
        val now = clock()
        var failed = 0
        val written = ArrayList<MemoryRecord>()
        try {
            withContext(ioDispatcherRef) {
                rawDao.transaction { txDao ->
                    val tx = txDao
                    val txManager = MemoryManager(tx, tokenizer)
                    for ((idx, c) in candidates.withIndex()) {
                        try {
                            val rec = txManager.ingest(
                                session, c, decisions[idx], allowGlobalMemoryWrite, now,
                            )
                            if (rec != null) written += rec
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            failed++
                        }
                    }
                    if (failed > 0) throw ExtractionTransactionAbort("$failed candidate(s) failed")
                    if (!tx.compareAndSetExtractionWatermark(sessionId, watermark, lastId)) {
                        throw ExtractionTransactionAbort("watermark conflict")
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ExtractionTransactionAbort) {
            return ExtractionReport(
                ExtractionStatus.PARTIAL_FAILURE, emptyList(), failed.coerceAtLeast(1), watermark,
                e.message + "; rolled back",
            )
        } catch (e: Throwable) {
            return ExtractionReport(
                ExtractionStatus.RETRYABLE_FAILURE, emptyList(), failed, watermark,
                "storage error: ${e.javaClass.simpleName}",
            )
        }
        return ExtractionReport(
            if (written.isEmpty()) ExtractionStatus.EMPTY else ExtractionStatus.EXTRACTED,
            written, 0, lastId,
        )
    }

    override suspend fun compactContext(session: SessionKey): CompactionResult {
        val engine = compactionEngine ?: return CompactionResult(
            CompactionStatus.FAILED, session, null, null, 0, 0, 0, "no SummaryGenerator configured",
        )
        val targetTokens = (config.modelContextWindow * config.targetUsageAfterCompact).toInt().coerceAtLeast(0)
        return engine.compact(
            session,
            CompactionParams(
                keepRecentMessagesCap = config.keepRecentMessages,
                targetHistoryTokens = targetTokens,
                modelId = config.modelId,
                now = clock(),
                tokenizer = TokenizerRegistry.counterFor(config.modelId, config.tokenizer),
            ),
        )
    }

    override suspend fun updateMemory(record: MemoryRecord): MemoryRecord =
        sdao.run { memoryManager.update(record, clock()) }

    override suspend fun deleteMemory(memoryId: String): Boolean =
        sdao.run { memoryManager.delete(memoryId, clock()) }

    override suspend fun updateTaskContext(session: SessionKey, context: TaskContextRecord): TaskContextRecord {
        val normalized = context.copy(sessionId = session.stableId(), updatedAt = clock())
        return sdao.run { it.upsertTaskContext(normalized) }
    }

    override suspend fun getTaskContext(session: SessionKey): TaskContextRecord? =
        sdao.run { it.taskContext(session.stableId()) }

    override suspend fun getMessages(session: SessionKey, afterId: Long, limit: Int): List<MessageRecord> =
        sdao.run { it.messages(session.stableId(), afterId, limit) }

    override suspend fun getMemories(session: SessionKey, includeGlobal: Boolean): List<MemoryRecord> =
        sdao.run { memoryManager.list(session, includeGlobal) }

    override suspend fun getSummaryHistory(session: SessionKey): List<SessionSummaryRecord> =
        sdao.run { it.summaryHistory(session.stableId()) }

    suspend fun extractionWatermark(session: SessionKey): Long =
        sdao.run { it.extractionWatermark(session.stableId()) }

    override suspend fun close() = sdao.run { it.close() }
}

class ExtractionTransactionAbort(message: String) : RuntimeException(message)

class PromptConflictResolver(
    private val invoker: ModelInvoker,
    private val timeoutMs: Long = 10_000,
) : MemoryConflictResolver {
    override suspend fun resolve(existing: MemoryRecord, candidate: MemoryCandidate): ConflictDecision {
        val sys = """你是记忆冲突判定器。只输出一个单词：NO_CONFLICT、CONFIRM、SUPERSEDE 或 AMBIGUOUS。
SUPERSEDE 仅在旧记忆显然过时且新信息更可靠时使用；不确定时用 AMBIGUOUS。""".trimIndent()
        val user = "旧：${existing.title}=${existing.content}（来源 ${existing.sourceType}，可信度 ${existing.confidence}）\n" +
            "新：${candidate.title}=${candidate.content}（来源 ${candidate.sourceType}）"
        val resp = withTimeout(timeoutMs) { invoker.invoke(ModelRequest("conflict-resolver", sys, user, timeoutMs)) }
        val word = Regex("\\b(NO_CONFLICT|CONFIRM|SUPERSEDE|AMBIGUOUS)\\b").find(resp.text)?.groupValues?.get(1)
        return word?.let { runCatching { ConflictDecision.valueOf(it) }.getOrNull() } ?: ConflictDecision.AMBIGUOUS
    }
}

class RuleBasedMemoryExtractor : MemoryExtractor {
    private val explicit = listOf("记住", "我叫", "我是", "我喜欢", "我不喜欢", "我的偏好", "以后都", "我住在", "我的", "remember")
    override suspend fun extract(input: ExtractionInput): List<MemoryCandidate> {
        val out = ArrayList<MemoryCandidate>()
        for (m in input.messages) {
            if (m.role != MessageRole.USER) continue
            if (m.type != MessageType.TEXT) continue
            if (SecretGuard.containsSecret(m.content)) continue
            if (explicit.none { m.content.contains(it, ignoreCase = true) }) continue
            val title = m.content.take(24).replace("\n", " ")
            out += MemoryCandidate(
                category = if (m.content.contains("喜欢") || m.content.contains("偏好")) MemoryCategory.PREFERENCE else MemoryCategory.FACT,
                title = title, content = m.content.take(300), importance = 0.7,
                sourceType = SourceType.EXPLICIT_USER, sourceMessageIds = listOf(m.messageId),
            )
        }
        return out
    }
}

object MemoryEngines {
    fun create(
        dao: MemoryDao,
        config: EngineConfig = EngineConfig(),
        invoker: ModelInvoker? = null,
        summaryGenerator: SummaryGenerator? = invoker?.let { PromptSummaryGenerator(it) },
        memoryExtractor: MemoryExtractor? = invoker?.let { PromptMemoryExtractor(it) } ?: RuleBasedMemoryExtractor(),
        conflictResolver: MemoryConflictResolver? = invoker?.let { PromptConflictResolver(it) },
        allowGlobalMemoryWrite: Boolean = false,
    ): MemoryOrchestrator = MemoryOrchestrator(
        dao, config, summaryGenerator, memoryExtractor, conflictResolver, allowGlobalMemoryWrite,
    )
}
