package game.bible.passage.generation

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openai.client.OpenAIClient
import com.openai.models.ChatCompletion
import com.openai.models.ChatCompletionCreateParams
import com.openai.models.ChatModel
import game.bible.config.model.domain.BibleConfig
import game.bible.config.model.domain.BibleConfig.BibleTestamentConfig.BibleDivisionConfig.BibleBookConfig
import game.bible.config.model.integration.BibleApiConfig
import game.bible.config.model.integration.ChatGptConfig
import game.bible.passage.Passage
import game.bible.passage.context.PostContext
import game.bible.passage.context.PreContext
import game.bible.passage.feedback.Prompt
import game.bible.passage.feedback.Prompt.DAILY
import game.bible.passage.feedback.Prompt.GOLDEN
import game.bible.passage.feedback.Prompt.POST_CONTEXT
import game.bible.passage.feedback.Prompt.PRE_CONTEXT
import game.bible.passage.feedback.Prompt.STUDY
import game.bible.passage.study.Question
import game.bible.passage.study.Study
import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.ai.openai.OpenAiAudioSpeechModel
import org.springframework.ai.openai.OpenAiAudioSpeechOptions
import org.springframework.ai.openai.OpenAiEmbeddingModel
import org.springframework.ai.openai.api.OpenAiAudioApi.SpeechRequest.AudioResponseFormat.MP3
import org.springframework.ai.openai.api.OpenAiAudioApi.SpeechRequest.Voice.ALLOY
import org.springframework.ai.openai.api.OpenAiAudioApi.TtsModel.TTS_1_HD
import org.springframework.ai.openai.audio.speech.SpeechPrompt
import org.springframework.data.redis.core.ScanOptions
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Service
import org.springframework.web.client.RestClient
import java.util.Date
import java.util.stream.Stream

private val log = KotlinLogging.logger {}

/**
 * Generation Service Logic
 * @since 13th January 2025
 */
@Service
class GenerationService(
    private val api: BibleApiConfig,
    private val bible: BibleConfig,
    private val chat: ChatGptConfig,
    private val client: OpenAIClient,
    private val mapper: ObjectMapper,
    private val restClient: RestClient,
    private val speech: OpenAiAudioSpeechModel,
    private val embedding: OpenAiEmbeddingModel,
    private val redis: StringRedisTemplate
) {

    companion object {
        /** How a passage's chapter is identified */
        @JvmStatic
        fun key(book: String, chapter: String) = "$book:$chapter"

        /** Picks chapters with equal chance, discounting recent ones (7 days) */
        @JvmStatic
        fun pick(books: List<BibleBookConfig>, recent: Set<String>): Pair<BibleBookConfig, Int> {
            val chapters = books.flatMap { book -> (1..book.getChapters()!!).map { book to it } }

            return chapters.filter { (book, chapter) -> key(book.getName()!!, "$chapter") !in recent }
                .ifEmpty { chapters }
                .random()
        }

        @JvmStatic
        fun summaryPrompt(instruction: String, reference: String, text: String) =
            "${instruction.trimEnd()}\n$reference\n${text.trim()}"

        const val SUMMARY_MODEL = "gpt-6.2-sol"

        const val STUDY_ATTEMPTS = 3

        @JvmStatic
        fun resolveCorrect(question: Question): Question? {
            val options = mapOf(
                "optionOne" to question.optionOne,
                "optionTwo" to question.optionTwo,
                "optionThree" to question.optionThree,
            )
            if (question.correct in options.values) return question

            val text = options[question.correct.trim()] ?: return null
            return Question(question.content, question.optionOne, question.optionTwo, question.optionThree, text)
        }
    }

    /** Generates a random passage for the day */
    fun random(date: Date, recent: Set<String> = emptySet()): Passage {
        val books = bible.getTestaments()!!.flatMap { it.getDivisions()!! }.flatMap { it.getBooks()!! }
        val (book, number) = pick(books, recent)
        val chapter = "$number"
        val verses = book.getVerses()!![number - 1]

        val text = fetchText("${book.getKey()!!}+$chapter")
        val summary = summarise("${book.getName()!!} $chapter", text)

        val icon = book.getIcons()!![chapter.toInt() - 1]

        return Passage(date, book.getName()!!, chapter, "", summary, verses, icon, text)
    }

    fun getLatestPrompt(prefix: Prompt): String? {
        val fullPrefix = "${prefix}:"
        val existingKeys = findKeysWithPrefix(fullPrefix)

        var cachedPrompt: String? = null
        val latestKey = existingKeys.maxOrNull()

        if (latestKey != null) {
            cachedPrompt = redis.opsForValue().get(latestKey)
            log.info { "Found prompt in Redis cache [$latestKey]" }
        } else {
            log.info { "No prompt found in Redis cache with prefix [$fullPrefix]" }
        }
        return cachedPrompt
    }

    fun findKeysWithPrefix(prefix: String, count: Long = 100): Set<String> {
        val keys = mutableSetOf<String>()
        log.info { "Searching Redis for keys with prefix [$prefix]" }
        val scanOptions = ScanOptions.scanOptions().match("$prefix*").count(count).build()

        val cursor = redis.scan(scanOptions)
        while (cursor.hasNext()) {
            keys.add(cursor.next())
        }
        cursor.close()
        return keys
    }

    /** Generates the context leading up to a given passage */
    fun preContext(passageKey: String): PreContext {
        val cachedPrompt = getLatestPrompt(PRE_CONTEXT)

        log.info { "Asking ChatGPT for pre-context [$passageKey]" }

        val devPrompt: String = chat.getPreContext()!!.getPromptDeveloper()!!
        val userPrompt: String = (cachedPrompt ?: chat.getPreContext()!!.getPromptUser()!!) + passageKey

        var context = ""
        message(devPrompt, userPrompt).forEach { x: String? -> context += x }

        return PreContext(passageKey, context)
    }

    /** Generates the context after a given passage */
    fun postContext(passageKey: String): PostContext {
        log.info { "Asking ChatGPT for post-context [$passageKey]" }

        val devPrompt: String = chat.getPostContext()!!.getPromptDeveloper()!!
        val userPrompt: String = chat.getPostContext()!!.getPromptUser()!! + passageKey

        var context = ""
        message(devPrompt, userPrompt).forEach { x: String? -> context += x }

        return PostContext(passageKey, context)
    }

    /** Generates a study for a given passage */
    fun study(passageKey: String): Study {
        log.info { "Asking ChatGPT for study [$passageKey]" }

        val devPrompt: String = chat.getStudy()!!.getPromptDeveloper()!!
        val userPrompt: String = chat.getStudy()!!.getPromptUser()!! + passageKey

        val study = Study(passageKey)
        val questions = studyQuestions(passageKey, devPrompt, userPrompt)

        questions.forEach { it.study = study }
        study.questions = questions
        study.goldenSummary = goldenSummary(passageKey)

        return study
    }

    /** Generates study questions with retries for malformed responses */
    private fun studyQuestions(passageKey: String, devPrompt: String, userPrompt: String): List<Question> {
        repeat(STUDY_ATTEMPTS) { attempt ->
            var response = ""
            message(devPrompt, userPrompt).forEach { x: String? -> response += x }

            val questions: List<Question> = try {
                val valueType = mapper.typeFactory.constructCollectionType(
                    List::class.java,
                    Question::class.java
                )
                mapper.readValue(response, valueType)
            } catch (e: JsonProcessingException) {
                log.warn { "Study [$passageKey] reply isn't valid JSON (attempt ${attempt + 1} of $STUDY_ATTEMPTS): ${e.originalMessage}" }
                return@repeat
            }
            val resolved = questions.map { resolveCorrect(it) }

            if (questions.isNotEmpty() && resolved.all { it != null }) return resolved.filterNotNull()
            log.warn { "Study [$passageKey] has answers that match no option (attempt ${attempt + 1} of $STUDY_ATTEMPTS)" }
        }

        throw IllegalStateException("No valid study for [$passageKey] after $STUDY_ATTEMPTS attempts")
    }

    /** Generates a golden summary for a given passage */
    fun goldenSummary(passageKey: String): String {
        log.info { "Asking ChatGPT for golden summary [$passageKey]" }

        val devPrompt: String = chat.getGolden()!!.getPromptDeveloper()!!
        val userPrompt: String = chat.getGolden()!!.getPromptUser()!! + passageKey

        var summary = ""
        message(devPrompt, userPrompt).forEach { x: String? -> summary += x }

        return summary
    }

    /** Generates audio for a given passage */
    fun audio(passageKey: String): ByteArray {
        val text = fetchText(passageKey)

        log.info { "Asking OpenAI TTS for audio [$passageKey]" }
        val speechOptions = OpenAiAudioSpeechOptions.builder()
            .model(TTS_1_HD.value)
            .voice(ALLOY)
            .responseFormat(MP3)
            .speed(1.0f)
            .build()

        val prompt = SpeechPrompt(text, speechOptions)
        val response = speech.call(prompt)

        return response.result.output
    }


    /** Generates a new prompt based on user feedback */
    fun feedbackPrompt(feedback: String, type: Prompt): String {
        log.info { "Asking ChatGPT for new prompt based on feedback summary [$type]" }

        var existingPrompt = getLatestPrompt(type)

        if (existingPrompt == null) {
            existingPrompt = when (type) {
                PRE_CONTEXT -> chat.getPreContext()!!.getPromptUser()!!
                POST_CONTEXT -> chat.getPostContext()!!.getPromptUser()!!
                DAILY -> chat.getDaily()!!.getPromptUser()!!
                STUDY -> chat.getStudy()!!.getPromptUser()!!
                GOLDEN -> chat.getGolden()!!.getPromptUser()!!
            }
        }

        val devPrompt: String = chat.getFeedback()!!.getPromptDeveloper()!! + feedback
        val userPrompt: String = chat.getFeedback()!!.getPromptUser()!! + existingPrompt

        var prompt = ""
        message(devPrompt, userPrompt).forEach { x: String? -> prompt += x }

        return prompt
    }

    private fun fetchText(passageId: String): String {
        log.info { "Attempting to fetch text for $passageId" }
        val url = "${api.getBaseUrl()}/$passageId?single_chapter_book_matching=indifferent"

        val response = restClient.get()
                        .uri(url).retrieve()
                        .body(String::class.java)

        val jsonNode: JsonNode = mapper.readTree(response)
        return jsonNode["text"].asText()
    }

    private fun summarise(reference: String, text: String): String {
        log.info { "Requesting daily summary from OpenAI [$reference]" }

        val devPrompt: String = chat.getDaily()!!.getPromptDeveloper()!!
        val userPrompt: String = summaryPrompt(chat.getDaily()!!.getPromptUser()!!, reference, text)

        var summary = ""
        message(devPrompt, userPrompt, ChatModel.of(SUMMARY_MODEL)).forEach { x: String? -> summary += x }

        return summary
    }

    /** Generate a vector embedding for a passage summary */
    fun embedding(summary: String): FloatArray {
        return embedding.embedForResponse(listOf(summary)).result.output
    }

    // question :: move to chat gpt utilities?
    private fun createParams(devPrompt: String, userPrompt: String, model: ChatModel): ChatCompletionCreateParams{
        return ChatCompletionCreateParams.builder()
            .model(model)
            .maxCompletionTokens(2048)
            .addDeveloperMessage(devPrompt)
            .addUserMessage(userPrompt)
            .build()
    }

    // question :: move to chat gpt utilities?
    private fun message(devPrompt: String, userPrompt: String, model: ChatModel = ChatModel.GPT_4O_MINI): Stream<String> {
        return client.chat().completions()
            .create(createParams(devPrompt, userPrompt, model)).choices().stream()
            .flatMap { choice: ChatCompletion.Choice -> choice.message().content().stream() }
    }

}
