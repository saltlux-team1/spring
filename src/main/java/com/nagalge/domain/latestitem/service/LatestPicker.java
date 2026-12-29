package com.nagalge.domain.latestitem.service;

import com.nagalge.domain.knowledge.service.GraphPersistenceService.DraftFact;
import com.nagalge.domain.latestitem.dto.LatestGroupingDto.Group;
import com.nagalge.domain.latestitem.dto.LatestGroupingDto.Value;
import com.nagalge.domain.latestitem.repository.LatestItemRepository.Candidate;
import com.nagalge.domain.material.exception.MaterialProcessException;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.*;

/** LATEST-001 그래프의 값을 정리하고 날짜를 비교해 최신으로 추천할 값을 고른다. 외부 호출과 저장은 하지 않는다 */
@Component
public class LatestPicker {
    // 날짜가 없는 값은 날짜가 있는 어떤 값보다도 먼저인 것으로 본다
    private static final Comparator<LocalDate> OLDEST_FIRST = Comparator.nullsFirst(Comparator.naturalOrder());

    // chunkId: 화면에 출처로 보여 줄 조각
    public record DatedValue(
            Value value,
            long chunkId
    ) {}

    // candidates: 값이 서로 다른 것만 담는다. 하나뿐이면 자료마다 값이 같다는 뜻이다
    public record PickedItem(
            String label,
            String subject,
            List<Candidate> candidates
    ) {}

    private record ValueKey(
            String item,
            String value,
            Map<String, Object> metadata
    ) {}

    // 여러 자료에 똑같이 적힌 값은 날짜가 가장 늦은 것 하나만 남긴다. AI에 보내는 값이 줄어 빠르고 싸다
    public List<DatedValue> toValues(List<DraftFact> facts) {
        var latestValues = new LinkedHashMap<ValueKey, DatedValue>();
        for (DraftFact fact : facts) {
            DatedValue value = toValue(fact);
            var key = new ValueKey(value.value().item(), value.value().value(), value.value().metadata());
            latestValues.merge(key, value, LatestPicker::later);
        }

        return List.copyOf(latestValues.values());
    }

    private static DatedValue toValue(DraftFact fact) {
        LocalDate decidedOn = fact.decidedOn() == null ? null : LocalDate.parse(fact.decidedOn());
        var value = new Value(fact.factId(), fact.item().strip(), fact.value().strip(), decidedOn, fact.metadata());

        return new DatedValue(value, Long.parseLong(fact.sources().getFirst().chunkId()));
    }

    private static DatedValue later(DatedValue first, DatedValue second) {
        return OLDEST_FIRST.compare(second.value().decidedOn(), first.value().decidedOn()) > 0 ? second : first;
    }

    // AI가 나눈 묶음마다 후보를 만든다. 보낸 값이 한 묶음에 한 번씩 들어 있지 않으면 쓰지 않는다
    public List<PickedItem> pick(List<Group> groups, List<DatedValue> values) {
        var remaining = new HashMap<String, DatedValue>();
        values.forEach(value -> remaining.put(value.value().valueId(), value));

        var items = new ArrayList<PickedItem>();
        for (Group group : groups) {
            items.add(toItem(group, remaining));
        }
        if (!remaining.isEmpty()) throw MaterialProcessException.invalidAiOutput();

        return items;
    }

    private static PickedItem toItem(Group group, Map<String, DatedValue> remaining) {
        boolean valid = group.label() != null && !group.label().isBlank() && group.subject() != null
                && group.valueIds() != null && !group.valueIds().isEmpty();
        if (!valid) throw MaterialProcessException.invalidAiOutput();

        var latestByText = new LinkedHashMap<String, DatedValue>();
        for (String valueId : group.valueIds()) {
            DatedValue value = remaining.remove(valueId);
            if (value == null) throw MaterialProcessException.invalidAiOutput();
            latestByText.merge(value.value().value(), value, LatestPicker::later);
        }

        return new PickedItem(group.label(), group.subject(), toCandidates(latestByText.values()));
    }

    private static List<Candidate> toCandidates(Collection<DatedValue> values) {
        LocalDate proposedDate = findProposedDate(values);

        return values.stream()
                .map(value -> new Candidate(
                        value.chunkId(),
                        value.value().value(),
                        value.value().decidedOn(),
                        proposedDate != null && proposedDate.equals(value.value().decidedOn()),
                        false
                ))
                .toList();
    }

    // 추천할 값의 날짜. 날짜 없는 값이 섞여 있어도 날짜가 있는 값 가운데 가장 늦은 것을 추천한다.
    // 날짜가 하나도 없거나 가장 늦은 날짜의 값이 둘 이상이면 null이고, 추천 없이 사람이 고른다
    private static LocalDate findProposedDate(Collection<DatedValue> values) {
        List<LocalDate> dates = values.stream()
                .map(value -> value.value().decidedOn())
                .filter(Objects::nonNull)
                .sorted(Comparator.reverseOrder())
                .toList();
        if (dates.isEmpty()) return null;

        boolean tied = dates.size() > 1 && dates.get(0).equals(dates.get(1));
        return tied ? null : dates.getFirst();
    }
}
