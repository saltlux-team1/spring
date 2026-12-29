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

@Service
@Transactional
public class Sessions {
    private final AccountRepository accounts;
    private final RequestReplayRepository results;
    private final ObjectMapper json;

    public Sessions(AccountRepository accounts, RequestReplayRepository results, ObjectMapper json) {
        this.accounts = accounts;
        this.results = results;
        this.json = json;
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
        Member member = accounts.lockById(Long.valueOf(principal));
        if (member == null) throw new BusinessException(UNAUTHENTICATED);
        return member;
    }

    @Transactional(readOnly = true)
    public Member currentForRead(String principal) {
        if (principal == null) throw new BusinessException(UNAUTHENTICATED);
        return accounts.findById(Long.valueOf(principal))
                .orElseThrow(() -> new BusinessException(UNAUTHENTICATED));
    }

    @Scheduled(fixedDelay = 60000)
    public void expire() {
        results.deleteByExpiresAtLessThanEqual(now());
    }

    public <T> T once(Member m, String op, UUID key, Object body, Class<T> type, Supplier<T> work) {
        return execute(m, op, key, body, json.readerFor(type), work);
    }

    public Map<String, Object> onceMap(Member m, String op, UUID key, Object body,
                                       Supplier<Map<String, Object>> work) {
        var reader = json.readerFor(new TypeReference<Map<String, Object>>() {});
        return execute(m, op, key, body, reader, work);
    }

    // current에서 잠근 회원 행을 기준으로 같은 계정의 동시 요청을 직렬화한다.
    private <T> T execute(Member m, String op, UUID key, Object body, ObjectReader reader, Supplier<T> work) {
        if (m.ended()) throw new BusinessException(FORBIDDEN);
        String company = m.company == null ? null : m.company.id();
        String fingerprint = Invitation.digest(json.writeValueAsString(body));
        RequestReplay saved = results.findByMemberIdAndApiAndRequestKey(m.id(), op, key);
        if (saved != null && saved.active(now())) {
            if (!saved.fingerprint().equals(fingerprint)) throw new BusinessException(IDEMPOTENCY_CONFLICT);
            return reader
                    .without(tools.jackson.databind.cfg.DateTimeFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
                    .readValue(json.readTree(saved.response()).get("body").toString());
        }
        if (saved != null) {
            results.delete(saved);
            results.flush();
        }
        T value = work.get();
        String caseId = value instanceof CaseResult result ? result.caseId() : null;
        if (op.startsWith("direct/") || op.startsWith("declare/") || op.startsWith("material/")) caseId = op.split("/")[1];
        var ref = json.createObjectNode();
        ref.put("handoverId", caseId);
        ref.set("body", json.valueToTree(value));
        results.save(new RequestReplay(company, m.id(), op, key, fingerprint, json.writeValueAsString(ref), now()));
        return value;
    }

    public interface CaseResult {
        String caseId();
    }

    public void forgetInvite(String invitationId) {
        results.deleteByApi("resend/" + invitationId);
    }

    public void forgetCase(String id) {
        results.deleteByHandoverId(id);
    }
}
