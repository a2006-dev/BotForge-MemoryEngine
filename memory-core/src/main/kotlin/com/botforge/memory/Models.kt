package com.botforge.memory

enum class ChatType { PRIVATE, GROUP }

data class SessionKey(
    val platform: String,
    val botAccountId: String,
    val chatType: ChatType,
    val chatId: String,
) {
    init {
        require(platform.isNotBlank()) { "platform must not be blank" }
        require(botAccountId.isNotBlank()) { "botAccountId must not be blank" }
        require(chatId.isNotBlank()) { "chatId must not be blank" }
    }

    fun stableId(): String = listOf(platform, botAccountId, chatType.name, chatId)
        .joinToString("|") { it.replace("%", "%25").replace("|", "%7C") }

    companion object {
        fun parse(stableId: String): SessionKey {
            val parts = stableId.split("|")
            require(parts.size == 4) { "invalid session id: $stableId" }
            val unescape = { s: String -> s.replace("%7C", "|").replace("%25", "%") }
            return SessionKey(unescape(parts[0]), unescape(parts[1]), ChatType.valueOf(parts[2]), unescape(parts[3]))
        }
    }
}

enum class MemoryCategory { PROFILE, FACT, EPISODIC, PREFERENCE, RELATIONSHIP, PROJECT, PROCEDURAL }

enum class MemoryScope { SESSION, GLOBAL }

enum class SourceType(val baseConfidence: Double) {
    EXPLICIT_USER(0.95),
    TOOL_VERIFIED(1.0),
    ASSISTANT_DERIVED(0.75),
    MODEL_INFERRED(0.45),
    IMPORTED(0.60);
}

const val MODEL_INFERRED_CONFIRM_THRESHOLD = 0.60

enum class MemoryStatus { ACTIVE, PENDING_CONFIRM, CONFLICT, SUPERSEDED, DELETED }

enum class MessageRole { SYSTEM, USER, ASSISTANT, TOOL }

enum class MessageType { TEXT, TOOL_CALL, TOOL_RESULT, SYSTEM_EVENT }

enum class ToolExecutionStatus { PENDING, SUCCESS, FAILED, UNKNOWN }

data class MessageRecord(
    val id: Long,
    val sessionId: String,
    val session: SessionKey,
    val messageId: String,
    val role: MessageRole,
    val type: MessageType,
    val content: String,
    val toolName: String? = null,
    val toolCallId: String? = null,
    val toolArguments: String? = null,
    val toolStatus: ToolExecutionStatus? = null,
    val toolResultRef: String? = null,
    val agentId: String? = null,
    val createdAt: Long,
)

data class MemoryMessage(
    val role: MessageRole,
    val content: String,
    val messageId: String = java.util.UUID.randomUUID().toString(),
    val type: MessageType = MessageType.TEXT,
    val toolName: String? = null,
    val toolCallId: String? = null,
    val toolArguments: String? = null,
    val toolStatus: ToolExecutionStatus? = null,
    val toolResultRef: String? = null,
    val agentId: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
)

data class MemoryRecord(
    val memoryId: String,
    val scope: MemoryScope,
    val scopeId: String,
    val category: MemoryCategory,
    val title: String,
    val content: String,
    val importance: Double,
    val confidence: Double,
    val sourceType: SourceType,
    val sourceMessageIds: List<String>,
    val status: MemoryStatus,
    val version: Int,
    val supersedesId: String? = null,
    val conflictGroup: String? = null,
    val sessionId: String,
    val dedupKey: String = "",
    val createdAt: Long,
    val updatedAt: Long,
)

data class StructuredSummary(
    val conversationSummary: String,
    val userFacts: List<String> = emptyList(),
    val userPreferences: List<String> = emptyList(),
    val importantEvents: List<String> = emptyList(),
    val decisions: List<String> = emptyList(),
    val activeTasks: List<String> = emptyList(),
    val pendingQuestions: List<String> = emptyList(),
    val importantEntities: List<String> = emptyList(),
    val recentContext: String = "",
    val unresolvedConflicts: List<String> = emptyList(),
) {
    fun isEmpty(): Boolean = conversationSummary.isBlank() && userFacts.isEmpty() && importantEvents.isEmpty()
}

const val SUMMARY_KEY_CONVERSATION_SUMMARY = "conversation_summary"
const val SUMMARY_KEY_USER_FACTS = "user_facts"
const val SUMMARY_KEY_USER_PREFERENCES = "user_preferences"
const val SUMMARY_KEY_IMPORTANT_EVENTS = "important_events"
const val SUMMARY_KEY_DECISIONS = "decisions"
const val SUMMARY_KEY_ACTIVE_TASKS = "active_tasks"
const val SUMMARY_KEY_PENDING_QUESTIONS = "pending_questions"
const val SUMMARY_KEY_IMPORTANT_ENTITIES = "important_entities"
const val SUMMARY_KEY_RECENT_CONTEXT = "recent_context"
const val SUMMARY_KEY_UNRESOLVED_CONFLICTS = "unresolved_conflicts"

data class SessionSummaryRecord(
    val id: Long,
    val sessionId: String,
    val version: Int,
    val coveredFromMessageId: Long,
    val coveredUntilMessageId: Long,
    val summary: StructuredSummary,
    val renderedText: String,
    val tokenEstimate: Int,
    val isActive: Boolean,
    val generatorModel: String?,
    val createdAt: Long,
)

data class TaskContextRecord(
    val sessionId: String,
    val goal: String? = null,
    val completedSteps: List<String> = emptyList(),
    val currentStep: String? = null,
    val decisions: List<String> = emptyList(),
    val pendingQuestions: List<String> = emptyList(),
    val toolStates: Map<String, String> = emptyMap(),
    val status: String = "ACTIVE",
    val updatedAt: Long = System.currentTimeMillis(),
)

data class ContextRequest(
    val session: SessionKey,
    val currentUserMessage: String,
    val systemPrompt: String = "",
    val toolDefinitions: List<String> = emptyList(),
    val modelContextWindow: Int = 8192,
    val maxOutputTokens: Int = 1024,
    val compactThreshold: Double = 0.60,
    val targetUsageAfterCompact: Double = 0.38,
    val keepRecentMessages: Int = 8,
    val tokenizer: String? = null,
    val autoCompact: Boolean = true,
    val includeGlobalMemory: Boolean = false,
    val longTermMemoryLimit: Int = 6,
    val agentId: String? = null,
    val modelId: String = "default",
    val tokenBudget: Int = 0,
    val persistCurrentUserMessage: Boolean = false,
    val currentUserMessageId: String? = null,
    val excludeMessageIds: Set<String> = emptySet(),
) {
    init {
        require(modelContextWindow > 0) { "modelContextWindow must be positive" }
        require(maxOutputTokens >= 0) { "maxOutputTokens must not be negative" }
        require(compactThreshold in 0.1..0.95) { "compactThreshold out of range" }
        require(tokenBudget >= 0) { "tokenBudget must not be negative" }
    }

    val effectiveContextWindow: Int
        get() = if (tokenBudget > 0) minOf(modelContextWindow, tokenBudget) else modelContextWindow
}

data class TokenBudget(
    val contextWindow: Int,
    val systemPromptTokens: Int,
    val toolDefinitionTokens: Int,
    val longTermMemoryTokens: Int,
    val taskContextTokens: Int,
    val currentUserTokens: Int,
    val reservedOutputTokens: Int,
) {

    val availableHistoryTokens: Int
        get() = (contextWindow - systemPromptTokens - toolDefinitionTokens - longTermMemoryTokens -
            taskContextTokens - currentUserTokens - reservedOutputTokens).coerceAtLeast(0)

    fun usedRequestTokens(historyTokens: Int): Int = systemPromptTokens + toolDefinitionTokens +
        longTermMemoryTokens + taskContextTokens + currentUserTokens + historyTokens

    val usableContextBudget: Int
        get() = (contextWindow - reservedOutputTokens).coerceAtLeast(0)

    val fixedOverheadTokens: Int
        get() = systemPromptTokens + toolDefinitionTokens + longTermMemoryTokens + taskContextTokens +
            currentUserTokens + reservedOutputTokens

    fun historyBudgetFor(fractionOfWindow: Double): Int =
        (contextWindow * fractionOfWindow).toInt() - fixedOverheadTokens

    val fixedCoreTokens: Int
        get() = systemPromptTokens + toolDefinitionTokens + currentUserTokens + reservedOutputTokens
}

enum class ContextBlockType { SYSTEM_PROMPT, SUMMARY, TASK_CONTEXT, LONG_TERM_MEMORY, RECENT_MESSAGES, CURRENT_USER_MESSAGE }

data class ContextBlock(
    val type: ContextBlockType,
    val text: String,
    val tokenCount: Int,
    val sourceIds: List<String> = emptyList(),
)

enum class ContextStatus { OK, TRIMMED, BUDGET_INSUFFICIENT }

data class ContextResult(
    val session: SessionKey,
    val blocks: List<ContextBlock>,
    val renderedPrompt: String,
    val estimatedRequestTokens: Int,
    val budget: TokenBudget,
    val contextUsage: Double,
    val activeSummaryVersion: Int?,
    val coveredUntilMessageId: Long,
    val compactionTriggered: Boolean,
    val injectedMemoryIds: List<String>,
    val tokenizer: String,
    val currentUserMessageInjectedOnce: Boolean = true,
    val status: ContextStatus = ContextStatus.OK,
    val compactionApplied: Boolean = false,
    val budgetExceededByTokens: Int = 0,
)

enum class CompactionStatus { COMPACTED, SKIPPED, FAILED }

data class CompactionResult(
    val status: CompactionStatus,
    val session: SessionKey,
    val previousVersion: Int?,
    val newVersion: Int?,
    val coveredUntilMessageId: Long,
    val tokensBefore: Int,
    val tokensAfter: Int,
    val error: String? = null,
    val targetTokens: Int = 0,
) {
    val withinBudget: Boolean get() = targetTokens <= 0 || tokensAfter <= targetTokens
    val succeeded: Boolean get() = status == CompactionStatus.COMPACTED && withinBudget
}

data class MemoryQuery(
    val session: SessionKey,
    val text: String,
    val includeGlobal: Boolean = false,
    val categories: Set<MemoryCategory> = emptySet(),
    val fromTime: Long? = null,
    val toTime: Long? = null,
    val minImportance: Double = 0.0,
    val limit: Int = 10,
    val recencyHalfLifeDays: Double = 30.0,
    val now: Long = System.currentTimeMillis(),
    val statuses: Set<MemoryStatus> = setOf(MemoryStatus.ACTIVE),
)

data class ScoredMemory(val record: MemoryRecord, val relevance: Double, val importance: Double, val recency: Double, val confidence: Double, val score: Double)

data class MemoryCandidate(
    val category: MemoryCategory,
    val title: String,
    val content: String,
    val importance: Double,
    val sourceType: SourceType,
    val sourceMessageIds: List<String>,
    val scope: MemoryScope = MemoryScope.SESSION,
    val explicitCorrection: Boolean = false,
    val confidence: Double? = null,
)

enum class ExtractionStatus { EMPTY, EXTRACTED, PARTIAL_FAILURE, RETRYABLE_FAILURE }

data class ExtractionReport(
    val status: ExtractionStatus,
    val records: List<MemoryRecord>,
    val failedCandidates: Int,
    val watermark: Long,
    val error: String? = null,
) {
    val succeeded: Boolean get() = status == ExtractionStatus.EXTRACTED || status == ExtractionStatus.EMPTY
}

const val GLOBAL_SCOPE_ID = "global"

fun sessionScopeId(session: SessionKey): String = session.stableId()
