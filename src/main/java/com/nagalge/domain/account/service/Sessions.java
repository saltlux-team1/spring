package com.nagalge.domain.account.service;

import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.domain.account.entity.*;
import com.nagalge.domain.account.repository.*;
import com.nagalge.global.exception.BusinessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.*;
import java.util.UUID;
import java.util.Map;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectReader;
import java.util.function.Supplier;

/** 요청한 회원을 찾아 잠그고, 같은 요청 키로 다시 온 요청에는 저장한 응답을 돌려준다 */
@Service
@Transactional
public class Sessions {
    private static final int EXPIRE_INTERVAL_MILLIS = 60_000;

    private final AccountRepository accountRepository;
    private final RequestReplayRepository requestReplayRepository;
    private final ObjectMapper objectMapper;

    public Sessions(
            AccountRepository accountRepository,
            RequestReplayRepository requestReplayRepository,
            ObjectMapper objectMapper) {
        this.accountRepository = accountRepository;
        this.requestReplayRepository = requestReplayRepository;
        this.objectMapper = objectMapper;
    }

    public OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.ofHours(9)).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }

    public static long parseId(String value) {
        try {
            long id = Long.parseLong(value);
            if (id > 0 && Long.toString(id).equals(value)) return id;
        } catch (NumberFormatException ignored) {}
        throw new BusinessException(NOT_FOUND);
    }

    public Member current(String principal) {
        if (principal == null) throw new BusinessException(UNAUTHENTICATED);
        Member member = accountRepository.lockById(Long.valueOf(principal));
        if (member == null) throw new BusinessException(UNAUTHENTICATED);
        return member;
    }

    @Transactional(readOnly = true)
    public Member currentForRead(String principal) {
        if (principal == null) throw new BusinessException(UNAUTHENTICATED);
        return accountRepository.findById(Long.valueOf(principal))
                .orElseThrow(() -> new BusinessException(UNAUTHENTICATED));
    }

    @Scheduled(fixedDelay = EXPIRE_INTERVAL_MILLIS)
    public void expire() {
        requestReplayRepository.deleteByExpiresAtLessThanEqual(now());
    }

    public <T> T once(Member member, String operation, UUID key, Object body, Class<T> type, Supplier<T> work) {
        return execute(member, operation, key, body, objectMapper.readerFor(type), work);
    }

    public Map<String, Object> onceMap(Member member, String operation, UUID key, Object body,
                                       Supplier<Map<String, Object>> work) {
        var reader = objectMapper.readerFor(new TypeReference<Map<String, Object>>() {});
        return execute(member, operation, key, body, reader, work);
    }

    // current에서 잠근 회원 행을 기준으로 같은 계정의 동시 요청을 직렬화한다.
    private <T> T execute(Member member, String operation, UUID key, Object body, ObjectReader reader,
                          Supplier<T> work) {
        if (member.ended()) throw new BusinessException(FORBIDDEN);
        String company = member.company == null ? null : member.company.id();
        String fingerprint = Invitation.digest(objectMapper.writeValueAsString(body));
        RequestReplay saved = requestReplayRepository.findByMemberIdAndApiAndRequestKey(member.id(), operation, key);
        if (saved != null && saved.active(now())) {
            if (!saved.fingerprint().equals(fingerprint)) throw new BusinessException(IDEMPOTENCY_CONFLICT);
            return reader
                    .without(tools.jackson.databind.cfg.DateTimeFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
                    .readValue(objectMapper.readTree(saved.response()).get("body").toString());
        }
        if (saved != null) {
            requestReplayRepository.delete(saved);
            requestReplayRepository.flush();
        }
        T value = work.get();
        String caseId = value instanceof CaseResult result ? result.caseId() : null;
        if (operation.startsWith("direct/")
                || operation.startsWith("declare/")
                || operation.startsWith("material/")) {
            caseId = operation.split("/")[1];
        }
        var ref = objectMapper.createObjectNode();
        ref.put("handoverId", caseId);
        ref.set("body", objectMapper.valueToTree(value));
        requestReplayRepository.save(new RequestReplay(
                company, member.id(), operation, key, fingerprint, objectMapper.writeValueAsString(ref), now()));
        return value;
    }

    public interface CaseResult {
        String caseId();
    }

    public void forgetInvite(String invitationId) {
        requestReplayRepository.deleteByApi("resend/" + invitationId);
    }

    public void forgetCase(String id) {
        requestReplayRepository.deleteByHandoverId(id);
    }
}
