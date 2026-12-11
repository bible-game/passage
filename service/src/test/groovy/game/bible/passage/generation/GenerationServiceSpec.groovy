package game.bible.passage.generation

import com.fasterxml.jackson.databind.ObjectMapper
import game.bible.config.model.domain.BibleConfig.BibleTestamentConfig.BibleDivisionConfig.BibleBookConfig
import game.bible.passage.study.Event
import game.bible.passage.study.KeyPoint
import game.bible.passage.study.Question
import game.bible.passage.study.Study
import kotlin.random.RandomKt
import spock.lang.Specification

/**
 * Unit tests for how {@link GenerationService} picks the daily chapter and builds studies
 * @since 30th October 2026
 */
class GenerationServiceSpec extends Specification {

    def mapper = new ObjectMapper()

    def book(String name, int chapters) {
        mapper.readValue("""{"name": "$name", "chapters": $chapters}""", BibleBookConfig)
    }

    def books = [book("Jude", 1), book("John", 3)]

    def picks(int times, Set<String> recent) {
        (1..times).collect { GenerationService.pick(books, recent) }.collect { "${it.first.name}:${it.second}" }
    }

    def "should key a chapter by book name and chapter"() {
        expect:
        GenerationService.key("John", "3") == "John:3"
    }

    def "should give every chapter the same chance, not every book"() {
        when:
        def counts = picks(400, [] as Set).countBy { it }

        then: "Jude's one chapter is as likely as each of John's three, rather than Jude coming up half the time"
        counts.keySet() == ["Jude:1", "John:1", "John:2", "John:3"] as Set
        counts.values().every { it > 50 && it < 150 }
    }

    def "should not pick a recent chapter"() {
        when:
        def picked = picks(200, ["Jude:1", "John:1"] as Set) as Set

        then:
        picked == ["John:2", "John:3"] as Set
    }

    def "should still pick something if every chapter were recent"() {
        when:
        def picked = picks(50, ["Jude:1", "John:1", "John:2", "John:3"] as Set) as Set

        then:
        !picked.isEmpty()
    }

    def canon = [book("Judges", 21), book("Jude", 1), book("John", 21), book("1 John", 5),
                 book("1 Samuel", 31), book("Song of Solomon", 8)]

    def "should find the chapter a study key names"() {
        when:
        def found = GenerationService.chapterOf(canon, key)

        then:
        found?.first?.name == name
        found?.second == chapter

        where:
        key                   | name              | chapter
        "1Samuel3"            | "1 Samuel"        | 3
        "SongofSolomon2"      | "Song of Solomon" | 2
        "Song of Solomon 2"   | "Song of Solomon" | 2
        "Jude1"               | "Jude"            | 1
        "Judges4"             | "Judges"          | 4
        "John3"               | "John"            | 3
        "1John3"              | "1 John"          | 3
        "john:3"              | "John"            | 3
    }

    def "should find no chapter for an unknown book or a chapter out of range"() {
        expect:
        GenerationService.chapterOf(canon, key) == null

        where:
        key << ["Hezekiah1", "Jude2", "1John0", "John", "Johnny3"]
    }

    def "should number a chapter's verses one per line"() {
        given:
        def verses = mapper.readTree('[{"verse": 1, "text": "In the beginning\\n"}, {"verse": 2, "text": " The earth was formless."}]')

        expect:
        GenerationService.numbered(verses) == "1 In the beginning\n2 The earth was formless."
    }

    def "should refuse a question whose options repeat"() {
        expect:
        GenerationService.resolveCorrect(new Question("Who?", "Moses", "Moses", "Aaron", "Moses", "3")) == null
    }

    def "should keep the verses when resolving an answer given as its field name"() {
        when:
        def resolved = GenerationService.resolveCorrect(new Question("Who?", "Moses", "Aaron", "Miriam", "optionTwo", "4-5"))

        then:
        resolved.correct == "Aaron"
        resolved.verses == "4-5"
    }

    def "should shuffle options while keeping the right answer and verses"() {
        given:
        def question = new Question("Who?", "Moses", "Aaron", "Miriam", "Moses", "12")

        when:
        def shuffled = (1..60).collect { GenerationService.shuffle(question, RandomKt.Random(it)) }

        then: "the right answer is among the options, and not always first"
        shuffled.every { [it.optionOne, it.optionTwo, it.optionThree] as Set == ["Moses", "Aaron", "Miriam"] as Set }
        shuffled.every { it.correct == "Moses" && it.verses == "12" && it.content == "Who?" }
        shuffled.collect { it.optionOne }.toSet() == ["Moses", "Aaron", "Miriam"] as Set
    }

    def "should read a study reply in the shape its format asks for"() {
        given:
        def format = GenerationService.studyFormat()
        def reply = '{"questions": [{"content": "Who?", "optionOne": "Moses", "optionTwo": "Aaron", "optionThree": "Miriam", "correct": "Moses", "verses": "1"}], "events": [{"text": "Moses climbs the mountain", "verse": 3}], "summary": "Moses meets God on the mountain.", "points": [{"text": "Moses climbs the mountain", "clue": "Where does Moses go?"}]}'
        def eventType = mapper.typeFactory.constructCollectionType(List, Event)
        def type = mapper.typeFactory.constructCollectionType(List, Question)

        when:
        List<Question> questions = mapper.readerFor(type).readValue(mapper.readTree(reply).path("questions"))

        then:
        format.jsonSchema().strict().get()
        format.jsonSchema().name() == "study"
        questions*.correct == ["Moses"]
        questions*.verses == ["1"]

        when:
        List<Event> events = mapper.readerFor(eventType).readValue(mapper.readTree(reply).path("events"))

        then:
        events*.text == ["Moses climbs the mountain"]
        events*.verse == [3]

        when:
        List<KeyPoint> points = mapper.readerFor(mapper.typeFactory.constructCollectionType(List, KeyPoint)).readValue(mapper.readTree(reply).path("points"))

        then:
        points*.clue == ["Where does Moses go?"]
        format.jsonSchema().schema().get().toString().contains("required=[questions, events, summary, points]")
    }

    def "should still read a stored question that has no verses"() {
        expect:
        mapper.readValue('{"content": "Who?", "optionOne": "a", "optionTwo": "b", "optionThree": "c", "correct": "a"}', Question).verses == null
    }

    def events(Map<String, Integer> byText) {
        byText.collect { text, verse -> new Event(text, verse) }
    }

    def "should put a reply's events in the order they happen"() {
        given:
        def reply = events(["Samuel tells Eli everything": 18, "Samuel lies down in the temple": 3,
                            "Eli tells Samuel how to answer": 9, "The Lord calls Samuel": 4, "Israel knows Samuel is a prophet": 20])

        when:
        def ordered = GenerationService.orderedEvents(reply, 21)

        then:
        ordered*.verse == [3, 4, 9, 18, 20]
        ordered*.text == ["Samuel lies down in the temple", "The Lord calls Samuel", "Eli tells Samuel how to answer",
                          "Samuel tells Eli everything", "Israel knows Samuel is a prophet"]
    }

    def "should refuse events that can't be put in a sure order"() {
        expect:
        GenerationService.orderedEvents(events(reply), 21) == null

        where:
        reason                  | reply
        "too few"               | ["a": 1, "b": 2, "c": 3, "d": 4]
        "too many"              | ["a": 1, "b": 2, "c": 3, "d": 4, "e": 5, "f": 6]
        "two in one verse"      | ["a": 1, "b": 2, "c": 3, "d": 4, "e": 4]
        "a verse past the end"  | ["a": 1, "b": 2, "c": 3, "d": 4, "e": 22]
        "no verse"              | ["a": 0, "b": 2, "c": 3, "d": 4, "e": 5]
        "a blank event"         | ["a": 1, "b": 2, "c": 3, "d": 4, " ": 5]
    }

    def "should ask for four to six events by the chapter's length"() {
        expect:
        GenerationService.eventsFor(verses) == count
        GenerationService.eventsPrompt(verses).contains("exactly $count main events")

        where:
        verses | count
        2      | 4
        12     | 4
        13     | 5
        30     | 5
        31     | 6
        176    | 6
    }

    def "should take as many events as the chapter's length asks for, and no other number"() {
        expect:
        (GenerationService.orderedEvents(events(reply), verses) != null) == accepted

        where:
        verses | reply                                                    | accepted
        10     | ["a": 1, "b": 2, "c": 3, "d": 4]                         | true
        10     | ["a": 1, "b": 2, "c": 3, "d": 4, "e": 5]                 | false
        40     | ["a": 1, "b": 2, "c": 3, "d": 4, "e": 5, "f": 6]         | true
        40     | ["a": 1, "b": 2, "c": 3, "d": 4, "e": 5]                 | false
    }

    def "should refuse two events that read the same"() {
        expect:
        GenerationService.orderedEvents([new Event("Eli sleeps", 1), new Event("eli sleeps ", 2), new Event("c", 3),
                                         new Event("d", 4), new Event("e", 5)], 21) == null
    }

    def points(String... texts) {
        texts.collect { new KeyPoint(it, "A clue for $it?") }
    }

    def "should keep two to four distinct key points, each with a clue"() {
        when:
        def checked = GenerationService.checkedPoints(points(" Naomi loses her family ", "Ruth stays with Naomi", "They reach Bethlehem"))

        then:
        checked*.text == ["Naomi loses her family", "Ruth stays with Naomi", "They reach Bethlehem"]
        GenerationService.checkedPoints(points("Praise the Lord, all nations", "His love endures"))*.text == ["Praise the Lord, all nations", "His love endures"]
        GenerationService.checkedPoints(points("a", "b", "c", "d")).size() == 4
    }

    def "should refuse key points that can't be checked against"() {
        expect:
        GenerationService.checkedPoints(reply) == null

        where:
        reason         | reply
        "too few"      | points("a")
        "too many"     | points("a", "b", "c", "d", "e")
        "a repeat"     | points("a", "b", "A ")
        "a blank"      | points("a", "b", " ")
        "no clue"      | [new KeyPoint("a", "x"), new KeyPoint("b", "x"), new KeyPoint("c", " ")]
    }

    def "should only check a summary of six words or more"() {
        expect:
        GenerationService.checkable(summary) == checkable

        where:
        summary                                  | checkable
        ""                                       | false
        "Ruth stays with Naomi."                 | false
        "  Naomi   loses her family in Moab  "   | true
    }

    def "should tell a later study the earlier questions and events, once each"() {
        given:
        def first = new Study("Ruth1", [], [], [], "", 1)
        first.questions = [new Question("Where does Naomi go?", "Moab", "Bethlehem", "Egypt", "Bethlehem", "6")]
        first.events = [new Event("Naomi loses her family", 5), new Event("Ruth stays with Naomi", 16)]
        def second = new Study("Ruth1", [], [], [], "", 2)
        second.questions = [new Question("Who goes back?", "Orpah", "Ruth", "Boaz", "Orpah", "14")]
        second.events = [new Event("Ruth stays with Naomi", 16)]

        when:
        def prompt = GenerationService.laterPrompt([first, second])

        then:
        prompt.contains("- Where does Naomi go?\n- Who goes back?")
        prompt.contains("- Naomi loses her family\n- Ruth stays with Naomi")
        prompt.count("Ruth stays with Naomi") == 1
        prompt.contains("never the same thing in new words")
    }

    def "should number the key points for the judge and check only a summary's first 50 words"() {
        when:
        def prompt = GenerationService.judgePrompt(points("Naomi loses her family", "Ruth stays"), (1..80).collect { "w$it" }.join("  "))

        then:
        prompt.startsWith("Key points:\n1. Naomi loses her family\n2. Ruth stays\nSummary: w1 w2 ")
        prompt.endsWith(" w50")
    }

    def "should read the points a judge credits as positions from 0, ignoring any it made up"() {
        expect:
        GenerationService.covered(mapper.readTree(reply), 3) == covered

        where:
        reply                              | covered
        '{"covered": [3, 1]}'              | [0, 2]
        '{"covered": [2, 2, 4, 0, "x"]}'   | [1]
        '{"covered": []}'                  | []
        '{}'                               | []
    }

    def "should allow a chapter one study per five verses, from one to ten"() {
        expect:
        GenerationService.studiesFor(verses) == studies

        where:
        verses | studies
        2      | 1
        5      | 1
        6      | 2
        22     | 5
        31     | 7
        50     | 10
        176    | 10
    }
}
