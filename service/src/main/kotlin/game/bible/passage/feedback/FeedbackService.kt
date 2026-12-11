package game.bible.passage.feedback

import game.bible.passage.generation.GenerationService
import game.bible.passage.context.PreContextRepository
import game.bible.passage.feedback.Prompt.PRE_CONTEXT
import game.bible.passage.feedback.Sentiment.NEGATIVE
import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.beans.factory.ObjectProvider
import org.springframework.dao.DataAccessException
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

private val log = KotlinLogging.logger {}

/**
 * User Feedback Service Logic
 * @since 3rd October 2025
 */
@Service
class FeedbackService(
    /** Absent while Redis is switched off (in every profile, by application.yml): feedback then can't be acted on */
    private val redis: ObjectProvider<StringRedisTemplate>,
    private val generationService: GenerationService,
    private val preContextRepository: PreContextRepository
) {
    /** Processes user feedback on generated content */
    @Transactional
    fun process(feedback: Feedback): Boolean {
        log.info { "Received [${feedback.sentiment}] feedback on [${feedback.prompt}] generation type" }

        if (feedback.sentiment == NEGATIVE) {
            val redis = redis.ifAvailable ?: throw FeedbackUnavailableException("Feedback isn't being taken here: no Redis is configured")
            val comment = feedback.comment ?: "I don't like it"
            val newPrompt = generationService.feedbackPrompt(comment, feedback.prompt)
            try {
                redis.opsForValue().set("${feedback.prompt}:${System.currentTimeMillis()}", newPrompt)
            } catch (e: DataAccessException) {
                throw FeedbackUnavailableException("Feedback couldn't be saved: Redis can't be reached (${e.message})")
            }

            // TODO: Implement for other prompt types
            if (feedback.prompt == PRE_CONTEXT)
                preContextRepository.deleteByPassageKey(feedback.passageKey)
        }

        return true
    }
}

/** Feedback that can't be acted on where it's switched off or its store is down; the player is told so */
class FeedbackUnavailableException(message: String) : RuntimeException(message)
