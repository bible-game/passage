package game.bible.passage.feedback

import com.fasterxml.jackson.annotation.JsonAlias

/**
 * User Feedback
 * @since 11th October 2025
 */
data class Feedback(
    val passageKey: String,
    @JsonAlias("feedback") val sentiment: Sentiment,
    @JsonAlias("promptType") val prompt: Prompt,
    val comment: String? = null
)
