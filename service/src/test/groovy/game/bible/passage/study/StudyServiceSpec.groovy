package game.bible.passage.study

import game.bible.passage.generation.GenerationService
import spock.lang.Specification
import spock.lang.Subject

/**
 * Unit tests for {@link StudyService}
 * @since 11th December 2026
 */
class StudyServiceSpec extends Specification {

    def generator = Mock(GenerationService)
    def repository = Mock(StudyRepository)

    @Subject
    def service = new StudyService(repository, generator, 30)

    def "should return a chapter's retired original, for a player looking back at it"() {
        given:
        def original = new Study('Ruth1', [], [], [], 'Naomi returns', 0)
        1 * repository.findByPassageKeyAndVersion('Ruth1', 0) >> Optional.of(original)

        expect:
        service.retrieveStudy('Ruth1', 0).is(original)
    }

    def "should never write an original a chapter doesn't have"() {
        given:
        1 * repository.findByPassageKeyAndVersion('Ruth1', 0) >> Optional.empty()

        when:
        service.retrieveStudy('Ruth1', 0)

        then:
        thrown(StudyNotFoundException)
        0 * generator._
        0 * repository.save(_)
    }

    def "should write a fresh Study 1 for a chapter whose only study is its original"() {
        given:
        def fresh = new Study('Ruth1', [], [], [], 'Ruth stays with Naomi', 1)
        1 * repository.findByPassageKeyAndVersion('Ruth1', 1) >> Optional.empty()
        1 * generator.study('Ruth1') >> fresh
        1 * repository.save(fresh) >> fresh

        expect:
        service.retrieveStudy('Ruth1', 1).is(fresh)
    }

    def "should list only a chapter's current studies, leaving out its original"() {
        given:
        1 * repository.findVersionsByPassageKey('Ruth1') >> [0, 1, 2]

        expect:
        service.versions('Ruth1') == [1, 2]
    }

    def "should write a later study from the studies since the original"() {
        given:
        def original = new Study('Ruth1', [], [], [], 'old', 0)
        def first = new Study('Ruth1', [], [], [], 'Ruth stays with Naomi', 1)
        def second = new Study('Ruth1', [], [], [], 'Ruth stays with Naomi', 2)
        1 * repository.findAllByPassageKeyOrderByVersion('Ruth1') >> [original, first]
        1 * repository.findByPassageKeyAndVersion('Ruth1', 2) >> Optional.empty()
        1 * repository.findByPassageKeyAndVersion('Ruth1', 1) >> Optional.of(first)
        1 * generator.maxStudies('Ruth1') >> 5
        1 * generator.laterStudy(first, [first], 2) >> second
        1 * repository.save(second) >> second

        expect:
        service.retrieveStudy('Ruth1', 2).is(second)
    }
}
