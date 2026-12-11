package game.bible.passage.study

import com.fasterxml.jackson.annotation.JsonBackReference
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonProperty
import game.bible.common.model.BaseEntity
import jakarta.persistence.Entity
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.Table

/**
 * A key event belonging to a chapter being studied
 * @since 10th December 2026
 */
@Entity
@Table(name = "study_event")
class Event @JsonCreator constructor(
    @JsonProperty("text") val text:   String,
    @JsonProperty("verse") val verse: Int
) : BaseEntity() {

    @ManyToOne
    @JoinColumn(name = "study_id", referencedColumnName = "id")
    @JsonBackReference("study_events")
    var study: Study? = null

    constructor() : this("", 0)
}
