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

/**
 * Study Model
 * @since 10th July 2025
 */
@Entity
@Table(name = "study")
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
    var goldenSummary: String = ""

) : BaseEntity()