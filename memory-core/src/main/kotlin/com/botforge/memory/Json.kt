package com.botforge.memory

object Json {
    fun stringify(value: Any?): String = StringBuilder().also { write(it, value) }.toString()

    private fun write(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is String -> writeString(sb, value)
            is Boolean -> sb.append(value)
            is Number -> sb.append(value)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k.toString()); sb.append(':'); write(sb, v)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (v in value) {
                    if (!first) sb.append(',')
                    first = false
                    write(sb, v)
                }
                sb.append(']')
            }
            else -> writeString(sb, value.toString())
        }
    }

    private fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        sb.append('"')
    }

    fun parse(text: String): Any? {
        val p = Parser(text)
        p.skipWs()
        val v = p.readValue()
        p.skipWs()
        require(p.pos == text.length) { "trailing characters in JSON at ${p.pos}" }
        return v
    }

    private class Parser(val s: String) {
        var pos = 0
        fun skipWs() { while (pos < s.length && s[pos].isWhitespace()) pos++ }

        fun readValue(): Any? {
            skipWs()
            require(pos < s.length) { "unexpected end of JSON" }
            return when (val c = s[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> { expect("true"); true }
                'f' -> { expect("false"); false }
                'n' -> { expect("null"); null }
                else -> if (c == '-' || c.isDigit()) readNumber() else throw IllegalArgumentException("unexpected char '$c' at $pos")
            }
        }

        private fun expect(word: String) {
            require(s.startsWith(word, pos)) { "expected $word at $pos" }
            pos += word.length
        }

        private fun readObject(): Map<String, Any?> {
            pos++
            val out = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < s.length && s[pos] == '}') { pos++; return out }
            while (true) {
                skipWs()
                require(pos < s.length && s[pos] == '"') { "expected string key at $pos" }
                val key = readString()
                skipWs()
                require(pos < s.length && s[pos] == ':') { "expected ':' at $pos" }
                pos++
                out[key] = readValue()
                skipWs()
                require(pos < s.length) { "unterminated object" }
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> { pos++; return out }
                    else -> throw IllegalArgumentException("expected ',' or '}' at $pos")
                }
            }
        }

        private fun readArray(): List<Any?> {
            pos++
            val out = ArrayList<Any?>()
            skipWs()
            if (pos < s.length && s[pos] == ']') { pos++; return out }
            while (true) {
                out.add(readValue())
                skipWs()
                require(pos < s.length) { "unterminated array" }
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> { pos++; return out }
                    else -> throw IllegalArgumentException("expected ',' or ']' at $pos")
                }
            }
        }

        private fun readString(): String {
            pos++
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        require(pos < s.length) { "unterminated escape" }
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000c')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                require(pos + 4 <= s.length) { "bad unicode escape" }
                                sb.append(s.substring(pos, pos + 4).toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("bad escape \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("unterminated string")
        }

        private fun readNumber(): Number {
            val start = pos
            if (s[pos] == '-') pos++
            while (pos < s.length && (s[pos].isDigit() || s[pos] in ".eE+-")) pos++
            val t = s.substring(start, pos)
            return t.toLongOrNull() ?: t.toDouble()
        }
    }
}

object StructuredSummaryJson {
    private val listKeys = listOf(
        SUMMARY_KEY_USER_FACTS, SUMMARY_KEY_USER_PREFERENCES, SUMMARY_KEY_IMPORTANT_EVENTS, SUMMARY_KEY_DECISIONS,
        SUMMARY_KEY_ACTIVE_TASKS, SUMMARY_KEY_PENDING_QUESTIONS, SUMMARY_KEY_IMPORTANT_ENTITIES, SUMMARY_KEY_UNRESOLVED_CONFLICTS,
    )

    fun render(summary: StructuredSummary): String = listOf(
        "conversation_summary: ${summary.conversationSummary}",
        "user_facts: ${summary.userFacts.joinToString("; ")}",
        "user_preferences: ${summary.userPreferences.joinToString("; ")}",
        "important_events: ${summary.importantEvents.joinToString("; ")}",
        "decisions: ${summary.decisions.joinToString("; ")}",
        "active_tasks: ${summary.activeTasks.joinToString("; ")}",
        "pending_questions: ${summary.pendingQuestions.joinToString("; ")}",
        "important_entities: ${summary.importantEntities.joinToString("; ")}",
        "recent_context: ${summary.recentContext}",
        "unresolved_conflicts: ${summary.unresolvedConflicts.joinToString("; ")}",
    ).filter { it.substringAfter(": ").isNotBlank() }.joinToString("\n")

    fun extractObject(raw: String): String? {
        var start = -1
        var depth = 0
        var inString = false
        var escaped = false
        for (i in raw.indices) {
            val c = raw[i]
            if (inString) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') inString = false
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> { if (depth == 0) start = i; depth++ }
                '}' -> {
                    depth--
                    if (depth == 0 && start >= 0) return raw.substring(start, i + 1)
                }
            }
        }
        return null
    }

    fun parseAndValidate(raw: String): StructuredSummary? {
        val jsonText = extractObject(raw) ?: return null
        val root = try { Json.parse(jsonText) } catch (_: Exception) { return null }
        return fromMap(root as? Map<*, *> ?: return null)
    }

    fun fromMap(map: Map<*, *>): StructuredSummary? {
        val conv = map[SUMMARY_KEY_CONVERSATION_SUMMARY] as? String ?: return null
        val lists = HashMap<String, List<String>>()
        for (k in listKeys) {
            val v = map[k] ?: return null
            if (v !is List<*>) return null
            if (v.any { it !is String }) return null
            lists[k] = v.filterIsInstance<String>()
        }
        val recent = map[SUMMARY_KEY_RECENT_CONTEXT] as? String ?: return null
        return StructuredSummary(
            conversationSummary = conv,
            userFacts = lists[SUMMARY_KEY_USER_FACTS]!!,
            userPreferences = lists[SUMMARY_KEY_USER_PREFERENCES]!!,
            importantEvents = lists[SUMMARY_KEY_IMPORTANT_EVENTS]!!,
            decisions = lists[SUMMARY_KEY_DECISIONS]!!,
            activeTasks = lists[SUMMARY_KEY_ACTIVE_TASKS]!!,
            pendingQuestions = lists[SUMMARY_KEY_PENDING_QUESTIONS]!!,
            importantEntities = lists[SUMMARY_KEY_IMPORTANT_ENTITIES]!!,
            recentContext = recent,
            unresolvedConflicts = lists[SUMMARY_KEY_UNRESOLVED_CONFLICTS]!!,
        )
    }

    fun toMap(s: StructuredSummary): Map<String, Any?> = linkedMapOf(
        SUMMARY_KEY_CONVERSATION_SUMMARY to s.conversationSummary,
        SUMMARY_KEY_USER_FACTS to s.userFacts,
        SUMMARY_KEY_USER_PREFERENCES to s.userPreferences,
        SUMMARY_KEY_IMPORTANT_EVENTS to s.importantEvents,
        SUMMARY_KEY_DECISIONS to s.decisions,
        SUMMARY_KEY_ACTIVE_TASKS to s.activeTasks,
        SUMMARY_KEY_PENDING_QUESTIONS to s.pendingQuestions,
        SUMMARY_KEY_IMPORTANT_ENTITIES to s.importantEntities,
        SUMMARY_KEY_RECENT_CONTEXT to s.recentContext,
        SUMMARY_KEY_UNRESOLVED_CONFLICTS to s.unresolvedConflicts,
    )

    val requiredKeys: List<String> = listOf(SUMMARY_KEY_CONVERSATION_SUMMARY) + listKeys +
        listOf(SUMMARY_KEY_RECENT_CONTEXT)
}

fun List<String>.toJsonArray(): String = Json.stringify(this)

@Suppress("UNCHECKED_CAST")
fun parseStringList(json: String?): List<String> {
    if (json.isNullOrBlank()) return emptyList()
    return try {
        (Json.parse(json) as? List<*>)?.filterIsInstance<String>() ?: emptyList()
    } catch (_: Exception) { emptyList() }
}

fun parseStringMap(json: String?): Map<String, String> {
    if (json.isNullOrBlank()) return emptyMap()
    return try {
        val m = Json.parse(json) as? Map<*, *> ?: return emptyMap()
        m.entries.filter { it.value != null }.associate { it.key.toString() to it.value.toString() }
    } catch (_: Exception) { emptyMap() }
}
