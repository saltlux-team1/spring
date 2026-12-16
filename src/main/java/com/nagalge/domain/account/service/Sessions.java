package com.nagalge.domain.account.service;

import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.domain.account.entity.*;
import com.nagalge.domain.account.repository.AccountRepository;
import com.nagalge.global.exception.BusinessException;

import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.*;
import java.util.*;
import java.util.function.Supplier;

@Service
public class Sessions {
    private record Session(Member member, OffsetDateTime until) {}

    private record Scope(String account, Member.Company company, String operation, UUID key) {}

    private record Result(Object request, Object response, OffsetDateTime until) {}

    private final Map<String, Session> sessions = new HashMap<>();
    private final Map<Scope, Result> results = new HashMap<>();
    private final AccountRepository accounts;
    private final boolean dev;

    public Sessions(AccountRepository accounts, Environment env) {
        this.accounts = accounts;
        dev = env.matchesProfiles("dev", "local");
    }

    public OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.ofHours(9));
    }

    public Member login(String email, String password) {
        Member m = accounts.find(email);
        if (m == null || !m.matches(password)) throw new BusinessException(INVALID_CREDENTIALS);
        return m;
    }

    public synchronized String open(Member m) {
        String token = Password.token();
        sessions.put(token, new Session(m, now().plusHours(dev ? 24 : 1)));
        return token;
    }

    public synchronized void logout(String token) {
        sessions.remove(token);
    }

    public synchronized Member current(String token) {
        Session s = sessions.get(token);
        if (s == null || !now().isBefore(s.until())) {
            sessions.remove(token);
            throw new BusinessException(UNAUTHENTICATED);
        }
        if (!dev) sessions.put(token, new Session(s.member(), now().plusHours(1)));
        return s.member();
    }

    @Scheduled(fixedDelay = 60000)
    public synchronized void expire() {
        sessions.values().removeIf(s -> !now().isBefore(s.until()));
        results.values().removeIf(r -> !now().isBefore(r.until()));
    }

    // 단일 서버에서 요청 범위 확인과 변경, 성공 응답 저장을 한 번에 수행한다.
    @SuppressWarnings("unchecked")
    public synchronized <T> T once(Member m, String op, UUID key, Object body, Supplier<T> work) {
        if (m.ended()) throw new BusinessException(FORBIDDEN);
        Scope scope = new Scope(m.id, m.company, op, key);
        Result saved = results.get(scope);
        if (saved != null && now().isBefore(saved.until())) {
            if (!Objects.equals(saved.request(), body))
                throw new BusinessException(IDEMPOTENCY_CONFLICT);
            return (T) saved.response();
        }
        T value = work.get();
        results.put(scope, new Result(body, value, now().plusDays(1)));
        return value;
    }

    public interface CaseResult {
        String caseId();
    }

    public synchronized void forgetInvite(String invitationId) {
        results.keySet().removeIf(k -> k.operation().equals("resend/" + invitationId));
    }

    public synchronized void forgetCase(String id) {
        results.entrySet()
                .removeIf(
                        e ->
                                e.getKey().operation().equals("direct/" + id)
                                        || e.getKey().operation().equals("declare/" + id)
                                        || e.getValue().response() instanceof CaseResult result
                                                && id.equals(result.caseId()));
    }
}
