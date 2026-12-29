package com.nagalge.domain.document.service;

import com.nagalge.domain.document.dto.DraftAiDto.ConfirmedValue;
import com.nagalge.domain.document.dto.DraftAiDto.Question;
import com.nagalge.domain.document.dto.DraftAiDto.Scope;
import com.nagalge.domain.document.dto.DraftAiDto.WriteDraft;
import com.nagalge.domain.document.dto.DraftAiDto.WrittenDraft;
import com.nagalge.domain.document.repository.DraftJobRepository;
import com.nagalge.domain.document.repository.DraftJobRepository.ClaimedDraftJob;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatusCode;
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

/** JOB-06 초안작성작업 실행. 저장은 DraftResultService가 한다 */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "nagalge.ai.draft-enabled", havingValue = "true")
public class DraftJobWorker {

    private static final String INPUT_UNAVAILABLE = "DRAFT_INPUT_UNAVAILABLE";
    private static final String INPUT_INVALID = "DRAFT_INPUT_INVALID";
    private static final String AI_HTTP_PREFIX = "IAPI_004_HTTP_";
    private static final String AI_UNAVAILABLE = "IAPI_004_UNAVAILABLE";
    private static final String AI_RESPONSE_INVALID = "IAPI_004_RESPONSE_INVALID";
    private static final int REQUEST_TIMEOUT = 408;
    private static final int TOO_MANY_REQUESTS = 429;

    private final DraftJobRepository draftJobRepository;
    private final ObjectMapper objectMapper;
    private final DraftAiClient draftAiClient;

    /** 초안작성작업 한 건을 가져와 IAPI-004를 호출하고, 저장에 필요한 실행 정보와 응답을 돌려준다 */
    // AI 응답을 기다리는 동안 DB 연결을 잡지 않게 트랜잭션 밖에서 실행한다
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Optional<DraftRun> runNext(Duration leaseDuration) {
        return draftJobRepository.claimNext(leaseDuration).flatMap(this::run);
    }

    private Optional<DraftRun> run(ClaimedDraftJob job) {
        Optional<String> payload = draftJobRepository.findPayload(job);
        if (payload.isEmpty()) return fail(job, INPUT_UNAVAILABLE, false);

        Optional<DraftInput> input = readInput(payload.get());
        if (input.isEmpty()) return fail(job, INPUT_INVALID, false);

        return writeDraft(job, input.get());
    }

    // 저장된 입력을 읽을 수 없거나 목록이 빠져 있으면 비어 있다
    private Optional<DraftInput> readInput(String payload) {
        try {
            return Optional.ofNullable(objectMapper.readValue(payload, DraftInput.class))
                    .filter(input -> input.questions() != null && input.confirmedValues() != null);
        } catch (JacksonException e) {
            return Optional.empty();
        }
    }

    private Optional<DraftRun> writeDraft(ClaimedDraftJob job, DraftInput input) {
        var scope = new Scope(Long.toString(job.companyId()), Long.toString(job.handoverId()));
        var request = new WriteDraft(scope, input.questions(), input.confirmedValues());
        String traceId = "draft-" + job.id() + "-" + job.attempts();

        try {
            return Optional.of(new DraftRun(job, draftAiClient.writeDraft(request, traceId)));
        } catch (RestClientResponseException e) {
            return fail(job, AI_HTTP_PREFIX + e.getStatusCode().value(), isRetryable(e.getStatusCode()));
        } catch (ResourceAccessException e) {
            return fail(job, AI_UNAVAILABLE, true);
        } catch (RestClientException | IllegalStateException e) {
            return fail(job, AI_RESPONSE_INVALID, false);
        }
    }

    private Optional<DraftRun> fail(ClaimedDraftJob job, String errorCode, boolean retryable) {
        draftJobRepository.recordFailure(job.id(), job.leaseToken(), errorCode, retryable);

        return Optional.empty();
    }

    // 잠시 뒤 다시 부르면 될 수 있는 오류인지
    private static boolean isRetryable(HttpStatusCode status) {
        return status.value() == REQUEST_TIMEOUT
                || status.value() == TOO_MANY_REQUESTS
                || status.is5xxServerError();
    }

    /** 초안작성작업을 등록할 때 해당 처리 회차의 입력으로 저장할 내용이다 */
    public record DraftInput(
            List<Question> questions,
            List<ConfirmedValue> confirmedValues
    ) {}

    /** AI 응답을 받은 작업 */
    public record DraftRun(
            ClaimedDraftJob job,
            WrittenDraft response
    ) {}
}
