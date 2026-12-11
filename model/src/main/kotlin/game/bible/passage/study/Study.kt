package game.bible.passage.study

import com.fasterxml.jackson.annotation.JsonManagedReference
import game.bible.common.model.BaseEntity
import jakarta.persistence.CascadeType
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.FetchType.EAGER
import jakarta.persistence.OneToMany
import jakarta.persistence.OrderColumn
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint

/**
 * Study Model
 * @since 10th July 2025
 */
@Entity
@Table(name = "study", uniqueConstraints = [UniqueConstraint(columnNames = ["passage_key", "version"])])
data class Study(

    val passageKey: String = "",

    @OneToMany(mappedBy = "study", cascade = [CascadeType.ALL], fetch = EAGER)
    @JsonManagedReference("study_questions")
    var questions: List<Question> = emptyList(),

    /** The chapter's main events, in the order they happen */
    @OneToMany(mappedBy = "study", cascade = [CascadeType.ALL], orphanRemoval = true, fetch = EAGER)
    @OrderColumn(name = "position")
    @JsonManagedReference("study_events")
    var events: MutableList<Event> = mutableListOf(),

    /** The two to four key points a summary of the chapter is checked against, in chapter order */
    @OneToMany(mappedBy = "study", cascade = [CascadeType.ALL], orphanRemoval = true, fetch = EAGER)
    @OrderColumn(name = "position")
    @JsonManagedReference("study_points")
    var points: MutableList<KeyPoint> = mutableListOf(),

    /** The model answer: a one-sentence summary of the chapter (older studies hold a longer one) */
    @Column(columnDefinition="TEXT")
    var goldenSummary: String = "",

    /**
     * Which of the chapter's studies this is, from 1: a player who has done every one so far can have the next written,
     * up to [MAX_VERSIONS], each with fresh questions but the same key points. [ORIGINAL] marks a study from before
     * 1.2.4, retired but kept for the players who did it.
     */
    @Column(columnDefinition = "INTEGER NOT NULL DEFAULT 1")
    val version: Int = 1

) : BaseEntity() {

    companion object {
        /** The most studies a chapter can have, a bound on what writing them costs */
        const val MAX_VERSIONS = 10

        /** The version of a chapter's original study, from before 1.2.4: retired, it is read but never taken again */
        const val ORIGINAL = 0
    }
}