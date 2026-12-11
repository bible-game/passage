package game.bible.passage.study

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository
import java.util.Optional

/**
 * Study Data Access
 * @since 10th July 2025
 */
@Repository
interface StudyRepository : JpaRepository<Study, Long> {

    fun findByPassageKeyAndVersion(key: String, version: Int): Optional<Study>

    /** A chapter's studies, earliest first */
    fun findAllByPassageKeyOrderByVersion(key: String): List<Study>

    /** Which of a chapter's studies exist, without loading them */
    @Query("SELECT s.version FROM Study s WHERE s.passageKey = :key ORDER BY s.version")
    fun findVersionsByPassageKey(key: String): List<Int>

}