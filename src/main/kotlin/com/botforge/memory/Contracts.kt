package com.botforge.memory

interface TokenCounter {
    val name: String
    fun count(text: String): Int
}

class ConservativeTokenCounter(override val name: String = "conservative") : TokenCounter {
    override fun count(text: String): Int {
        if (text.isEmpty()) return 0
        var cjk = 0
        var other = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (isCjk(cp)) cjk++ else other++
        }
        return cjk + (other + 3) / 4
    }

    private fun isCjk(cp: Int): Boolean =
        cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF || cp in 0x3000..0x30FF ||
            cp in 0xAC00..0xD7AF || cp in 0xF900..0xFAFF || cp in 0x20000..0x2A6DF
}

object TokenizerRegistry {
    const val DEFAULT = "conservative"
    private val counters: Map<String, TokenCounter> = mapOf(
        "conservative" to ConservativeTokenCounter("conservative"),
    )
    fun get(name: String = DEFAULT): TokenCounter = counters[name] ?: ConservativeTokenCounter(name)
    fun known(name: String): Boolean = name in counters
}

data class ModelRequest(
    val modelId: String,
    val systemPrompt: String,
    val userPrompt: String,
    val timeoutMs: Long = 15_000,
    val temperature: Double = 0.0,
)

data class ModelResponse(val text: String, val modelId: String)

interface ModelInvoker {
    suspend fun invoke(request: ModelRequest): ModelResponse
}

data class SummaryInput(
    val session: SessionKey,
    val previousSummary: StructuredSummary?,
    val previousCoveredUntil: Long,
    val newMessages: List<MessageRecord>,
    val keepRecentMessages: List<MessageRecord>,
    val taskContext: TaskContextRecord,
    val modelId: String,
)

data class ExtractionInput(
    val session: SessionKey,
    val messages: List<MessageRecord>,
    val existingMemories: List<MemoryRecord>,
    val modelId: String,
)

interface SummaryGenerator {
    suspend fun generate(input: SummaryInput): String?
}

interface MemoryExtractor {
    suspend fun extract(input: ExtractionInput): List<MemoryCandidate>
}

enum class ConflictDecision { NO_CONFLICT, CONFIRM, SUPERSEDE, AMBIGUOUS }

interface MemoryConflictResolver {
    suspend fun resolve(existing: MemoryRecord, candidate: MemoryCandidate): ConflictDecision
}

interface MemoryEngine {
    suspend fun appendMessage(session: SessionKey, message: MemoryMessage): MessageRecord
    suspend fun buildContext(request: ContextRequest): ContextResult
    suspend fun retrieve(query: MemoryQuery): List<ScoredMemory>
    suspend fun extractMemories(session: SessionKey, modelId: String = "default"): List<MemoryRecord>
    suspend fun compactContext(session: SessionKey): CompactionResult
    suspend fun updateMemory(record: MemoryRecord): MemoryRecord
    suspend fun deleteMemory(memoryId: String): Boolean

    suspend fun updateTaskContext(session: SessionKey, context: TaskContextRecord): TaskContextRecord
    suspend fun getTaskContext(session: SessionKey): TaskContextRecord?
    suspend fun getMessages(session: SessionKey, afterId: Long = 0, limit: Int = 1000): List<MessageRecord>
    suspend fun getMemories(session: SessionKey, includeGlobal: Boolean = false): List<MemoryRecord>
    suspend fun getSummaryHistory(session: SessionKey): List<SessionSummaryRecord>
    suspend fun close()
}

object SecretGuard {
    private val patterns = listOf(
        Regex("(?i)(api[_-]?key|access[_-]?token|refresh[_-]?token|secret|password|passwd|pwd|authorization|bearer)\\s*[:=：]?\\s*\\S{4,}"),
        Regex("\\b(ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}\\b"),
        Regex("\\bsk-[A-Za-z0-9_-]{16,}\\b"),
        Regex("\\bAKIA[0-9A-Z]{16}\\b"),
        Regex("\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{5,}\\b"),
        Regex("(?i)-----BEGIN [A-Z ]*PRIVATE KEY-----"),
        Regex("\\b[0-9]{11}\\b"),
    )

    fun containsSecret(text: String): Boolean = patterns.any { it.containsMatchIn(text) }

    fun redact(text: String): String {
        var out = text
        for (p in patterns) out = p.replace(out, "[REDACTED]")
        return out
    }

    fun forLog(text: String, maxLen: Int = 80): String {
        val cleaned = redact(text).replace(Regex("\\s+"), " ")
        return if (cleaned.length <= maxLen) cleaned else cleaned.take(maxLen) + "…"
    }
}
