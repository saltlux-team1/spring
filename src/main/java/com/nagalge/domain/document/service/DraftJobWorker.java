package com.nagalge.domain.document.service;

import com.nagalge.domain.document.repository.DraftJobRepository;
import com.nagalge.domain.document.repository.DraftJobRepository.ClaimedDraftJob;
import com.nagalge.domain.document.service.DraftAiClient.ConfirmedValue;
import com.nagalge.domain.document.service.DraftAiClient.DraftRequest;
import com.nagalge.domain.document.service.DraftAiClient.DraftResponse;
import com.nagalge.domain.document.service.DraftAiClient.Question;
import com.nagalge.domain.document.service.DraftAiClient.Scope;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "nagalge.ai.base-url")
public class DraftJobWorker {
    private final DraftJobRepository jobs;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final DraftAiClient ai;

    /** 초안작성작업 한 건을 가져와 IAPI-004를 호출하고, 저장에 필요한 실행 정보와 응답을 돌려준다. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Optional<DraftRun> runNext(Duration leaseDuration, Function<ClaimedDraftJob, String> issueRunScope) {
        return jobs.claimNext(leaseDuration).flatMap(job -> run(job, issueRunScope));
    }

    private Optional<DraftRun> run(ClaimedDraftJob job, Function<ClaimedDraftJob, String> issueRunScope) {
        var payload = jdbc.sql("""
                        select j.payload::text from jobs j
                        join handovers h on h.company_id = j.company_id and h.id = j.handover_id
                        where j.id = :jobId and j.company_id = :companyId and j.handover_id = :handoverId
                          and j.round_key = :roundKey and j.kind = 'draft' and j.status = 'running'
                          and j.lease_token = :leaseToken and j.lease_expires_at > clock_timestamp()
                          and h.status = 'drafting'
                        """)
                .param("jobId", job.id())
                .param("companyId", job.companyId())
                .param("handoverId", job.handoverId())
                .param("roundKey", job.roundKey())
                .param("leaseToken", job.leaseToken())
                .query(String.class)
                .optional();

        if (payload.isEmpty()) {
            jobs.recordFailure(job.id(), job.leaseToken(), "DRAFT_INPUT_UNAVAILABLE", false);
            return Optional.empty();
        }

        DraftInput input;
        try {
            input = json.readValue(payload.get(), DraftInput.class);
        } catch (JacksonException ex) {
            jobs.recordFailure(job.id(), job.leaseToken(), "DRAFT_INPUT_INVALID", false);
            return Optional.empty();
        }
        if (input == null || input.questions() == null || input.confirmedValues() == null) {
            jobs.recordFailure(job.id(), job.leaseToken(), "DRAFT_INPUT_INVALID", false);
            return Optional.empty();
        }

        var scope = new Scope(Long.toString(job.companyId()), Long.toString(job.handoverId()));
        var request = new DraftRequest(scope, input.questions(), input.confirmedValues());
        String runScope = issueRunScope.apply(job);
        if (runScope == null || runScope.isBlank()) {
            jobs.recordFailure(job.id(), job.leaseToken(), "DRAFT_RUN_SCOPE_MISSING", false);
            return Optional.empty();
        }

        String traceId = "draft-" + job.id() + "-" + job.attempts();
        try {
            return Optional.of(new DraftRun(job, ai.writeDraft(request, runScope, traceId)));
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            boolean retryable = status == 408 || status == 429 || ex.getStatusCode().is5xxServerError();
            jobs.recordFailure(job.id(), job.leaseToken(), "IAPI_004_HTTP_" + status, retryable);
        } catch (ResourceAccessException ex) {
            jobs.recordFailure(job.id(), job.leaseToken(), "IAPI_004_UNAVAILABLE", true);
        } catch (RestClientException | IllegalStateException ex) {
            jobs.recordFailure(job.id(), job.leaseToken(), "IAPI_004_RESPONSE_INVALID", false);
        }
        return Optional.empty();
    }

    /** 초안작성작업을 등록할 때 해당 처리 회차의 입력으로 저장할 내용이다. */
    public record DraftInput(List<Question> questions, List<ConfirmedValue> confirmedValues) {}

    public record DraftRun(ClaimedDraftJob job, DraftResponse response) {}
}
