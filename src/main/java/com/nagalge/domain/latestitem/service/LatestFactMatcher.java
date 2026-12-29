package com.nagalge.domain.latestitem.service;

import com.nagalge.domain.knowledge.service.GraphPersistenceService.DraftFact;
import com.nagalge.domain.latestitem.repository.LatestItemRepository.CandidateDetail;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** LATEST-002 확정한 후보가 그래프의 어느 값인지 찾는다. 외부 호출과 저장은 하지 않는다 */
@Component
public class LatestFactMatcher {

    // selected: 확정한 값. candidateFactIds: 확정한 값을 포함해 같은 문항에 속한 후보들
    public record MatchedFacts(
            DraftFact selected,
            List<String> candidateFactIds
    ) {}

    // 후보 테이블에는 그래프의 값 ID가 없어 조각, 값, 날짜로 찾는다.
    // 그래프 반영(JOB-05)은 한 문항의 값만 함께 받으므로 다른 문항에서 뽑은 후보는 뺀다
    public MatchedFacts match(
            String label, List<CandidateDetail> candidates, CandidateDetail selected, List<DraftFact> facts) {
        // 같은 조각에 같은 값이 여러 번 있으면 다른 후보와 문항이 가장 많이 겹치는 것, 그다음 이름이 같은 것을 쓴다
        DraftFact selectedFact = findSameFacts(selected, facts).stream()
                .max(Comparator
                        .comparingLong((DraftFact fact) -> countInQuestion(fact.questionId(), candidates, facts))
                        .thenComparing(fact -> fact.item().equals(label)))
                .orElseThrow(() -> new IllegalStateException("확정한 후보가 그래프에 없습니다. 후보 ID=" + selected.id()));

        List<String> candidateFactIds = candidates.stream()
                .map(candidate -> candidate.id() == selected.id()
                        ? Optional.of(selectedFact)
                        : findInQuestion(candidate, selectedFact.questionId(), label, facts))
                .flatMap(Optional::stream)
                .map(DraftFact::factId)
                .distinct()
                .toList();

        return new MatchedFacts(selectedFact, candidateFactIds);
    }

    private static long countInQuestion(String questionId, List<CandidateDetail> candidates, List<DraftFact> facts) {
        return candidates.stream()
                .filter(candidate -> findSameFacts(candidate, facts).stream()
                        .anyMatch(fact -> fact.questionId().equals(questionId)))
                .count();
    }

    private static Optional<DraftFact> findInQuestion(
            CandidateDetail candidate, String questionId, String label, List<DraftFact> facts) {
        return findSameFacts(candidate, facts).stream()
                .filter(fact -> fact.questionId().equals(questionId))
                .max(Comparator.comparing(fact -> fact.item().equals(label)));
    }

    // 후보는 값의 첫 조각을 출처로 저장한다 (LatestPicker.toValue)
    private static List<DraftFact> findSameFacts(CandidateDetail candidate, List<DraftFact> facts) {
        String chunkId = Long.toString(candidate.chunkId());
        String decidedOn = Objects.toString(candidate.decidedOn(), null);

        return facts.stream()
                .filter(fact -> fact.sources().getFirst().chunkId().equals(chunkId)
                        && fact.value().strip().equals(candidate.value())
                        && Objects.equals(fact.decidedOn(), decidedOn))
                .toList();
    }
}
