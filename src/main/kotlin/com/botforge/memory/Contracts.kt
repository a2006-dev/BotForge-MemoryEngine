package com.botforge.memory

/** Token 计数抽象。绝不能拿字符串长度当 Token 数；实现按 tokenizer 规格估算。 */
interface TokenCounter {
    val name: String
    fun count(text: String): Int
}

/**
 * 保守估算器：CJK 字符每个约 1 token，其余字符约 4 字符 1 token（向上取整）。
 * 结果偏保守，宁可提前压缩也不超窗口。
 */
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

/** 通用模型调用请求。Memory Engine 不绑定供应商，仅通过此抽象调用外部模型。 */
data class ModelRequest(
    val modelId: String,
    val systemPrompt: String,
    val userPrompt: String,
    val timeoutMs: Long = 15_000,
    val temperature: Double = 0.0,
)

data class ModelResponse(val text: String, val modelId: String)

/** 由宿主（BotForge / QQ 接入层）实现并注入；引擎本身不访问任何网络。 */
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

/**
 * 会话摘要生成器。返回模型原始 JSON 文本；最终的结构校验由引擎完成，
 * 校验不通过则不覆盖旧摘要。实现必须支持超时与异常抛出。
 */
interface SummaryGenerator {
    suspend fun generate(input: SummaryInput): String?
}

/**
 * 记忆提取器。返回候选列表，候选必须经过 MemoryManager 校验后才会写入存储；
 * 提取器不得直接访问数据库。
 */
interface MemoryExtractor {
    suspend fun extract(input: ExtractionInput): List<MemoryCandidate>
}

enum class ConflictDecision { NO_CONFLICT, CONFIRM, SUPERSEDE, AMBIGUOUS }

/** 冲突解析器。模型不可用时由调用方回退到保守策略（保留待确认）。 */
interface MemoryConflictResolver {
    suspend fun resolve(existing: MemoryRecord, candidate: MemoryCandidate): ConflictDecision
}

/** 公开 API。Agent 层与 QQ 接入层只能通过此接口访问引擎，不得直接碰 DAO。 */
interface MemoryEngine {
    suspend fun appendMessage(session: SessionKey, message: MemoryMessage): MessageRecord
    suspend fun buildContext(request: ContextRequest): ContextResult
    suspend fun retrieve(query: MemoryQuery): List<ScoredMemory>
    suspend fun extractMemories(session: SessionKey, modelId: String = "default"): List<MemoryRecord>
    suspend fun compactContext(session: SessionKey): CompactionResult
    suspend fun updateMemory(record: MemoryRecord): MemoryRecord
    suspend fun deleteMemory(memoryId: String): Boolean

    // 任务上下文与查询辅助（v0.1 补充，均受会话作用域约束）
    suspend fun updateTaskContext(session: SessionKey, context: TaskContextRecord): TaskContextRecord
    suspend fun getTaskContext(session: SessionKey): TaskContextRecord?
    suspend fun getMessages(session: SessionKey, afterId: Long = 0, limit: Int = 1000): List<MessageRecord>
    suspend fun getMemories(session: SessionKey, includeGlobal: Boolean = false): List<MemoryRecord>
    suspend fun getSummaryHistory(session: SessionKey): List<SessionSummaryRecord>
    suspend fun close()
}

/** 安全过滤：凭据绝不能进入长期记忆，日志输出必须脱敏。 */
object SecretGuard {
    private val patterns = listOf(
        Regex("(?i)(api[_-]?key|access[_-]?token|refresh[_-]?token|secret|password|passwd|pwd|authorization|bearer)\\s*[:=：]?\\s*\\S{4,}"),
        Regex("\\b(ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}\\b"),
        Regex("\\bsk-[A-Za-z0-9_-]{16,}\\b"),
        Regex("\\bAKIA[0-9A-Z]{16}\\b"),
        Regex("\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{5,}\\b"),
        Regex("(?i)-----BEGIN [A-Z ]*PRIVATE KEY-----"),
        Regex("\\b[0-9]{11}\\b"), // 手机号类敏感标识
    )

    fun containsSecret(text: String): Boolean = patterns.any { it.containsMatchIn(text) }

    fun redact(text: String): String {
        var out = text
        for (p in patterns) out = p.replace(out, "[REDACTED]")
        return out
    }

    /** 日志脱敏：截断过长内容并去除凭据。 */
    fun forLog(text: String, maxLen: Int = 80): String {
        val cleaned = redact(text).replace(Regex("\\s+"), " ")
        return if (cleaned.length <= maxLen) cleaned else cleaned.take(maxLen) + "…"
    }
}
