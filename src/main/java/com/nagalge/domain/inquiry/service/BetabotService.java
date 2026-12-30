package com.nagalge.domain.inquiry.service;

import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.aicall.repository.AiCallRepository;
import com.nagalge.domain.evidence.dto.EvidenceDto.EvidenceKind;
import com.nagalge.domain.evidence.dto.EvidenceDto.EvidenceRef;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.entity.HandoverAccess;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.inquiry.dto.BetaAnswerDto;
import com.nagalge.domain.inquiry.dto.BetaAnswerDto.CreateAnswer;
import com.nagalge.domain.inquiry.dto.BetaAnswerDto.CreatedAnswer;
import com.nagalge.domain.inquiry.dto.BetaAnswerDto.Turn;
import com.nagalge.domain.inquiry.dto.BetabotDto.*;
import com.nagalge.domain.inquiry.entity.BetabotEvidence;
import com.nagalge.domain.inquiry.entity.BetabotMessage;
import com.nagalge.domain.inquiry.repository.BetabotMessageRepository;
import com.nagalge.domain.inquiry.repository.BetabotMessageRepository.InquiryRow;
import com.nagalge.domain.knowledge.service.ApprovedEvidenceService;
import com.nagalge.domain.knowledge.service.ApprovedEvidenceService.ApprovedCandidate;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Limit;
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
@Slf4j
@Service
public class BetabotService {
    private static final int MAX_QUESTION = 1000;   // AI 서버의 beta_question_max_chars 와 같은 값
    private static final int MAX_HISTORY = 6;       // AI 서버에 같이 보내는 앞 질문과 답의 수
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
            TransactionTemplate transactionTemplate
    ) {
        this.sessions = sessions;
        this.handoverRepository = handoverRepository;
        this.betabotMessageRepository = betabotMessageRepository;
        this.approvedEvidenceService = approvedEvidenceService;
        this.aiCallRepository = aiCallRepository;
        this.betaAnswerClient = betaAnswerClient;
        this.transactionTemplate = transactionTemplate;
    }

    /* AI 를 부르기 전에 확인한 내용. 이미 답한 질문이면 saved 만 있고 나머지는 null 이다 */
    private record Ready(
            Answer saved,
            Long companyId,
            Long documentId,
            OffsetDateTime askedAt,
            List<Turn> history
    ) {}

    /** API-044 베타봇 대화 보기. 본인의 대화를 오래된 순으로 돌려준다. AI 장애로 남은 오류는 뺀다 */
    @Transactional(readOnly = true)
    public Messages list(String token, String handoverId) {

        Member member = sessions.currentForRead(token);
        checkPublished(member, handoverId);

        long id = Sessions.parseId(handoverId);
        List<BetabotMessage> messages = betabotMessageRepository.findConversation(
                id,
                Long.valueOf(member.id()),
                BetabotMessage.ERROR
        );

        // 근거와 문의를 답마다 따로 조회하지 않도록 한 번에 읽어 둔다
        Map<Long, Map<EvidenceRef, ApprovedCandidate>> allowedByDocument = findAllowedByDocument(messages);
        Map<Long, Long> inquiryIds = betabotMessageRepository.findInquiries(id).stream()
                .collect(Collectors.toMap(InquiryRow::getMessageId, InquiryRow::getInquiryId));

        List<Message> items = messages.stream()
                .map(message -> toMessage(
                        message,
                        allowedByDocument.getOrDefault(message.getDocumentId(), Map.of()),
                        List.of(),
                        inquiryIds.get(message.getId())
                ))
                .toList();

        return new Messages(items);
    }

    /** API-045 베타봇에 묻기. 같은 질문을 다시 보내면 저장한 답을 돌려준다 */
    public Answer ask(String token, String handoverId, Ask body) {

        // 같은 대화에서는 한 번에 질문 하나만 답한다. 앞 답이 있어야 다음 질문의 맥락이 맞는다
        String conversation = token + ":" + handoverId;
        if (!answering.add(conversation)) throw new BusinessException(ANSWER_IN_PROGRESS);

        try {
            return createAnswer(token, handoverId, body);
        } finally {
            answering.remove(conversation);
        }
    }

    /* 확인, AI 서버 호출, 저장을 차례로 한다. 호출은 오래 걸려서 트랜잭션 밖에 둔다 */
    private Answer createAnswer(String token, String handoverId, Ask body) {
        long startedAt = System.nanoTime();

        Ready ready = transactionTemplate.execute(status -> prepare(token, handoverId, body));
        if (ready.saved() != null) return ready.saved();

        CreatedAnswer response = callAi(token, handoverId, body, ready);
        int responseMs = (int) ((System.nanoTime() - startedAt) / 1_000_000);

        return transactionTemplate.execute(status -> save(token, handoverId, body, ready, response, responseMs));
    }

    /* [확인] 물을 수 있는 건과 질문인지 보고, AI 서버에 보낼 내용을 모은다 */
    private Ready prepare(String token, String handoverId, Ask body) {

        Member member = sessions.current(token);
        Handover handover = checkPublished(member, handoverId);
        checkQuestionLength(body.question());

        // 이미 답한 질문이면 AI 를 다시 부르지 않는다. 오류로 남은 질문은 다시 답한다
        Optional<BetabotMessage> saved = findMessage(member, handoverId, body);
        if (saved.isPresent() && !saved.get().isFailed()) {
            return new Ready(toSavedAnswer(saved.get()), null, null, null, null);
        }

        Long companyId = Long.valueOf(handover.company.id());
        // 답하는 사이 새 승인본이 나와도 질문을 받을 때의 승인본을 끝까지 쓴다
        Long documentId = betabotMessageRepository.findLatestDocumentId(companyId, Sessions.parseId(handoverId))
                .orElseThrow(() -> new BusinessException(NOT_PUBLISHED));
        List<Turn> history = findHistory(member, companyId, Sessions.parseId(handoverId), documentId);

        return new Ready(null, companyId, documentId, sessions.now(), history);
    }

    /* 앞에서 답한 질문과 답 (오래된 순). 근거가 지금 승인본에 없는 답은 보내지 않는다 */
    private List<Turn> findHistory(Member member, Long companyId, long handoverId, Long documentId) {

        List<BetabotMessage> recent = betabotMessageRepository.findRecent(
                handoverId,
                Long.valueOf(member.id()),
                documentId,
                BetabotMessage.ANSWERED,
                Limit.of(MAX_HISTORY)
        );
        if (recent.isEmpty()) return List.of();

        Map<EvidenceRef, ApprovedCandidate> allowed =
                approvedEvidenceService.find(companyId, handoverId, documentId);

        return recent.reversed().stream()
                .filter(message -> hasApprovedSources(message, allowed))
                .map(message -> new Turn(message.getQuestion(), message.getAnswer()))
                .toList();
    }

    /* [AI 서버 호출] 트랜잭션 밖에서 부른다 */
    private CreatedAnswer callAi(String token, String handoverId, Ask body, Ready ready) {
        BetaAnswerDto.Scope scope = new BetaAnswerDto.Scope(ready.companyId().toString(), handoverId);
        CreateAnswer request = new CreateAnswer(scope, body.question(), ready.history());

        try {
            return betaAnswerClient.createAnswer(request, ready.documentId());
        } catch (BusinessException e) {
            // 장애만 기록한다. 끊긴 답 같은 다른 오류는 남기지 않는다
            if (OUTAGES.contains(e.getErrorCode())) saveOutage(token, handoverId, body, ready);
            throw e;
        }
    }

    /* [저장] */
    private Answer save(
            String token,
            String handoverId,
            Ask body,
            Ready ready,
            CreatedAnswer response,
            int responseMs
    ) {
        // 답을 기다리는 사이 건이 끝났거나 권한이 바뀌었을 수 있다
        Member member = sessions.current(token);
        checkPublished(member, handoverId);

        // 그사이 다른 서버가 같은 질문에 먼저 답했으면 그 답을 쓴다
        Optional<BetabotMessage> saved = findMessage(member, handoverId, body);
        if (saved.isPresent() && !saved.get().isFailed()) return toSavedAnswer(saved.get());

        // AI가 돌려준 출처도 질문을 받을 때 선택한 승인본의 근거인지 확인한다.
        Map<EvidenceRef, ApprovedCandidate> allowed = findAllowedForResponse(ready, handoverId, response);
        List<EvidenceRef> sources = approvedRefs(response.evidence(), allowed);
        // 승인본에 없는 근거로 답했으면 지어낸 답일 수 있어 모름으로 바꾼다
        boolean aiAnswered = BetabotMessage.ANSWERED.equals(response.verdict());
        boolean answered = aiAnswered && !sources.isEmpty();
        String result = aiAnswered && !answered ? BetabotMessage.UNKNOWN : response.verdict();

        // AI 장애로 남은 오류가 있으면 그 행을 답으로 바꾼다
        BetabotMessage message = saved.orElseGet(() -> createMessage(member, handoverId, body, ready));
        message.finish(ready.documentId(), ready.askedAt(), result, answered ? response.answer() : null, responseMs);
        Map<EvidenceRef, Integer> evidenceNumbers = answered ? addEvidences(message, sources) : Map.of();

        // AI 호출 기록이 답의 ID 를 참조하므로 답을 먼저 DB 에 넣는다
        betabotMessageRepository.saveAndFlush(message);
        aiCallRepository.save(
                ready.companyId(),
                Sessions.parseId(handoverId),
                message.getId(),
                response.aiCalls(),
                response.toolCalls()
        );

        List<Conflict> conflicts = answered
                ? toConflicts(response.conflicts(), evidenceNumbers, allowed)
                : List.of();

        return toAnswer(message, allowed, conflicts);
    }

    /* 근거에 1부터 번호를 매겨 넣고, 매긴 번호를 돌려준다 */
    private Map<EvidenceRef, Integer> addEvidences(BetabotMessage message, List<EvidenceRef> sources) {
        Map<EvidenceRef, Integer> evidenceNumbers = new HashMap<>();

        for (EvidenceRef source : sources) {
            int evidenceNo = evidenceNumbers.size() + 1;
            evidenceNumbers.put(source, evidenceNo);
            message.addEvidence(evidenceNo, source);
        }

        return evidenceNumbers;
    }

    /* 답에 이미 쓴 근거는 같은 번호를 쓰고, 처음 나온 근거에는 다음 번호를 매긴다 */
    private List<Conflict> toConflicts(
            List<BetaAnswerDto.Conflict> aiConflicts,
            Map<EvidenceRef, Integer> evidenceNumbers,
            Map<EvidenceRef, ApprovedCandidate> allowed
    ) {
        List<Conflict> conflicts = new ArrayList<>();

        for (BetaAnswerDto.Conflict aiConflict : aiConflicts) {
            List<EvidenceRef> sources = approvedRefs(aiConflict.evidence(), allowed);
            if (sources.isEmpty()) continue;

            List<Evidence> evidences = new ArrayList<>();
            for (EvidenceRef source : sources) {
                evidenceNumbers.putIfAbsent(source, evidenceNumbers.size() + 1);
                evidences.add(evidence(evidenceNumbers.get(source), allowed.get(source)));
            }
            conflicts.add(new Conflict(aiConflict.value(), evidences));
        }

        return conflicts;
    }

    /* AI 장애는 오류로만 남긴다. 남기지 못해도 원래 오류를 그대로 돌려준다 */
    private void saveOutage(String token, String handoverId, Ask body, Ready ready) {
        try {
            transactionTemplate.executeWithoutResult(status -> {
                Member member = sessions.current(token);
                checkPublished(member, handoverId);
                if (findMessage(member, handoverId, body).isPresent()) return;

                BetabotMessage message = createMessage(member, handoverId, body, ready);
                message.finish(ready.documentId(), ready.askedAt(), BetabotMessage.ERROR, null, null);
                betabotMessageRepository.save(message);
            });
        } catch (RuntimeException e) {
            // DB 오류 메시지에는 저장하려던 질문이 들어 있을 수 있어 예외 이름만 남긴다
            log.warn("베타봇 오류 기록 실패: 건 {} {}", handoverId, e.getClass().getSimpleName());
        }
    }

    /* 볼 수 있고, 후임자이고, 공개된 건만 돌려준다. 볼 수 없는 건은 있는지도 알리지 않으려고 이 순서로 확인한다 */
    private Handover checkPublished(Member member, String handoverId) {

        Handover handover = handoverRepository.find(handoverId);
        if (handover == null || !handover.isActive(sessions.now())) throw new BusinessException(NOT_FOUND);

        String role = handover.role(member);
        if (role == null) throw new BusinessException(NOT_FOUND);
        if (!role.equals(HandoverAccess.SUCCESSOR)) throw new BusinessException(FORBIDDEN);
        if (handover.approved == null) throw new BusinessException(NOT_PUBLISHED);

        return handover;
    }

    /* 이모지처럼 두 자리를 차지하는 글자도 한 글자로 센다 */
    private void checkQuestionLength(String question) {
        int length = question.codePointCount(0, question.length());

        if (length > MAX_QUESTION) throw new BusinessException(QUESTION_TOO_LONG);
    }

    /* 같은 질문 ID 로 저장한 행. 질문 내용이 다르면 409 */
    private Optional<BetabotMessage> findMessage(Member member, String handoverId, Ask body) {

        Optional<BetabotMessage> message = betabotMessageRepository.findByClientQuestion(
                Sessions.parseId(handoverId),
                Long.valueOf(member.id()),
                body.clientQuestionId()
        );
        if (message.isPresent() && !message.get().getQuestion().equals(body.question())) {
            throw new BusinessException(IDEMPOTENCY_CONFLICT);
        }

        return message;
    }

    /* 아직 답이 없는 새 질문 */
    private BetabotMessage createMessage(Member member, String handoverId, Ask body, Ready ready) {

        return new BetabotMessage(
                ready.companyId(),
                Sessions.parseId(handoverId),
                Long.valueOf(member.id()),
                body.clientQuestionId(),
                body.question()
        );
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

    /* 답마다 쓴 승인본이 다를 수 있다. 같은 승인본은 한 번만 찾는다 */
    private Map<Long, Map<EvidenceRef, ApprovedCandidate>> findAllowedByDocument(List<BetabotMessage> messages) {
        Map<Long, Map<EvidenceRef, ApprovedCandidate>> allowedByDocument = new HashMap<>();

        for (BetabotMessage message : messages) {
            if (hasAnswerWithEvidence(message)) {
                allowedByDocument.computeIfAbsent(message.getDocumentId(), documentId -> findAllowed(message));
            }
        }

        return allowedByDocument;
    }

    /* 이 답을 할 때 쓴 승인본의 근거. 근거가 없는 답이면 찾지 않는다 */
    private Map<EvidenceRef, ApprovedCandidate> findAllowed(BetabotMessage message) {

        if (!hasAnswerWithEvidence(message)) return Map.of();

        return approvedEvidenceService.find(
                message.getCompanyId(),
                message.getHandoverId(),
                message.getDocumentId()
        );
    }

    /* 질문을 받을 때 고른 승인본의 근거. AI 가 근거를 대며 답했을 때만 찾는다 */
    private Map<EvidenceRef, ApprovedCandidate> findAllowedForResponse(
            Ready ready,
            String handoverId,
            CreatedAnswer response
    ) {

        if (!BetabotMessage.ANSWERED.equals(response.verdict()) || response.evidence().isEmpty()) return Map.of();

        return approvedEvidenceService.find(ready.companyId(), Sessions.parseId(handoverId), ready.documentId());
    }

    /* 근거를 대며 답한 질문인지. 모름과 업무 밖에는 근거가 없다 */
    private static boolean hasAnswerWithEvidence(BetabotMessage message) {

        return BetabotMessage.ANSWERED.equals(message.getResult()) && !message.getEvidences().isEmpty();
    }

    /* 다른 값(conflicts)은 저장할 컬럼이 없어 처음 답할 때만 준다 */
    private Answer toSavedAnswer(BetabotMessage message) {

        return toAnswer(message, findAllowed(message), List.of());
    }

    /* 묻기 응답으로 바꾼다. 이 답에서 보낸 문의가 있으면 같이 준다 */
    private Answer toAnswer(
            BetabotMessage message,
            Map<EvidenceRef, ApprovedCandidate> allowed,
            List<Conflict> conflicts
    ) {
        Long inquiryId = betabotMessageRepository.findInquiryId(message.getId()).orElse(null);

        return new Answer(toMessage(message, allowed, conflicts, inquiryId));
    }

    /* 화면에 줄 모양으로 바꾼다. 근거가 승인본에 없으면 답을 숨기고 모름으로 보여준다 */
    private Message toMessage(
            BetabotMessage message,
            Map<EvidenceRef, ApprovedCandidate> allowed,
            List<Conflict> conflicts,
            Long inquiryId
    ) {
        boolean answered = BetabotMessage.ANSWERED.equals(message.getResult());
        boolean answerVisible = answered && hasApprovedSources(message, allowed);

        List<Evidence> evidences = List.of();
        if (answerVisible) {
            evidences = message.getEvidences().stream()
                    .map(evidence -> evidence(evidence.getEvidenceNo(), allowed.get(evidence.reference())))
                    .toList();
        }

        return new Message(
                message.getId().toString(),
                message.getQuestion(),
                answered && !answerVisible ? BetabotMessage.UNKNOWN : message.getResult(),
                answerVisible ? message.getAnswer() : null,
                evidences,
                conflicts,
                message.getAskedAt().withOffsetSameInstant(ZoneOffset.ofHours(9)),
                inquiryId == null ? null : inquiryId.toString()
        );
    }
}
