package game.bible.passage.study

import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

private val log = KotlinLogging.logger {}

/**
 * Exposes Study-related Actions
 * @since 3rd July 2025
 */
@RestController
@RequestMapping("/study")
class StudyController(private val service: StudyService) {

    /** Returns which of a passage's studies exist so far, e.g. [1, 2] */
    @GetMapping("/{passageKey}/versions")
    fun getVersions(@PathVariable passageKey: String): ResponseEntity<Any> {
        return try {
            ResponseEntity.ok(mapOf("versions" to service.versions(passageKey), "max" to service.maxVersions(passageKey)))

        } catch (e: IllegalArgumentException) {
            log.warn { e.message }
            ResponseEntity.badRequest().body(mapOf("error" to e.message))
        } catch (e: Exception) {
            log.error { e.message }
            ResponseEntity.status(502).body(mapOf("error" to "Couldn't list the studies"))
        }
    }

    /**
     * Returns a study of a given passage: the first, a later one for a player who has done the ones before, or (as
     * version 0) the chapter's retired original, for a player who did it
     */
    @GetMapping("/{passageKey}")
    fun getStudy(
        @PathVariable passageKey: String,
        @RequestParam("version", defaultValue = "1") version: Int): ResponseEntity<Any> {
        if (version !in Study.ORIGINAL..Study.MAX_VERSIONS) return ResponseEntity.badRequest().body(mapOf("error" to "No such study version"))
        return try {
            log.info { "Study request received for $passageKey (version $version)" }
            val response: Study = service.retrieveStudy(passageKey, version)

            ResponseEntity.ok(response)

        } catch (e: StudyLimitException) {
            log.warn { e.message }
            ResponseEntity.status(429).body(mapOf("error" to "Lots of new studies are being written just now. Try again in a little while."))

        } catch (e: StudyNotFoundException) {
            log.warn { e.message }
            ResponseEntity.status(404).body(mapOf("error" to "No such study"))

        } catch (e: IllegalArgumentException) {
            log.warn { e.message }
            ResponseEntity.badRequest().body(mapOf("error" to e.message))

        } catch (e: Exception) {
            log.error { e.message } // TODO :: implement proper err handle
            ResponseEntity.ok("Some error!")
        }
    }

    /** Returns which of a study's key points a summary covers, as positions from 0 */
    @GetMapping("/summary/{passageKey}")
    fun checkSummary(
        @RequestParam("text") text: String,
        @PathVariable passageKey: String,
        @RequestParam("version", defaultValue = "1") version: Int): ResponseEntity<Any> {
        return try {
            log.info { "Summary check received for $passageKey (version $version)" }
            ResponseEntity.ok(mapOf("covered" to service.checkSummary(text, passageKey, version)))
        } catch (e: Exception) {
            log.error { e.message }
            ResponseEntity.status(502).body(mapOf("error" to "Couldn't check the summary"))
        }
    }

    /** Returns the summary grade for a given passage: retired, for webapps from before key points */
    @GetMapping("/grade/{passageKey}")
    fun getSummaryGrade(
        @RequestParam("summary") summary: String,
        @PathVariable passageKey: String): ResponseEntity<Any> {
        return try {
            log.info { "Summary grade request received for $passageKey" }
            val response: Pair<Int, String> = service.grade(summary, passageKey)

            ResponseEntity.ok(mapOf(
                "score" to response.first,
                "message" to response.second
            ))
        } catch (e: Exception) {
            log.error { e.message } // TODO :: implement proper err handle
            ResponseEntity.ok("Some error!")
        }
    }

}