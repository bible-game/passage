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
 * One of the few things (two to four) a good short summary of a chapter covers, with a clue towards it
 * @since 11th December 2026
 */
@Entity
@Table(name = "study_point")
class KeyPoint @JsonCreator constructor(
    @JsonProperty("text") val text: String,
    /** A question that steers the player towards the point without giving it away */
    @JsonProperty("clue") val clue: String
) : BaseEntity() {

    @ManyToOne
    @JoinColumn(name = "study_id", referencedColumnName = "id")
    @JsonBackReference("study_points")
    var study: Study? = null

    constructor() : this("", "")
}
