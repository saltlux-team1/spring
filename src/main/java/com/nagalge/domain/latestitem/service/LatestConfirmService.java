package com.nagalge.domain.latestitem.service;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.audit.service.AuditService;
import com.nagalge.domain.document.dto.DraftAiDto.ConfirmedValue;
import com.nagalge.domain.document.dto.DraftAiDto.Question;
import com.nagalge.domain.document.repository.WorkDocumentQueryRepository;
import com.nagalge.domain.document.service.DraftJobWorker.DraftInput;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.knowledge.dto.DraftGraphRound;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.service.DraftGraphJobWorker;
import com.nagalge.domain.knowledge.service.GraphDraftUpdateService.LatestConfirmation;
import com.nagalge.domain.knowledge.service.GraphPersistenceService;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.DraftFact;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.Source;
import com.nagalge.domain.latestitem.dto.LatestItemDto.Confirmed;
import com.nagalge.domain.latestitem.dto.LatestItemDto.Selection;
import com.nagalge.domain.latestitem.repository.LatestConfirmJobRepository;
import com.nagalge.domain.latestitem.repository.LatestItemRepository;
import com.nagalge.domain.latestitem.repository.LatestItemRepository.CandidateDetail;
import com.nagalge.domain.latestitem.repository.LatestItemRepository.LatestItem;
import com.nagalge.domain.latestitem.service.LatestFactMatcher.MatchedFacts;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.response.FieldErrorDetail;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.nagalge.global.exception.ErrorCode.UNSELECTED_ITEMS;
import static com.nagalge.global.exception.ErrorCode.VALIDATION_FAILED;

/** API-028 고른 값을 확정하고 감사 기록과 그래프 반영 작업(JOB-05)을 함께 저장한다 (LATEST-002) */
@Service
@Transactional(propagation = Propagation.MANDATORY)     // 건을 잠그고 권한을 확인한 LatestItemService 안에서만 쓴다
@RequiredArgsConstructor
public class LatestConfirmService {
    private static final String ALREADY_DONE = "already_done";

    private final Sessions sessions;
    private final LatestItemRepository latestItemRepository;
    private final LatestConfirmJobRepository latestConfirmJobRepository;
    private final WorkDocumentQueryRepository workDocumentQueryRepository;
    private final GraphPersistenceService graphPersistenceService;
    private final DraftGraphJobWorker draftGraphJobWorker;
    private final LatestFactMatcher latestFactMatcher;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;

    // 항목 하나에서 고른 후보
    private record Choice(
            LatestItem item,
            List<CandidateDetail> candidates,
            CandidateDetail selected
    ) {
        boolean changed() {
            return !item.status().equals(LatestItemRepository.CONFIRMED) || !selected.confirmed();
        }
    }

    public Confirmed confirm(Handover handover, Member member, List<Selection> selections) {
        long companyId = Long.parseLong(handover.company.id());
        long handoverId = Long.parseLong(handover.id());
        List<LatestItem> items = latestItemRepository.findItems(companyId, handoverId);
        boolean reconfirming = latestConfirmJobRepository.existsConfirmed(companyId, handoverId);

        // 두 창에서 확정하면 늦은 쪽은 고른 값이 달라도 여기서 끝난다. 그래프 작업과 초안을 다시 시작하지 않는다
        boolean allConfirmed = items.stream().allMatch(item -> item.status().equals(LatestItemRepository.CONFIRMED));
        if (reconfirming && allConfirmed) return new Confirmed(0, null, ALREADY_DONE);

        List<Choice> choices = findChoices(companyId, handoverId, items, selections);
        List<Choice> changed = choices.stream().filter(Choice::changed).toList();
        OffsetDateTime now = sessions.now();
        changed.forEach(choice -> latestItemRepository.confirm(
                choice.item().id(), choice.selected().id(), Long.parseLong(member.id()), now));

        UUID roundKey = UUID.randomUUID();
        if (reconfirming) {
            enqueueReconfirm(companyId, handoverId, roundKey, changed, now);
        } else {
            enqueueFirst(companyId, handoverId, roundKey, choices, now);
        }
        // 어떤 값을 골랐는지는 남기지 않는다. 기록에 실패하면 위 저장도 모두 취소된다
        auditService.record(member, handover.company.id(), "edited", handover.id(), "handover", handover.id());

        long jobId = latestConfirmJobRepository.findId(companyId, handoverId, roundKey);

        return new Confirmed(changed.size(), Long.toString(jobId), null);
    }

    // ---- 고른 값 확인 ----

    private List<Choice> findChoices(
            long companyId, long handoverId, List<LatestItem> items, List<Selection> selections) {
        Map<String, String> candidateIdByItem = toCandidateIds(selections);
        Map<Long, List<CandidateDetail>> candidatesByItem = latestItemRepository
                .findCandidateDetails(companyId, handoverId).stream()
                .collect(Collectors.groupingBy(CandidateDetail::itemId));

        var choices = new ArrayList<Choice>();
        var unselectedIds = new ArrayList<String>();
        for (LatestItem item : items) {
            List<CandidateDetail> candidates = candidatesByItem.getOrDefault(item.id(), List.of());
            String candidateId = candidateIdByItem.remove(Long.toString(item.id()));
            findSelected(item, candidates, candidateId).ifPresentOrElse(
                    selected -> choices.add(new Choice(item, candidates, selected)),
                    () -> unselectedIds.add(Long.toString(item.id())));
        }
        // 남은 것은 이 건의 목록에 없는 항목이다
        unselectedIds.addAll(candidateIdByItem.keySet());
        if (!unselectedIds.isEmpty()) throw BusinessException.withItems(UNSELECTED_ITEMS, unselectedIds);

        return choices;
    }

    private static Map<String, String> toCandidateIds(List<Selection> selections) {
        var candidateIdByItem = new HashMap<String, String>();
        for (Selection selection : selections) {
            // 같은 항목을 두 번 보내면 어느 값을 골랐는지 알 수 없다
            if (candidateIdByItem.put(selection.latestItemId(), selection.candidateId()) != null) {
                throw new BusinessException(
                        VALIDATION_FAILED, List.of(new FieldErrorDetail("selections", "invalid_format")));
            }
        }

        return candidateIdByItem;
    }

    // candidateId: 고르지 않았으면 null. 이미 확정한 항목은 보내지 않아도 확정한 값을 그대로 쓴다
    private static Optional<CandidateDetail> findSelected(
            LatestItem item, List<CandidateDetail> candidates, String candidateId) {
        boolean keepsConfirmed = candidateId == null && item.status().equals(LatestItemRepository.CONFIRMED);

        return candidates.stream()
                .filter(candidate -> keepsConfirmed
                        ? candidate.confirmed()
                        : Long.toString(candidate.id()).equals(candidateId))
                .findFirst();
    }

    // ---- 그래프 반영 접수 ----

    // 첫 확정은 그래프에 반영한 뒤 AI 초안(JOB-06)까지 이어지므로 초안에 쓸 문항과 확정한 값도 넘긴다
    private void enqueueFirst(
            long companyId, long handoverId, UUID roundKey, List<Choice> choices, OffsetDateTime now) {
        Map<Choice, MatchedFacts> factsByChoice = findFacts(companyId, handoverId, choices);
        List<LatestConfirmation> confirmations = toConfirmations(choices, factsByChoice, now);
        List<ConfirmedValue> confirmedValues = choices.stream()
                .map(choice -> toConfirmedValue(choice.selected(), factsByChoice.get(choice).selected()))
                .toList();
        var draft = new DraftInput(findQuestions(handoverId), confirmedValues);

        draftGraphJobWorker.enqueue(companyId, handoverId, roundKey, new DraftGraphRound(confirmations, draft));
    }

    // 다시 확정은 작업본을 그대로 두고 바뀐 항목만 반영한다
    private void enqueueReconfirm(
            long companyId, long handoverId, UUID roundKey, List<Choice> changed, OffsetDateTime now) {
        Map<Choice, MatchedFacts> factsByChoice = findFacts(companyId, handoverId, changed);
        var payload = objectMapper.createObjectNode();
        payload.set("confirmations", objectMapper.valueToTree(toConfirmations(changed, factsByChoice, now)));

        latestConfirmJobRepository.enqueueReconfirm(companyId, handoverId, roundKey, payload);
    }

    private Map<Choice, MatchedFacts> findFacts(long companyId, long handoverId, List<Choice> choices) {
        if (choices.isEmpty()) return Map.of();

        List<DraftFact> facts = graphPersistenceService.findDraft(
                new Scope(Long.toString(companyId), Long.toString(handoverId)));

        return choices.stream().collect(Collectors.toMap(
                choice -> choice,
                choice -> latestFactMatcher.match(
                        choice.item().label(), choice.candidates(), choice.selected(), facts)));
    }

    // 늦게 도착한 이전 확정이 새 확정을 덮지 않게 확정한 시각을 버전으로 쓴다
    private static List<LatestConfirmation> toConfirmations(
            List<Choice> choices, Map<Choice, MatchedFacts> factsByChoice, OffsetDateTime now) {
        long savedVersion = now.toInstant().toEpochMilli();

        return choices.stream()
                .map(choice -> new LatestConfirmation(
                        Long.toString(choice.item().id()),
                        savedVersion,
                        factsByChoice.get(choice).selected().factId(),
                        factsByChoice.get(choice).candidateFactIds()))
                .toList();
    }

    private static ConfirmedValue toConfirmedValue(CandidateDetail selected, DraftFact fact) {
        return new ConfirmedValue(
                fact.questionId(),
                selected.value(),
                selected.decidedOn(),
                fact.sources().stream().map(Source::chunkId).toList()
        );
    }

    private List<Question> findQuestions(long handoverId) {
        return workDocumentQueryRepository.findQuestions(handoverId).stream()
                .map(question -> new Question(
                        Long.toString(question.getQuestionId()),
                        question.getSectionName(),
                        question.getQuestionText(),
                        question.getRequired()))
                .toList();
    }
}
