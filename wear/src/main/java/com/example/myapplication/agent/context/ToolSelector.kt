package com.example.myapplication.agent.context

import com.example.myapplication.agent.ToolDefinition
import java.util.Locale

/** Search metadata supplied only for tools the caller has already authorized. */
data class ToolCandidate(
    val definition: ToolDefinition,
    val aliases: List<String> = emptyList(),
    val examples: List<String> = emptyList(),
    val priority: Int = 0,
) {
    init {
        require(definition.name.isNotBlank()) { "tool name must not be blank" }
        require(aliases.none(String::isBlank)) { "tool aliases must not be blank" }
        require(examples.none(String::isBlank)) { "tool examples must not be blank" }
        require(priority in MIN_PRIORITY..MAX_PRIORITY) { "tool priority is out of range" }
    }

    companion object {
        const val MIN_PRIORITY = -100
        const val MAX_PRIORITY = 100
    }
}

enum class ToolMatchField { NAME, DESCRIPTION, ALIAS, EXAMPLE }

data class SelectedTool(
    /** Original schema object from the authorized candidate list. */
    val definition: ToolDefinition,
    val score: Int,
    val confidence: Double,
    val matchedTerms: Set<String>,
    val matchedFields: Set<ToolMatchField>,
)

data class ToolSelection(
    val tools: List<SelectedTool>,
    /** True means selection expanded to the caller's entire active set. */
    val expandedToAll: Boolean,
)

/**
 * Deterministic, local-only lexical selection. This class cannot discover tools or
 * change permissions: the only searchable universe is [activeTools].
 */
object ToolSelector {
    private const val DEFAULT_CONFIDENCE = 0.12
    private const val MAX_TEXT_CHARS = 4_096
    private const val MAX_SEARCHABLE_TOOLS = 256
    private const val MAX_ALIASES_OR_EXAMPLES = 32
    private const val MAX_ALIAS_OR_EXAMPLE_CHARS = 1_024

    fun select(
        taskText: String,
        activeTools: List<ToolCandidate>,
        topK: Int,
        minimumConfidence: Double = DEFAULT_CONFIDENCE,
    ): ToolSelection {
        require(topK > 0) { "topK must be positive" }
        require(minimumConfidence in 0.0..1.0) { "minimumConfidence must be within 0..1" }
        require(activeTools.map { it.definition.name }.distinct().size == activeTools.size) {
            "active tool names must be unique"
        }
        if (activeTools.isEmpty()) return ToolSelection(emptyList(), expandedToAll = false)
        if (activeTools.size > MAX_SEARCHABLE_TOOLS || activeTools.any(::hasOversizedMetadata)) {
            return expandToAll(activeTools)
        }

        val query = tokenize(taskText)
        val priorityByName = activeTools.associate { it.definition.name to it.priority }
        val matches = activeTools.mapNotNull { candidate -> score(candidate, query) }
            .sortedWith(
                compareByDescending<SelectedTool> { it.score }
                    .thenByDescending { priorityByName[it.definition.name] ?: 0 }
                    .thenBy { it.definition.name.lowercase(Locale.ROOT) }
                    .thenBy { it.definition.name }
            )
        val bestConfidence = matches.firstOrNull()?.confidence ?: 0.0
        if (matches.isEmpty() || bestConfidence < minimumConfidence) {
            return expandToAll(activeTools)
        }
        return ToolSelection(matches.take(topK), expandedToAll = false)
    }

    private fun expandToAll(activeTools: List<ToolCandidate>) = ToolSelection(
        tools = activeTools.sortedWith(
            compareBy<ToolCandidate> { it.definition.name.lowercase(Locale.ROOT) }
                .thenBy { it.definition.name }
        ).map { SelectedTool(it.definition, 0, 0.0, emptySet(), emptySet()) },
        expandedToAll = true,
    )

    private fun hasOversizedMetadata(candidate: ToolCandidate): Boolean =
        candidate.definition.name.length > 256 || candidate.definition.description.length > MAX_TEXT_CHARS ||
            candidate.aliases.size > MAX_ALIASES_OR_EXAMPLES ||
            candidate.examples.size > MAX_ALIASES_OR_EXAMPLES ||
            candidate.aliases.any { it.length > MAX_ALIAS_OR_EXAMPLE_CHARS } ||
            candidate.examples.any { it.length > MAX_ALIAS_OR_EXAMPLE_CHARS }

    private fun score(candidate: ToolCandidate, query: Set<String>): SelectedTool? {
        if (query.isEmpty()) return null
        val byField = linkedMapOf(
            ToolMatchField.NAME to tokenize(candidate.definition.name),
            ToolMatchField.DESCRIPTION to tokenize(candidate.definition.description),
            ToolMatchField.ALIAS to candidate.aliases.flatMapTo(mutableSetOf(), ::tokenize),
            ToolMatchField.EXAMPLE to candidate.examples.flatMapTo(mutableSetOf(), ::tokenize),
        )
        val fields = byField.filterValues { tokens -> tokens.any(query::contains) }
        if (fields.isEmpty()) return null
        val matchedTerms = fields.values.flatten().toSet().intersect(query)
        if (matchedTerms.isEmpty()) return null
        val score = fields.entries.sumOf { (field, tokens) ->
            val weight = when (field) {
                ToolMatchField.NAME, ToolMatchField.ALIAS -> 4
                ToolMatchField.EXAMPLE -> 2
                ToolMatchField.DESCRIPTION -> 1
            }
            tokens.intersect(query).size * weight
        }
        return SelectedTool(
            definition = candidate.definition,
            score = score,
            confidence = (matchedTerms.size.toDouble() / query.size).coerceIn(0.0, 1.0),
            matchedTerms = matchedTerms,
            matchedFields = fields.keys,
        )
    }

    /** English words plus CJK characters/bigrams; no network, model, or schema parsing. */
    private fun tokenize(value: String): Set<String> {
        val normalized = value.take(MAX_TEXT_CHARS).lowercase(Locale.ROOT)
        val tokens = linkedSetOf<String>()
        ENGLISH_WORDS.findAll(normalized).forEach { match ->
            match.value.split('_').filter(String::isNotBlank).forEach(tokens::add)
        }
        CJK_SEQUENCE.findAll(normalized).forEach { match ->
            val cjk = match.value
            cjk.forEach { tokens += it.toString() }
            cjk.windowed(size = 2).forEach { pair -> tokens += pair }
        }
        return tokens
    }

    private val ENGLISH_WORDS = Regex("[a-z0-9]+(?:_[a-z0-9]+)*")
    private val CJK_SEQUENCE = Regex("[\\u3400-\\u9FFF]+")
}
