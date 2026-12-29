package com.nagalge.domain.latestitem.service;

import com.nagalge.domain.aicall.dto.AiCallDto.AiCall;
import com.nagalge.domain.aicall.repository.AiCallRepository;
import com.nagalge.domain.document.repository.FollowupJobRepository;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.latestitem.repository.LatestItemRepository;
import com.nagalge.domain.latestitem.repository.LatestItemRepository.Candidate;
import com.nagalge.domain.latestitem.repository.LatestItemRepository.LatestItem;
import com.nagalge.domain.latestitem.repository.LatestPickJobRepository;
import com.nagalge.domain.latestitem.repository.LatestPickJobRepository.LatestPickJob;
import com.nagalge.domain.latestitem.service.LatestPicker.PickedItem;
import com.nagalge.domain.material.exception.StoppedException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.*;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/** JOB-04 최신본 고르기의 결과를 저장한다. 저장할 때마다 이 작업의 결과가 아직 필요한지 확인한다 */
@Service
@Transactional
@RequiredArgsConstructor
public class LatestResultService {
    private final HandoverRepository handoverRepository;
    private final LatestPickJobRepository latestPickJobRepository;
    private final LatestItemRepository latestItemRepository;
    private final AiCallRepository aiCallRepository;
    private final FollowupJobRepository followupJobRepository;

    @Value("${nagalge.latest.lease:3m}")
    private Duration lease;

    // 건을 먼저 잠근 뒤 작업을 확인한다. 건 종료와 같은 순서라 서로 기다리지 않는다 (DEC-API-06)
    public void checkCurrent(LatestPickJob job) {
        handoverRepository.lockHandover(job.handoverId());
        boolean current = latestPickJobRepository.renew(job, lease) && latestPickJobRepository.isCurrent(job);
        if (!current) throw new StoppedException();
    }

    public void saveAiCalls(LatestPickJob job, List<AiCall> aiCalls) {
        checkCurrent(job);
        aiCallRepository.save(job.companyId(), job.handoverId(), null, aiCalls, List.of());
    }

    // 목록을 새 결과에 맞추고 작업을 끝낸다. 값이 그대로인 확정은 건드리지 않는다
    public void save(LatestPickJob job, List<PickedItem> pickedItems) {
        checkCurrent(job);

        List<LatestItem> previousItems = new ArrayList<>(
                latestItemRepository.findItems(job.companyId(), job.handoverId()));
        Map<PickedItem, LatestItem> matched = takeMatched(pickedItems, previousItems);

        // 새 결과와 이어지지 않은 항목은 그래프에 값이 남아 있지 않다
        previousItems.forEach(previous -> latestItemRepository.deleteItem(previous.id()));
        for (PickedItem picked : pickedItems) {
            LatestItem previous = matched.get(picked);
            if (previous == null) {
                insert(job, picked);
            } else {
                update(job, previous, picked);
            }
        }

        latestPickJobRepository.succeed(job);
        enqueueFollowup(job);
    }

    // 새 자료에 답이 있을 수 있어 작업본의 빈 항목을 다시 채운다 (ASK-001).
    // 작업본이 없으면 첫 초안이, 다시 확정할 값이 있으면 확정과 그래프 반영이 끝난 뒤에 채운다
    private void enqueueFollowup(LatestPickJob job) {
        boolean ready = latestItemRepository.existsWorkItem(job.handoverId())
                && !latestItemRepository.existsUnconfirmed(job.handoverId());
        if (!ready) return;

        followupJobRepository.enqueueForEmptyItems(job.companyId(), job.handoverId(), UUID.randomUUID());
    }

    // 새 결과마다 이어지는 이전 항목을 찾아 previousItems에서 꺼낸다.
    // 이름이 같은 항목부터 잇는다. 남은 항목은 AI가 이름을 다르게 지었을 수 있어 담긴 값으로 찾는다
    private Map<PickedItem, LatestItem> takeMatched(List<PickedItem> pickedItems, List<LatestItem> previousItems) {
        var matched = new HashMap<PickedItem, LatestItem>();
        for (PickedItem picked : pickedItems) {
            takeSameName(picked, previousItems).ifPresent(previous -> matched.put(picked, previous));
        }
        for (PickedItem picked : pickedItems) {
            if (matched.containsKey(picked)) continue;
            takeSameValue(picked, previousItems).ifPresent(previous -> matched.put(picked, previous));
        }

        return matched;
    }

    private static Optional<LatestItem> takeSameName(PickedItem picked, List<LatestItem> previousItems) {
        Optional<LatestItem> found = previousItems.stream()
                .filter(previous -> previous.label().equals(picked.label())
                        && previous.subject().equals(picked.subject()))
                .findFirst();
        found.ifPresent(previousItems::remove);

        return found;
    }

    private Optional<LatestItem> takeSameValue(PickedItem picked, List<LatestItem> previousItems) {
        Optional<LatestItem> found = previousItems.stream()
                .filter(previous -> hasSameValue(latestItemRepository.findCandidates(previous.id()), picked))
                .findFirst();
        found.ifPresent(previousItems::remove);

        return found;
    }

    // 같은 조각에서 뽑은 같은 값이 하나라도 있는지
    private static boolean hasSameValue(List<Candidate> before, PickedItem picked) {
        for (Candidate candidate : before) {
            boolean found = picked.candidates().stream().anyMatch(after ->
                    after.chunkId() == candidate.chunkId() && after.value().equals(candidate.value()));
            if (found) return true;
        }

        return false;
    }

    private void insert(LatestPickJob job, PickedItem picked) {
        if (picked.candidates().size() < 2) return;

        long itemId = latestItemRepository.insertItem(
                job.companyId(), job.handoverId(), picked.label(), picked.subject());
        insertCandidates(job, itemId, picked.candidates());
    }

    // 항목 이름은 처음 지은 것을 그대로 둔다. 다시 돌릴 때마다 화면의 이름이 바뀌지 않게 한다
    private void update(LatestPickJob job, LatestItem previous, PickedItem picked) {
        List<Candidate> before = latestItemRepository.findCandidates(previous.id());
        if (previous.status().equals(LatestItemRepository.CONFIRMED)) {
            if (isStillConfirmed(before, picked.candidates())) return;
            latestItemRepository.requireReconfirm(previous.id());
        } else if (previous.status().equals(LatestItemRepository.WAITING) && picked.candidates().size() < 2) {
            latestItemRepository.deleteItem(previous.id());
            return;
        }

        // 바뀐 것이 없으면 후보 번호를 유지한다. 화면을 열어 둔 사람이 그대로 확정할 수 있다
        if (new HashSet<>(before).equals(new HashSet<>(picked.candidates()))) return;
        latestItemRepository.deleteCandidates(previous.id());
        insertCandidates(job, previous.id(), picked.candidates());
    }

    // 새로운 값이 없고, 새로 추천하는 값이 확정한 값이나 확정할 때 추천했던 값과 같으면 확정을 유지한다
    private static boolean isStillConfirmed(List<Candidate> before, List<Candidate> after) {
        Optional<String> confirmed = findValue(before, Candidate::confirmed);
        Set<String> valuesBefore = before.stream().map(Candidate::value).collect(Collectors.toSet());
        Set<String> valuesAfter = after.stream().map(Candidate::value).collect(Collectors.toSet());
        if (confirmed.isEmpty() || !valuesAfter.contains(confirmed.get())) return false;
        if (!valuesBefore.containsAll(valuesAfter)) return false;

        Optional<String> proposed = findValue(after, Candidate::proposed);
        return proposed.isEmpty() || proposed.equals(confirmed)
                || proposed.equals(findValue(before, Candidate::proposed));
    }

    private static Optional<String> findValue(
            List<Candidate> candidates, Predicate<Candidate> condition
    ) {
        return candidates.stream().filter(condition).map(Candidate::value).findFirst();
    }

    private void insertCandidates(LatestPickJob job, long itemId, List<Candidate> candidates) {
        for (Candidate candidate : candidates) {
            latestItemRepository.insertCandidate(job.companyId(), job.handoverId(), itemId, candidate);
        }
    }
}
