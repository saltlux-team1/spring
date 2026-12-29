package com.nagalge.domain.document.service;

import com.nagalge.domain.document.dto.FollowupAiDto.EmptyItem;
import com.nagalge.domain.document.dto.FollowupAiDto.FilledItem;
import com.nagalge.domain.document.dto.FollowupAiDto.PlanFollowups;
import com.nagalge.domain.document.dto.FollowupAiDto.PlannedFollowups;
import com.nagalge.domain.document.dto.FollowupAiDto.Scope;
import com.nagalge.domain.document.repository.FollowupItemRepository;
import com.nagalge.domain.document.repository.FollowupItemRepository.Item;
import com.nagalge.domain.document.repository.FollowupJobRepository;
import com.nagalge.domain.document.repository.FollowupJobRepository.ClaimedFollowupJob;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/** JOB-07 보완질문작업 실행. 저장은 FollowupResultService가 한다 */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "nagalge.ai.followup-enabled", havingValue = "true")
public class FollowupJobWorker {

    private static final String INPUT_UNAVAILABLE = "FOLLOWUP_INPUT_UNAVAILABLE";
    private static final String AI_HTTP_PREFIX = "IAPI_005_HTTP_";
    private static final String AI_UNAVAILABLE = "IAPI_005_UNAVAILABLE";
    private static final String AI_RESPONSE_INVALID = "IAPI_005_RESPONSE_INVALID";
    private static final int REQUEST_TIMEOUT = 408;
    private static final int TOO_MANY_REQUESTS = 429;

    private final FollowupJobRepository followupJobRepository;
    private final FollowupItemRepository followupItemRepository;
    private final FollowupAiClient followupAiClient;

    /** 보완질문작업 한 건을 가져와 IAPI-005를 호출하고, 저장에 필요한 항목과 응답을 돌려준다 */
    // AI 응답을 기다리는 동안 DB 연결을 잡지 않게 트랜잭션 밖에서 실행한다
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Optional<FollowupRun> runNext(Duration leaseDuration) {
        return followupJobRepository.claimNext(leaseDuration).flatMap(this::run);
    }

    private Optional<FollowupRun> run(ClaimedFollowupJob job) {
        if (!followupItemRepository.isDrafting(job.companyId(), job.handoverId())) {
            return fail(job, INPUT_UNAVAILABLE, false);
        }

        boolean rejected = job.approvalRequestId() != null;
        String rejectReason = rejected ? findRejectReason(job) : null;
        // 반려 작업인데 사유가 없으면 그 사이 새 승인 요청이 올라온 것이다
        if (rejected && rejectReason == null) return fail(job, INPUT_UNAVAILABLE, false);

        List<Item> targets = findTargets(job, rejected);
        if (targets.isEmpty() && !rejected) {
            followupJobRepository.markSucceeded(job.id(), job.leaseToken());
            return Optional.empty();
        }

        return planFollowups(job, targets, rejectReason);
    }

    // 이 반려본이 가장 최근 승인 요청이 아니면 null
    private String findRejectReason(ClaimedFollowupJob job) {
        return followupItemRepository
                .findCurrentRejectReason(job.companyId(), job.handoverId(), job.approvalRequestId())
                .orElse(null);
    }

    // 빈 필수 항목은 항상 보내고, 이미 쓴 항목은 반려일 때만 보낸다
    private List<Item> findTargets(ClaimedFollowupJob job, boolean rejected) {
        return followupItemRepository.findItems(job.companyId(), job.handoverId()).stream()
                .filter(item -> item.isEmpty() ? item.required() : rejected)
                .toList();
    }

    private Optional<FollowupRun> planFollowups(ClaimedFollowupJob job, List<Item> targets, String rejectReason) {
        PlanFollowups request = toRequest(job, targets, rejectReason);
        String traceId = "followup-" + job.id() + "-" + job.attempts();

        try {
            return Optional.of(new FollowupRun(job, targets, followupAiClient.planFollowups(request, traceId)));
        } catch (RestClientResponseException e) {
            return fail(job, AI_HTTP_PREFIX + e.getStatusCode().value(), isRetryable(e.getStatusCode()));
        } catch (ResourceAccessException e) {
            return fail(job, AI_UNAVAILABLE, true);
        } catch (RestClientException | IllegalStateException e) {
            return fail(job, AI_RESPONSE_INVALID, false);
        }
    }

    private static PlanFollowups toRequest(ClaimedFollowupJob job, List<Item> targets, String rejectReason) {
        List<EmptyItem> emptyItems = targets.stream()
                .filter(Item::isEmpty)
                .map(item -> new EmptyItem(
                        Long.toString(item.id()), Long.toString(item.questionId()), item.name()))
                .toList();
        List<FilledItem> filledItems = targets.stream()
                .filter(item -> !item.isEmpty())
                .map(item -> new FilledItem(
                        Long.toString(item.id()), Long.toString(item.questionId()), item.name(), item.content()))
                .toList();

        return new PlanFollowups(
                new Scope(Long.toString(job.companyId()), Long.toString(job.handoverId())),
                emptyItems,
                rejectReason,
                filledItems);
    }

    private Optional<FollowupRun> fail(ClaimedFollowupJob job, String errorCode, boolean retryable) {
        followupJobRepository.recordFailure(job.id(), job.leaseToken(), errorCode, retryable);

        return Optional.empty();
    }

    // 잠시 뒤 다시 부르면 될 수 있는 오류인지
    private static boolean isRetryable(HttpStatusCode status) {
        return status.value() == REQUEST_TIMEOUT
                || status.value() == TOO_MANY_REQUESTS
                || status.is5xxServerError();
    }

    /** AI 응답을 받은 작업 */
    public record FollowupRun(
            ClaimedFollowupJob job,
            List<Item> targets,             // AI에 보낸 시점의 항목
            PlannedFollowups response
    ) {}
}
