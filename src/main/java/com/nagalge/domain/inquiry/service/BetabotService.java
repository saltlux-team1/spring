package com.nagalge.domain.inquiry.service;

import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.inquiry.dto.BetaAnswerDto;
import com.nagalge.domain.inquiry.dto.BetaAnswerDto.EvidenceRef;
import com.nagalge.domain.inquiry.dto.BetaAnswerDto.Turn;
import com.nagalge.domain.inquiry.dto.BetabotDto.*;
import com.nagalge.domain.inquiry.entity.BetabotEvidence;
import com.nagalge.domain.inquiry.entity.BetabotMessage;
import com.nagalge.domain.inquiry.repository.AiCallRepository;
import com.nagalge.domain.inquiry.repository.BetabotMessageRepository;
import com.nagalge.domain.inquiry.repository.BetabotMessageRepository.InquiryRow;
import com.nagalge.domain.knowledge.repository.EvidenceRepository;
import com.nagalge.domain.knowledge.repository.EvidenceRepository.ChunkRow;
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
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
    private final EvidenceRepository evidenceRepository;
    private final AiCallRepository aiCallRepository;
    private final BetaAnswerClient betaAnswerClient;
    private final TransactionTemplate transactionTemplate;

    // 답하는 중인 대화(질문자와 건). 서버가 여러 대면 다른 서버에서 답하는 중인 것은 알 수 없다
    private final Set<String> answering = ConcurrentHashMap.newKeySet();

    public BetabotService(
            Sessions sessions,
            HandoverRepository handoverRepository,
            BetabotMessageRepository betabotMessageRepository,
            EvidenceRepository evidenceRepository,
            AiCallRepository aiCallRepository,
            BetaAnswerClient betaAnswerClient,
            TransactionTemplate transactionTemplate) {
        this.sessions = sessions;
        this.handoverRepository = handoverRepository;
        this.betabotMessageRepository = betabotMessageRepository;
        this.evidenceRepository = evidenceRepository;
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
        Handover handover = published(member, handoverId);

        Long id = Long.valueOf(handoverId);
        List<BetabotMessage> messages = betabotMessageRepository
                .findByHandoverIdAndMemberIdAndResultNotOrderByAskedAtAscIdAsc(
                        id,
                        Long.valueOf(member.id()),
                        BetabotMessage.ERROR
                );

        Map<Long, ChunkRow> chunks = findChunks(
                Long.valueOf(handover.company.id()),
                id,
                messages.stream().flatMap(this::chunkIds).collect(Collectors.toSet())
        );
        Map<Long, Long> inquiryIds = betabotMessageRepository.findInquiries(id).stream()
                .collect(Collectors.toMap(InquiryRow::getMessageId, InquiryRow::getInquiryId));

        List<Message> items = messages.stream()
                .map(message -> toMessage(message, chunks, List.of(), inquiryIds.get(message.getId())))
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
        if (old != null && !old.failed()) return new Ready(view(old, List.of()), null, null, null, null);

        Long companyId = Long.valueOf(handover.company.id());
        Long documentId = betabotMessageRepository.findLatestDocumentId(companyId, Long.valueOf(handoverId));
        if (documentId == null) throw new BusinessException(NOT_PUBLISHED);

        List<Turn> history = betabotMessageRepository
                .findTop6ByHandoverIdAndMemberIdAndResultOrderByAskedAtDescIdDesc(
                        Long.valueOf(handoverId), Long.valueOf(member.id()), BetabotMessage.ANSWERED)
                .reversed().stream()
                .map(m -> new Turn(m.getQuestion(), m.getAnswer()))
                .toList();

        return new Ready(null, companyId, documentId, sessions.now(), history);
    }

    private Answer save(String token, String handoverId, Ask body, Ready ready,
                        BetaAnswerDto.Response response, int elapsed) {
        // 답을 기다리는 사이 건이 끝났거나 권한이 바뀌었을 수 있다
        Member member = sessions.current(token);
        published(member, handoverId);
        BetabotMessage message = find(member, handoverId, body);
        if (message != null && !message.failed()) return view(message, List.of());
        if (message == null) message = newMessage(member, handoverId, body, ready);

        // AI 가 준 근거 중 이 건에 실제로 있는 조각만 쓴다. 남은 근거가 없으면 모름으로 바꾼다
        Map<Long, ChunkRow> found = findChunks(ready.companyId(), Long.valueOf(handoverId), Stream.concat(
                response.evidence().stream(), response.conflicts().stream().flatMap(c -> c.evidence().stream())));
        Map<Long, Integer> numbers = new LinkedHashMap<>();
        if (BetabotMessage.ANSWERED.equals(response.verdict())) number(response.evidence(), found, numbers);
        boolean answered = !numbers.isEmpty();
        String result = !answered && BetabotMessage.ANSWERED.equals(response.verdict())
                ? BetabotMessage.UNKNOWN : response.verdict();

        message.finish(ready.documentId(), ready.askedAt(), result, answered ? response.answer() : null, elapsed);
        for (var entry : numbers.entrySet()) message.addEvidence(entry.getValue(), entry.getKey());
        betabotMessageRepository.saveAndFlush(message);
        aiCallRepository.save(ready.companyId(), Long.valueOf(handoverId), message.getId(), response);

        List<Conflict> conflicts = new ArrayList<>();
        if (answered) {
            for (var conflict : response.conflicts()) {
                List<Long> ids = number(conflict.evidence(), found, numbers);
                if (!ids.isEmpty())
                    conflicts.add(new Conflict(conflict.value(),
                            ids.stream().map(id -> evidence(numbers.get(id), found.get(id))).toList()));
            }
        }
        return view(message, conflicts);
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

    /* 확인된 근거에 1부터 번호를 붙인다. 이미 번호가 있는 조각은 그 번호를 쓴다 */
    private List<Long> number(List<EvidenceRef> refs, Map<Long, ChunkRow> found, Map<Long, Integer> numbers) {
        List<Long> ids = chunkIds(refs.stream()).filter(found::containsKey).distinct().toList();
        for (Long id : ids) numbers.putIfAbsent(id, numbers.size() + 1);
        return ids;
    }

    private Stream<Long> chunkIds(Stream<EvidenceRef> refs) {
        return refs.filter(ref -> "chunk".equals(ref.kind()) && ref.id() != null && ref.id().matches("[1-9][0-9]{0,17}"))
                .map(ref -> Long.valueOf(ref.id()));
    }

    private Stream<Long> chunkIds(BetabotMessage message) {
        return message.getEvidences().stream()
                .map(BetabotEvidence::getChunkId)
                .filter(Objects::nonNull);
    }

    private Map<Long, ChunkRow> findChunks(Long companyId, Long handoverId, Stream<EvidenceRef> refs) {
        return findChunks(companyId, handoverId, chunkIds(refs).collect(Collectors.toSet()));
    }

    private Map<Long, ChunkRow> findChunks(Long companyId, Long handoverId, Collection<Long> ids) {
        if (ids.isEmpty()) return Map.of();
        return evidenceRepository.findChunks(companyId, handoverId, ids).stream()
                .collect(Collectors.toMap(ChunkRow::getId, Function.identity()));
    }

    private Evidence evidence(int no, ChunkRow chunk) {
        return new Evidence(no, "chunk", chunk.getFileName() + " > " + chunk.getLocation());
    }

    /* 다른 값(conflicts)은 저장할 칸이 없어 처음 답할 때만 준다 */
    private Answer view(BetabotMessage message, List<Conflict> conflicts) {

        Map<Long, ChunkRow> chunks = findChunks(
                message.getCompanyId(),
                message.getHandoverId(),
                chunkIds(message).toList()
        );
        Long inquiryId = betabotMessageRepository.findInquiryId(message.getId());

        return new Answer(toMessage(message, chunks, conflicts, inquiryId));
    }

    private Message toMessage(
            BetabotMessage message,
            Map<Long, ChunkRow> chunks,
            List<Conflict> conflicts,
            Long inquiryId
    ) {
        List<Evidence> evidences = message.getEvidences().stream()
                .filter(e -> chunks.containsKey(e.getChunkId()))
                .map(e -> evidence(e.getEvidenceNo(), chunks.get(e.getChunkId())))
                .toList();

        return new Message(
                message.getId().toString(),
                message.getQuestion(),
                message.getResult(),
                message.getAnswer(),
                evidences,
                conflicts,
                message.getAskedAt().withOffsetSameInstant(ZoneOffset.ofHours(9)),
                inquiryId == null ? null : inquiryId.toString()
        );
    }
}
