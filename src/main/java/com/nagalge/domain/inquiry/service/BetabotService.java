package com.nagalge.domain.inquiry.service;

import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.inquiry.dto.BetaAnswerDto;
import com.nagalge.domain.inquiry.dto.BetaAnswerDto.Turn;
import com.nagalge.domain.inquiry.dto.BetabotDto.*;
import com.nagalge.domain.inquiry.entity.BetabotEvidence;
import com.nagalge.domain.inquiry.entity.BetabotMessage;
import com.nagalge.domain.inquiry.repository.AiCallRepository;
import com.nagalge.domain.inquiry.repository.BetabotMessageRepository;
import com.nagalge.domain.inquiry.repository.BetabotMessageRepository.InquiryRow;
import com.nagalge.domain.knowledge.dto.EvidenceDto.EvidenceKind;
import com.nagalge.domain.knowledge.dto.EvidenceDto.EvidenceRef;
import com.nagalge.domain.knowledge.service.ApprovedEvidenceService;
import com.nagalge.domain.knowledge.service.ApprovedEvidenceService.ApprovedCandidate;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 베타봇 대화 보기 (API-044)와 묻기 (API-045).
 * 묻기는 AI 답을 기다리는 동안 DB 연결과 회원 행 잠금을 잡고 있지 않도록
 * [확인] - [AI 서버 호출] - [저장]으로 나누고, 확인과 저장만 각각 트랜잭션으로 묶는다.
 */
@Service
public class BetabotService {
    private static final Logger log = LoggerFactory.getLogger(BetabotService.class);
    private static final int MAX_QUESTION = 1000;   // AI 서버의 beta_question_max_chars 와 같은 값
    private static final Set<ErrorCode> OUTAGES =
            EnumSet.of(AI_UNAVAILABLE, AI_PROVIDER_LIMIT, AI_PROVIDER_UNCONFIGURED, AI_TIMEOUT);

    private final Sessions sessions;
    private final HandoverRepository handoverRepository;
    private final BetabotMessageRepository betabotMessageRepository;
    private final ApprovedEvidenceService approvedEvidenceService;
    private final AiCallRepository aiCallRepository;
    private final BetaAnswerClient betaAnswerClient;
    private final TransactionTemplate transactionTemplate;

    // 답하는 중인 대화(질문자와 건). 서버가 여러 대면 다른 서버에서 답하는 중인 것은 알 수 없다
    private final Set<String> answering = ConcurrentHashMap.newKeySet();

    public BetabotService(
            Sessions sessions,
            HandoverRepository handoverRepository,
            BetabotMessageRepository betabotMessageRepository,
            ApprovedEvidenceService approvedEvidenceService,
            AiCallRepository aiCallRepository,
            BetaAnswerClient betaAnswerClient,
            TransactionTemplate transactionTemplate) {
        this.sessions = sessions;
        this.handoverRepository = handoverRepository;
        this.betabotMessageRepository = betabotMessageRepository;
        this.approvedEvidenceService = approvedEvidenceService;
        this.aiCallRepository = aiCallRepository;
        this.betaAnswerClient = betaAnswerClient;
        this.transactionTemplate = transactionTemplate;
    }

    /* AI 를 부르기 전에 확인한 내용. 이미 답한 질문이면 saved 만 있다 */
    private record Ready(
            Answer saved,
            Long companyId,
            Long documentId,
            OffsetDateTime askedAt,
            List<Turn> history
    ) {}

    /* 본인의 대화를 오래된 순으로 돌려준다. AI 장애로 남은 오류는 뺀다 */
    @Transactional
    public Messages list(String token, String handoverId) {

        Member member = sessions.current(token);
        published(member, handoverId);

        Long id = Long.valueOf(handoverId);
        List<BetabotMessage> messages = betabotMessageRepository
                .findByHandoverIdAndMemberIdAndResultNotOrderByAskedAtAscIdAsc(
                        id,
                        Long.valueOf(member.id()),
                        BetabotMessage.ERROR
                );

        // 답마다 쓴 승인본이 다를 수 있다. 같은 승인본은 한 번만 찾는다
        Map<Long, Map<EvidenceRef, ApprovedCandidate>> allowed = new HashMap<>();
        for (BetabotMessage message : messages) {
            if (BetabotMessage.ANSWERED.equals(message.getResult()) && !message.getEvidences().isEmpty())
                allowed.computeIfAbsent(message.getDocumentId(), documentId -> findAllowed(message));
        }

        Map<Long, Long> inquiryIds = betabotMessageRepository.findInquiries(id).stream()
                .collect(Collectors.toMap(InquiryRow::getMessageId, InquiryRow::getInquiryId));

        List<Message> items = messages.stream()
                .map(message -> toMessage(
                        message,
                        allowed.getOrDefault(message.getDocumentId(), Map.of()),
                        List.of(),
                        inquiryIds.get(message.getId())
                ))
                .toList();

        return new Messages(items);
    }

    public Answer ask(String token, String handoverId, Ask body) {

        String conversation = token + ":" + handoverId;

        if (!answering.add(conversation))
            throw new BusinessException(ANSWER_IN_PROGRESS);
        try {
            return answer(token, handoverId, body);
        } finally {
            answering.remove(conversation);
        }
    }

    private Answer answer(String token, String handoverId, Ask body) {
        long start = System.nanoTime();
        Ready ready = transactionTemplate.execute(status -> prepare(token, handoverId, body));
        if (ready.saved() != null) return ready.saved();

        BetaAnswerDto.Response response;
        try {
            response = betaAnswerClient.answer(new BetaAnswerDto.Request(
                    new BetaAnswerDto.Scope(ready.companyId().toString(), handoverId), body.question(), ready.history()),
                    ready.documentId());
        } catch (BusinessException e) {
            if (OUTAGES.contains(e.getErrorCode())) saveOutage(token, handoverId, body, ready);
            throw e;
        }
        int elapsed = (int) ((System.nanoTime() - start) / 1_000_000);

        return transactionTemplate.execute(status -> save(token, handoverId, body, ready, response, elapsed));
    }

    private Ready prepare(String token, String handoverId, Ask body) {
        Member member = sessions.current(token);
        Handover handover = published(member, handoverId);
        if (body.question().codePointCount(0, body.question().length()) > MAX_QUESTION)
            throw new BusinessException(QUESTION_TOO_LONG);

        BetabotMessage old = find(member, handoverId, body);
        if (old != null && !old.failed()) return new Ready(viewSaved(old), null, null, null, null);

        Long companyId = Long.valueOf(handover.company.id());
        Long documentId = betabotMessageRepository.findLatestDocumentId(companyId, Long.valueOf(handoverId));
        if (documentId == null) throw new BusinessException(NOT_PUBLISHED);

        List<BetabotMessage> previous = betabotMessageRepository
                .findTop6ByHandoverIdAndMemberIdAndDocumentIdAndResultOrderByAskedAtDescIdDesc(
                        Long.valueOf(handoverId),
                        Long.valueOf(member.id()),
                        documentId,
                        BetabotMessage.ANSWERED
                );
        List<Turn> history = List.of();

        if (!previous.isEmpty()) {
            var allowed = approvedEvidenceService.find(companyId, Long.parseLong(handoverId), documentId);
            history = previous.reversed().stream()
                    .filter(message -> hasApprovedSources(message, allowed))
                    .map(message -> new Turn(message.getQuestion(), message.getAnswer()))
                    .toList();
        }

        return new Ready(null, companyId, documentId, sessions.now(), history);
    }

    private Answer save(String token, String handoverId, Ask body, Ready ready,
                        BetaAnswerDto.Response response, int elapsed) {
        // 답을 기다리는 사이 건이 끝났거나 권한이 바뀌었을 수 있다
        Member member = sessions.current(token);
        published(member, handoverId);
        BetabotMessage message = find(member, handoverId, body);
        if (message != null && !message.failed()) return viewSaved(message);
        if (message == null) message = newMessage(member, handoverId, body, ready);

        // AI가 돌려준 출처도 질문을 받을 때 선택한 승인본의 근거인지 확인한다.
        boolean proposedAnswer = BetabotMessage.ANSWERED.equals(response.verdict());
        Map<EvidenceRef, ApprovedCandidate> allowed = proposedAnswer && !response.evidence().isEmpty()
                ? approvedEvidenceService.find(ready.companyId(), Long.parseLong(handoverId), ready.documentId()) : Map.of();
        List<EvidenceRef> sources = approvedRefs(response.evidence(), allowed);
        boolean answered = proposedAnswer && !sources.isEmpty();
        String result = !answered && proposedAnswer ? BetabotMessage.UNKNOWN : response.verdict();

        message.finish(ready.documentId(), ready.askedAt(), result, answered ? response.answer() : null, elapsed);
        Map<EvidenceRef, Integer> numbers = new LinkedHashMap<>();
        if (answered) {
            for (var ref : sources) {
                int no = numbers.size() + 1;
                numbers.put(ref, no);
                message.addEvidence(no, ref);
            }
        }
        betabotMessageRepository.saveAndFlush(message);
        aiCallRepository.save(ready.companyId(), Long.valueOf(handoverId), message.getId(), response);

        List<Conflict> conflicts = new ArrayList<>();
        if (answered) {
            for (var conflict : response.conflicts()) {
                var refs = approvedRefs(conflict.evidence(), allowed);
                if (!refs.isEmpty()) {
                    conflicts.add(new Conflict(conflict.value(),
                            refs.stream().map(ref -> evidence(numbers.computeIfAbsent(ref, key -> numbers.size() + 1),
                                    allowed.get(ref))).toList()));
                }
            }
        }
        return view(message, allowed, conflicts);
    }

    /* AI 장애는 오류로만 남긴다. 남기지 못해도 원래 오류를 그대로 돌려준다 */
    private void saveOutage(String token, String handoverId, Ask body, Ready ready) {
        try {
            transactionTemplate.executeWithoutResult(status -> {
                Member member = sessions.current(token);
                published(member, handoverId);
                if (find(member, handoverId, body) != null) return;
                BetabotMessage message = newMessage(member, handoverId, body, ready);
                message.finish(ready.documentId(), ready.askedAt(), BetabotMessage.ERROR, null, null);
                betabotMessageRepository.save(message);
            });
        } catch (RuntimeException e) {
            log.warn("베타봇 오류 기록 실패: 건 {}", handoverId, e);
        }
    }

    /* 볼 수 있고, 후임자이고, 공개된 건만 돌려준다 */
    private Handover published(Member member, String handoverId) {

        Handover handover = handoverRepository.find(handoverId);
        String role = handover == null || !handover.active(sessions.now()) ? null : handover.role(member);

        if (role == null) throw new BusinessException(NOT_FOUND);
        if (!role.equals("successor")) throw new BusinessException(FORBIDDEN);
        if (handover.approved == null) throw new BusinessException(NOT_PUBLISHED);

        return handover;
    }

    private BetabotMessage find(Member member, String handoverId, Ask body) {
        BetabotMessage message = betabotMessageRepository.findByHandoverIdAndMemberIdAndClientQuestionId(
                Long.valueOf(handoverId), Long.valueOf(member.id()), body.clientQuestionId());
        if (message != null && !message.getQuestion().equals(body.question()))
            throw new BusinessException(IDEMPOTENCY_CONFLICT);
        return message;
    }

    private BetabotMessage newMessage(Member member, String handoverId, Ask body, Ready ready) {
        return new BetabotMessage(ready.companyId(), Long.valueOf(handoverId), Long.valueOf(member.id()),
                body.clientQuestionId(), body.question());
    }

    private static List<EvidenceRef> approvedRefs(List<BetaAnswerDto.EvidenceRef> refs,
                                                  Map<EvidenceRef, ApprovedCandidate> allowed) {
        var approved = new LinkedHashSet<EvidenceRef>();
        for (var ref : refs) {
            if (ref == null || ref.id() == null) return List.of();
            EvidenceKind kind;
            if ("chunk".equals(ref.kind())) kind = EvidenceKind.chunk;
            else if ("approved_item".equals(ref.kind())) kind = EvidenceKind.approved_item;
            else return List.of();
            var key = new EvidenceRef(kind, ref.id());
            if (!allowed.containsKey(key)) return List.of();
            approved.add(key);
        }
        return List.copyOf(approved);
    }

    private static Evidence evidence(int no, ApprovedCandidate approved) {
        return new Evidence(no, approved.candidate().evidence().kind().name(), approved.label());
    }

    /* 답을 보여주려면 근거가 모두 그 답의 승인본에 있어야 한다 */
    private static boolean hasApprovedSources(BetabotMessage message, Map<EvidenceRef, ApprovedCandidate> allowed) {
        return !message.getEvidences().isEmpty() && message.getEvidences().stream()
                .map(BetabotEvidence::reference)
                .allMatch(ref -> ref != null && allowed.containsKey(ref));
    }

    /* 이 답을 할 때 쓴 승인본의 근거. 근거가 없는 답이면 찾지 않는다 */
    private Map<EvidenceRef, ApprovedCandidate> findAllowed(BetabotMessage message) {

        if (!BetabotMessage.ANSWERED.equals(message.getResult()) || message.getEvidences().isEmpty())
            return Map.of();

        return approvedEvidenceService.find(
                message.getCompanyId(),
                message.getHandoverId(),
                message.getDocumentId()
        );
    }

    private Answer viewSaved(BetabotMessage message) {
        return view(message, findAllowed(message), List.of());
    }

    /* 다른 값(conflicts)은 저장할 칸이 없어 처음 답할 때만 준다 */
    private Answer view(BetabotMessage message, Map<EvidenceRef, ApprovedCandidate> allowed, List<Conflict> conflicts) {

        Long inquiryId = betabotMessageRepository.findInquiryId(message.getId());

        return new Answer(toMessage(message, allowed, conflicts, inquiryId));
    }

    private Message toMessage(
            BetabotMessage message,
            Map<EvidenceRef, ApprovedCandidate> allowed,
            List<Conflict> conflicts,
            Long inquiryId
    ) {
        boolean answered = BetabotMessage.ANSWERED.equals(message.getResult());
        boolean showAnswer = answered && hasApprovedSources(message, allowed);

        List<Evidence> evidences = !showAnswer ? List.of() : message.getEvidences().stream()
                .map(e -> evidence(e.getEvidenceNo(), allowed.get(e.reference())))
                .toList();

        return new Message(
                message.getId().toString(),
                message.getQuestion(),
                answered && !showAnswer ? BetabotMessage.UNKNOWN : message.getResult(),
                showAnswer ? message.getAnswer() : null,
                evidences,
                conflicts,
                message.getAskedAt().withOffsetSameInstant(ZoneOffset.ofHours(9)),
                inquiryId == null ? null : inquiryId.toString()
        );
    }
}
