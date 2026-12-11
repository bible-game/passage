package game.bible.passage.study

import game.bible.passage.generation.GenerationService
import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataIntegrityViolationException
import java.time.Duration
import java.time.Instant
import org.springframework.stereotype.Service
import kotlin.math.pow
import kotlin.math.sqrt

private val log = KotlinLogging.logger {}

/**
 * Passage Audio Service Logic
 * @since 3rd July 2025
 */
@Service
class StudyService(
    private val repository: StudyRepository,
    private val generator: GenerationService,
    /** The most later studies written in any hour, across all players, bounding what anyone asking for them costs */
    @Value("\${study.later-per-hour:30}") private val laterPerHour: Int = 30) {

    /** When each later study in the last hour was written */
    private val written = ArrayDeque<Instant>()

    /**
     * Retrieves a study of a given passage: the first by default, or a later one for a player retaking it, written
     * the first time anyone reaches it. Version 0 is a chapter's original study, from before 1.2.4: retired, it is
     * only ever read, for players looking back at how they did.
     */
    fun retrieveStudy(passageKey: String, version: Int = 1): Study {
        require(version in Study.ORIGINAL..Study.MAX_VERSIONS) { "No study version [$version]: there are at most ${Study.MAX_VERSIONS}" }
        val entry = repository.findByPassageKeyAndVersion(passageKey, version)

        return if (entry.isPresent) entry.get()
        else if (version == Study.ORIGINAL) throw StudyNotFoundException("[$passageKey] has no original study")
        else if (version == 1) generateStudy(passageKey)
        else generateLaterStudy(passageKey, version)
    }

    /** Which of a chapter's current studies exist so far, from 1; a retired original isn't one */
    fun versions(passageKey: String): List<Int> = repository.findVersionsByPassageKey(passageKey).filter { it >= 1 }

    /** How many studies a chapter can have, by its length */
    fun maxVersions(passageKey: String): Int = generator.maxStudies(passageKey)

    /** Counts a later study about to be written, or refuses it where the hour's are used up */
    private fun allowLater() = synchronized(written) {
        val now = Instant.now()
        while (written.isNotEmpty() && written.first().isBefore(now.minus(Duration.ofHours(1)))) written.removeFirst()
        if (written.size >= laterPerHour) throw StudyLimitException("[$laterPerHour] later studies were written in the last hour")
        written.addLast(now)
    }

    /** Grades a summary for a given passage: retired, kept only for webapps from before 1.2.4 until they update */
    fun grade(summary: String, passageKey: String): Pair<Int, String> {
        val golden = retrieveStudy(passageKey).goldenSummary
        if (golden.isBlank()) return Pair(0, "")  // studies written since event ordering have no chapter summary

        val userVector = generator.embedding(summary)

        // STEP 1: Break golden into clean, meaningful chunks
        val goldenChunks = golden.split(Regex("(?<=[.!?;])\\s+"))
            .filter { it.split(" ").size >= 3 }  // remove trivial chunks

        // STEP 2: For each chunk, compute similarity to user summary
        val similarities = goldenChunks.map { chunk ->
            val chunkVector = generator.embedding(chunk)
            calcSimilarity(chunkVector, userVector)
        }

        // STEP 3: Grade is now average similarity (stricter)
        val averageSimilarity = similarities.average()
        val grade = Math.round(averageSimilarity * 100).toInt()

        // STEP 4: Identify underrepresented ideas (threshold now stricter)
        val missingChunks = goldenChunks.zip(similarities)
            .filter { (_, sim) -> sim < 0.75 }
            .map { (chunk, _) -> chunk }

        // STEP 5: Simplify missing feedback (first clause)
        val simplified = missingChunks.mapNotNull {
            it.split(Regex("[,.;:]")).firstOrNull()?.trim()
        }.filter { it.isNotBlank() }

        // STEP 6: Build message
        val message = when {
            simplified.isEmpty() -> "Excellent! You captured all the key ideas."
            simplified.size == 1 -> "Nice job! You might also mention: ${simplified[0]}."
            simplified.size in 2..3 -> "Good effort! Consider including ideas like: ${simplified.joinToString("; ")}."
            else -> "You're on the right track. Try to include more of the chapter’s key events or teachings."
        }

        return Pair(grade, message)
    }

    /** Which of a study's key points a summary covers, as positions from 0 */
    fun checkSummary(summary: String, passageKey: String, version: Int = 1): List<Int> {
        return generator.coveredPoints(retrieveStudy(passageKey, version).points, summary)
    }

    /** Generates and saves a study */
    private fun generateStudy(passageKey: String): Study {
        log.info { "No entry exists for [$passageKey]! Generating study" }
        val study = generator.study(passageKey)

        return repository.save(study)
    }

    /**
     * Generates and saves a later study of a chapter, from the first (whose key points it shares) and every earlier
     * one (whose questions it avoids). If someone else wrote it meanwhile, theirs is returned.
     */
    private fun generateLaterStudy(passageKey: String, version: Int): Study {
        log.info { "No version [$version] exists for [$passageKey]! Generating study" }
        // Studies are written in turn, each after the one before, so there are no gaps
        val earlier = repository.findAllByPassageKeyOrderByVersion(passageKey).filter { it.version in 1 until version }
        require(earlier.size == version - 1) { "Study [$passageKey] version [$version] can't be written before version ${earlier.size + 1}" }
        require(version <= maxVersions(passageKey)) { "Study [$passageKey] can have at most ${maxVersions(passageKey)} studies" }
        allowLater()
        val first = retrieveStudy(passageKey)
        val study = generator.laterStudy(first, earlier.ifEmpty { listOf(first) }, version)

        return try {
            repository.save(study)
        } catch (e: DataIntegrityViolationException) {
            repository.findByPassageKeyAndVersion(passageKey, version).orElseThrow { e }
        }
    }

    /** Calculate cosine similarity between summaries */
    private fun calcSimilarity(vector1: FloatArray, vector2: FloatArray): Double {
        var dot = 0.0; var normA = 0.0; var normB = 0.0

        for (index in vector1.indices) {
            dot += vector1[index] * vector2[index]
            normA += vector1[index].pow(2)
            normB += vector2[index].pow(2)
        }

        return dot / (sqrt(normA) * sqrt(normB))
    }

}

/** A later study refused because too many have been written lately; the player is asked to come back shortly */
class StudyLimitException(message: String) : RuntimeException(message)

/** A study that is never written on demand, such as an original a chapter never had */
class StudyNotFoundException(message: String) : RuntimeException(message)
