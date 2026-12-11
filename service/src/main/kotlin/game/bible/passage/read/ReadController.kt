package game.bible.passage.read

import game.bible.config.model.domain.BibleConfig
import game.bible.config.model.domain.BibleConfig.BibleTestamentConfig.BibleDivisionConfig.BibleBookConfig
import game.bible.config.model.integration.BibleApiConfig
import game.bible.passage.generation.GenerationService
import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestClient

private val log = KotlinLogging.logger {}

/**
 * Exposes Read-related Actions
 * @since 7th July 2025
 */
@RestController
@RequestMapping("/read")
class ReadController(
    private val api: BibleApiConfig,
    private val bible: BibleConfig,
    private val restClient: RestClient) {

    companion object {
        /**
         * What to ask the Bible API for: a chapter key such as 1Samuel3 or SongofSongs2 becomes
         * its book code (1SA+3), since the API can't parse most multi-word names without spaces.
         * Anything else, such as a verse range, is passed on as it is.
         */
        @JvmStatic
        fun reference(books: List<BibleBookConfig>, key: String): String =
            GenerationService.chapterOf(books, key)
                ?.let { (book, chapter) -> "${book.getKey()!!}+$chapter" }
                ?: key
    }

    // todo :: add AOP rate limiting and retries on 429 to Next.js

    private var cache: Pair<String, String>? = null // todo :: update cache key to be today's value if exists or gen1
    private var default: String? = null

    @GetMapping("/{key}")
    fun getReading(@PathVariable key: String, @RequestParam translation: String): ResponseEntity<Any> {
        val books = bible.getTestaments()!!.flatMap { it.getDivisions()!! }.flatMap { it.getBooks()!! }
        val url = "${api.getBaseUrl()}/${reference(books, key)}?translation=$translation&single_chapter_book_matching=indifferent"

        return try {
            if (key == "genesis1") {
                if (default.isNullOrEmpty()) {
                    default = restClient.get().uri(url).retrieve().body(String::class.java)!!
                }

                log.info { "Using default!" }
                return ResponseEntity.ok(default)
            }

            if (cache != null && cache!!.first == "$key-$translation") {
                log.info { "Using cache!" }
                return ResponseEntity.ok(cache?.second)
            }

            cache = Pair("$key-$translation", restClient.get().uri(url).retrieve().body(String::class.java)!!)
            ResponseEntity.ok(cache?.second)

        } catch (e: HttpClientErrorException.NotFound) {
            log.warn { "Bible API has no passage for [$key] ($url)" }
            ResponseEntity.status(HttpStatus.NOT_FOUND).body(mapOf("error" to "No passage found for $key"))

        } catch (e: Exception) {
            log.error(e) { "Failed to read [$key] from the Bible API ($url)" }
            ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(mapOf("error" to "Could not read $key"))
        }
    }

}
