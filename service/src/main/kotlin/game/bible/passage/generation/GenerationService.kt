package game.bible.passage.generation

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openai.client.OpenAIClient
import com.openai.core.JsonValue
import com.openai.models.ChatCompletion
import com.openai.models.ChatCompletionCreateParams
import com.openai.models.ChatModel
import com.openai.models.ResponseFormatJsonSchema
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
import game.bible.passage.study.Event
import game.bible.passage.study.KeyPoint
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
import org.springframework.beans.factory.ObjectProvider
import org.springframework.dao.DataAccessException
import org.springframework.data.redis.core.ScanOptions
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Service
import org.springframework.web.client.RestClient
import java.util.Date
import java.util.stream.Stream
import kotlin.random.Random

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
    private val redis: ObjectProvider<StringRedisTemplate>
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

        /** What newer studies are told about the older ones to minimise overlap */
        @JvmStatic
        fun laterPrompt(earlier: List<Study>): String {
            val questions = earlier.flatMap { it.questions }.map { "- ${it.content}" }.distinct()
            val events = earlier.flatMap { it.events }.map { "- ${it.text}" }.distinct()
            return "\n\nPlayers who take this study have already done an earlier study of this chapter. " +
                "Write a fresh one for them.\n" +
                "Ask about different moments and details from these earlier questions, and never the same thing in new words:\n" +
                questions.joinToString("\n") + "\n" +
                "Where the chapter has enough main events, choose ones that differ from these earlier ones; " +
                "if it doesn't, reuse the clearest of them:\n" +
                events.joinToString("\n")
        }

        const val SUMMARY_MODEL = "gpt-6.2-sol"

        const val STUDY_ATTEMPTS = 3

        const val QUESTION_COUNT = 3

        @JvmStatic
        fun eventsFor(verses: Int): Int = when {
            verses <= 12 -> 4
            verses <= 30 -> 5
            else -> 6
        }

        /** Asks for as many events as the chapter's length calls for */
        @JvmStatic
        fun eventsPrompt(verses: Int) = "\n\nList exactly ${eventsFor(verses)} main events."

        /** Verses a chapter needs for each study it can have: fewer, and later studies would only reword earlier ones */
        const val VERSES_PER_STUDY = 5

        /** How many studies a chapter of so many verses can have: one per [VERSES_PER_STUDY], from 1 to the most any can */
        @JvmStatic
        fun studiesFor(verses: Int): Int = ((verses + VERSES_PER_STUDY - 1) / VERSES_PER_STUDY).coerceIn(1, Study.MAX_VERSIONS)

        val KEY_POINT_COUNT = 2..4

        const val JUDGE_MODEL = "gpt-5.4-mini"

        const val SUMMARY_MIN_WORDS = 6

        const val SUMMARY_MAX_WORDS = 50

        const val JUDGE_PROMPT = """You check a reader's short summary of a Bible chapter against the chapter's key points.
Judge meaning, not wording. A point is covered when the summary shows the reader knows that part of the chapter happened, even in a few words, a fragment, a loose paraphrase or with different names for God or people.
A point is not covered when the summary does not mention that part at all, only names a topic or a person without saying what happens, gets it wrong, or contradicts the chapter. Never credit a point for something the summary leaves out. Ignore spelling and grammar.
Reply with the numbers of the covered points."""

        const val STUDY_MAX_TOKENS = 8192L

        /** Finds the book and chapter a study key names, e.g. 1Samuel3 or Song of Solomon 2 */
        @JvmStatic
        fun chapterOf(books: List<BibleBookConfig>, passageKey: String): Pair<BibleBookConfig, Int>? {
            val compact = passageKey.replace(Regex("[\\s+:]"), "").lowercase()

            return books.firstNotNullOfOrNull { book ->
                val name = book.getName()!!.replace(Regex("\\s"), "").lowercase()
                if (!compact.startsWith(name)) return@firstNotNullOfOrNull null

                compact.removePrefix(name).toIntOrNull()
                    ?.takeIf { it in 1..book.getChapters()!! }
                    ?.let { book to it }
            }
        }

        /** A chapter's verses, one per line and numbered, so questions can cite them */
        @JvmStatic
        fun numbered(verses: JsonNode): String =
            verses.joinToString("\n") { "${it["verse"].asInt()} ${it["text"].asText().trim()}" }

        @JvmStatic
        fun resolveCorrect(question: Question): Question? {
            val options = mapOf(
                "optionOne" to question.optionOne,
                "optionTwo" to question.optionTwo,
                "optionThree" to question.optionThree,
            )
            if (options.values.toSet().size < options.size) return null
            if (question.correct in options.values) return question

            val text = options[question.correct.trim()] ?: return null
            return Question(question.content, question.optionOne, question.optionTwo, question.optionThree, text, question.verses)
        }

        /** Puts a question's options in a random order: models favour the first slot for the right answer */
        @JvmStatic
        @JvmOverloads
        fun shuffle(question: Question, random: Random = Random.Default): Question {
            val (one, two, three) = listOf(question.optionOne, question.optionTwo, question.optionThree).shuffled(random)
            return Question(question.content, one, two, three, question.correct, question.verses)
        }

        /**
         * A reply's events in the order they happen, or null if they can't be ordered with certainty:
         * too few or many, two in one verse, a verse outside the chapter, or two that read the same
         */
        @JvmStatic
        fun orderedEvents(events: List<Event>, verseCount: Int): List<Event>? {
            if (events.size != eventsFor(verseCount)) return null
            if (events.any { it.verse !in 1..verseCount || it.text.isBlank() }) return null
            if (events.map { it.verse }.toSet().size < events.size) return null
            if (events.map { it.text.trim().lowercase() }.toSet().size < events.size) return null

            return events.sortedBy { it.verse }.map { Event(it.text.trim(), it.verse) }
        }

        /** A reply's key points, tidied, or null unless there are two to four distinct ones, each with a clue */
        @JvmStatic
        fun checkedPoints(points: List<KeyPoint>): List<KeyPoint>? {
            if (points.size !in KEY_POINT_COUNT) return null
            if (points.any { it.text.isBlank() || it.clue.isBlank() }) return null
            if (points.map { it.text.trim().lowercase() }.toSet().size < points.size) return null

            return points.map { KeyPoint(it.text.trim(), it.clue.trim()) }
        }

        /** Whether a summary is long enough to check */
        @JvmStatic
        fun checkable(summary: String) = summary.trim().split(Regex("\\s+")).count { it.isNotBlank() } >= SUMMARY_MIN_WORDS

        /** The message a summary is checked with: the numbered key points, then the summary's first 50 words */
        @JvmStatic
        fun judgePrompt(points: List<KeyPoint>, summary: String) =
            "Key points:\n" + points.mapIndexed { i, p -> "${i + 1}. ${p.text}" }.joinToString("\n") +
                "\nSummary: ${summary.trim().split(Regex("\\s+")).take(SUMMARY_MAX_WORDS).joinToString(" ").take(SUMMARY_MAX_WORDS * 12)}"

        /** The points a judge's reply credits, as positions from 0, ignoring any it made up */
        @JvmStatic
        fun covered(reply: JsonNode, count: Int): List<Int> =
            reply.path("covered").mapNotNull { if (it.canConvertToInt()) it.asInt() - 1 else null }
                .filter { it in 0 until count }.distinct().sorted()

        /** The shape a judge's reply must take */
        @JvmStatic
        fun judgeFormat(): ResponseFormatJsonSchema {
            val schema = ResponseFormatJsonSchema.JsonSchema.Schema.builder()
                .putAdditionalProperty("type", JsonValue.from("object"))
                .putAdditionalProperty("properties", JsonValue.from(mapOf("covered" to mapOf("type" to "array", "items" to mapOf("type" to "integer")))))
                .putAdditionalProperty("required", JsonValue.from(listOf("covered")))
                .putAdditionalProperty("additionalProperties", JsonValue.from(false))
                .build()

            return ResponseFormatJsonSchema.builder()
                .jsonSchema(ResponseFormatJsonSchema.JsonSchema.builder().name("coverage").strict(true).schema(schema).build())
                .build()
        }

        /** The shape a study reply must take */
        @JvmStatic
        fun studyFormat(): ResponseFormatJsonSchema {
            val text = mapOf("type" to "string")
            val question = mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "content" to text, "optionOne" to text, "optionTwo" to text,
                    "optionThree" to text, "correct" to text, "verses" to text
                ),
                "required" to listOf("content", "optionOne", "optionTwo", "optionThree", "correct", "verses"),
                "additionalProperties" to false
            )
            val event = mapOf(
                "type" to "object",
                "properties" to mapOf("text" to text, "verse" to mapOf("type" to "integer")),
                "required" to listOf("text", "verse"),
                "additionalProperties" to false
            )
            val point = mapOf(
                "type" to "object",
                "properties" to mapOf("text" to text, "clue" to text),
                "required" to listOf("text", "clue"),
                "additionalProperties" to false
            )
            val schema = ResponseFormatJsonSchema.JsonSchema.Schema.builder()
                .putAdditionalProperty("type", JsonValue.from("object"))
                .putAdditionalProperty("properties", JsonValue.from(mapOf(
                    "questions" to mapOf("type" to "array", "items" to question),
                    "events" to mapOf("type" to "array", "items" to event),
                    "summary" to text,
                    "points" to mapOf("type" to "array", "items" to point)
                )))
                .putAdditionalProperty("required", JsonValue.from(listOf("questions", "events", "summary", "points")))
                .putAdditionalProperty("additionalProperties", JsonValue.from(false))
                .build()

            return ResponseFormatJsonSchema.builder()
                .jsonSchema(ResponseFormatJsonSchema.JsonSchema.builder().name("study").strict(true).schema(schema).build())
                .build()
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

    /** The latest prompt rewritten from feedback, or null to use the configured one (always, without Redis) */
    fun getLatestPrompt(prefix: Prompt): String? {
        val redis = redis.ifAvailable ?: return null
        val fullPrefix = "${prefix}:"
        val existingKeys = try {
            findKeysWithPrefix(redis, fullPrefix)
        } catch (e: DataAccessException) {
            log.warn { "Couldn't reach Redis for a rewritten [$prefix] prompt, so using the configured one: ${e.message}" }
            return null
        }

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

    private fun findKeysWithPrefix(redis: StringRedisTemplate, prefix: String, count: Long = 100): Set<String> {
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

    /** A chapter as a study is written from: its reference and its numbered text */
    private class Chapter(val reference: String, val text: String, val verseCount: Int)

    /** A study reply, checked */
    private class StudyContent(val questions: List<Question>, val events: List<Event>, val summary: String, val points: List<KeyPoint>)

    /** Generates a study for a given passage, from the chapter's own text */
    fun study(passageKey: String): Study {
        val chapter = chapter(passageKey)
        val content = studyContent(passageKey, chapter)

        val study = Study(passageKey)
        val questions = content.questions.map { shuffle(it) }
        questions.forEach { it.study = study }
        study.questions = questions
        attach(study, content.events)
        attachPoints(study, content.points, content.summary)

        return study
    }

    /**
     * Generates another study of a chapter for players who have done the earlier ones: fresh questions, and fresh
     * events where the chapter has enough, but the first study's key points and model answer, as the chapter's core
     * doesn't change
     */
    fun laterStudy(first: Study, earlier: List<Study>, version: Int): Study {
        val chapter = chapter(first.passageKey)
        val content = studyContent(first.passageKey, chapter, laterPrompt(earlier))

        val study = Study(first.passageKey, version = version)
        val questions = content.questions.map { shuffle(it) }
        questions.forEach { it.study = study }
        study.questions = questions
        attach(study, content.events)
        attachPoints(study, first.points.map { KeyPoint(it.text, it.clue) }, first.goldenSummary)

        return study
    }

    /** The positions (from 0) of a study's key points that a summary covers */
    fun coveredPoints(points: List<KeyPoint>, summary: String): List<Int> {
        if (points.isEmpty() || !checkable(summary)) return emptyList()

        var response = ""
        message(JUDGE_PROMPT, judgePrompt(points, summary), ChatModel.of(JUDGE_MODEL), 1024, judgeFormat())
            .forEach { x: String? -> response += x }

        return covered(mapper.readTree(response), points.size)
    }

    private fun attach(study: Study, events: List<Event>) {
        events.forEach { it.study = study }
        study.events.clear()
        study.events.addAll(events)
    }

    private fun attachPoints(study: Study, points: List<KeyPoint>, summary: String) {
        points.forEach { it.study = study }
        study.points.clear()
        study.points.addAll(points)
        study.goldenSummary = summary
    }

    /** How many studies a chapter can have, by its length */
    fun maxStudies(passageKey: String): Int {
        val books = bible.getTestaments()!!.flatMap { it.getDivisions()!! }.flatMap { it.getBooks()!! }
        val (book, number) = chapterOf(books, passageKey)
            ?: throw IllegalArgumentException("No chapter matches study key [$passageKey]")
        return studiesFor(book.getVerses()!![number - 1])
    }

    private fun chapter(passageKey: String): Chapter {
        val books = bible.getTestaments()!!.flatMap { it.getDivisions()!! }.flatMap { it.getBooks()!! }
        val (book, number) = chapterOf(books, passageKey)
            ?: throw IllegalArgumentException("No chapter matches study key [$passageKey]")

        val verses = fetchVerses("${book.getKey()!!}+$number")
        return Chapter("${book.getName()!!} $number", numbered(verses), verses.maxOf { it["verse"].asInt() })
    }

    /** Generates study questions and events, with retries for malformed responses */
    private fun studyContent(passageKey: String, chapter: Chapter, later: String = ""): StudyContent {
        log.info { "Asking OpenAI for study [${chapter.reference}]" }
        val devPrompt: String = chat.getStudy()!!.getPromptDeveloper()!!
        val userPrompt: String = summaryPrompt(chat.getStudy()!!.getPromptUser()!!, chapter.reference, chapter.text) +
            eventsPrompt(chapter.verseCount) + later

        repeat(STUDY_ATTEMPTS) { attempt ->
            val tries = "attempt ${attempt + 1} of $STUDY_ATTEMPTS"
            var response = ""
            message(devPrompt, userPrompt, ChatModel.of(SUMMARY_MODEL), STUDY_MAX_TOKENS, studyFormat())
                .forEach { x: String? -> response += x }

            val reply: JsonNode
            val questions: List<Question>
            val events: List<Event>
            val points: List<KeyPoint>
            try {
                reply = mapper.readTree(response)
                questions = mapper.readerFor(mapper.typeFactory.constructCollectionType(List::class.java, Question::class.java))
                    .readValue(reply.path("questions"))
                events = mapper.readerFor(mapper.typeFactory.constructCollectionType(List::class.java, Event::class.java))
                    .readValue(reply.path("events"))
                points = mapper.readerFor(mapper.typeFactory.constructCollectionType(List::class.java, KeyPoint::class.java))
                    .readValue(reply.path("points"))
            } catch (e: JsonProcessingException) {
                log.warn { "Study [$passageKey] reply isn't valid JSON ($tries): ${e.originalMessage}" }
                return@repeat
            }

            val resolved = questions.map { resolveCorrect(it) }
            if (questions.size != QUESTION_COUNT || resolved.any { it == null }) {
                log.warn { "Study [$passageKey] has answers that match no option ($tries)" }
                return@repeat
            }

            val ordered = orderedEvents(events, chapter.verseCount)
            if (ordered == null) {
                log.warn { "Study [$passageKey] has events that can't be put in a sure order ($tries)" }
                return@repeat
            }

            val summary = reply.path("summary").asText("").trim()
            val checked = checkedPoints(points)
            if (summary.isBlank() || checked == null) {
                log.warn { "Study [$passageKey] has no model answer or not two to four key points with clues ($tries)" }
                return@repeat
            }

            return StudyContent(resolved.filterNotNull(), ordered, summary, checked)
        }

        throw IllegalStateException("No valid study for [$passageKey] after $STUDY_ATTEMPTS attempts")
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

    private fun fetchVerses(passageId: String): JsonNode {
        log.info { "Attempting to fetch verses for $passageId" }
        val url = "${api.getBaseUrl()}/$passageId?single_chapter_book_matching=indifferent"

        val response = restClient.get()
                        .uri(url).retrieve()
                        .body(String::class.java)

        return mapper.readTree(response)["verses"]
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
    private fun createParams(devPrompt: String, userPrompt: String, model: ChatModel,
                             maxTokens: Long, format: ResponseFormatJsonSchema?): ChatCompletionCreateParams {
        val builder = ChatCompletionCreateParams.builder()
            .model(model)
            .maxCompletionTokens(maxTokens)
            .addDeveloperMessage(devPrompt)
            .addUserMessage(userPrompt)

        if (format != null) builder.responseFormat(format)
        return builder.build()
    }

    // question :: move to chat gpt utilities?
    private fun message(devPrompt: String, userPrompt: String, model: ChatModel = ChatModel.GPT_4O_MINI,
                        maxTokens: Long = 2048, format: ResponseFormatJsonSchema? = null): Stream<String> {
        return client.chat().completions()
            .create(createParams(devPrompt, userPrompt, model, maxTokens, format)).choices().stream()
            .flatMap { choice: ChatCompletion.Choice -> choice.message().content().stream() }
    }

}
