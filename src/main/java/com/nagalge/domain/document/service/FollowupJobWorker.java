package com.nagalge.domain.document.service;

import com.nagalge.domain.document.repository.FollowupItemRepository;
import com.nagalge.domain.document.repository.FollowupItemRepository.Item;
import com.nagalge.domain.document.repository.FollowupJobRepository;
import com.nagalge.domain.document.repository.FollowupJobRepository.ClaimedFollowupJob;
import com.nagalge.domain.document.service.FollowupAiClient.EmptyItem;
import com.nagalge.domain.document.service.FollowupAiClient.FilledItem;
import com.nagalge.domain.document.service.FollowupAiClient.FollowupRequest;
import com.nagalge.domain.document.service.FollowupAiClient.FollowupResponse;
import com.nagalge.domain.document.service.FollowupAiClient.Scope;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "nagalge.ai.followup-enabled", havingValue = "true")
public class FollowupJobWorker {
    private final FollowupJobRepository jobs;
    private final FollowupItemRepository items;
    private final FollowupAiClient ai;

    /** 보완질문작업 한 건을 가져와 IAPI-005를 호출하고, 저장에 필요한 항목과 응답을 돌려준다. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Optional<FollowupRun> runNext(Duration leaseDuration) {
        return jobs.claimNext(leaseDuration).flatMap(this::run);
    }

    private Optional<FollowupRun> run(ClaimedFollowupJob job) {
        if (!items.isDrafting(job.companyId(), job.handoverId())) {
            return fail(job, "FOLLOWUP_INPUT_UNAVAILABLE", false);
        }

        boolean rejected = job.approvalRequestId() != null;
        String rejectReason = null;
        if (rejected) {
            var reason = items.findCurrentRejectReason(job.companyId(), job.handoverId(), job.approvalRequestId());
            if (reason.isEmpty()) return fail(job, "FOLLOWUP_INPUT_UNAVAILABLE", false);
            rejectReason = reason.get();
        }

        // 빈 필수 항목은 항상 보내고, 이미 쓴 항목은 반려일 때만 보낸다.
        List<Item> targets = items.findItems(job.companyId(), job.handoverId()).stream()
                .filter(item -> item.isEmpty() ? item.required() : rejected)
                .toList();
        if (targets.isEmpty() && !rejected) {
            jobs.markSucceeded(job.id(), job.leaseToken());
            return Optional.empty();
        }

        var request = new FollowupRequest(
                new Scope(Long.toString(job.companyId()), Long.toString(job.handoverId())),
                targets.stream().filter(Item::isEmpty)
                        .map(item -> new EmptyItem(Long.toString(item.id()), Long.toString(item.questionId()), item.name()))
                        .toList(),
                rejectReason,
                targets.stream().filter(item -> !item.isEmpty())
                        .map(item -> new FilledItem(Long.toString(item.id()), Long.toString(item.questionId()),
                                item.name(), item.content()))
                        .toList());
        String traceId = "followup-" + job.id() + "-" + job.attempts();
        try {
            return Optional.of(new FollowupRun(job, targets, ai.planFollowups(request, traceId)));
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            boolean retryable = status == 408 || status == 429 || ex.getStatusCode().is5xxServerError();
            return fail(job, "IAPI_005_HTTP_" + status, retryable);
        } catch (ResourceAccessException ex) {
            return fail(job, "IAPI_005_UNAVAILABLE", true);
        } catch (RestClientException | IllegalStateException ex) {
            return fail(job, "IAPI_005_RESPONSE_INVALID", false);
        }
    }

    private Optional<FollowupRun> fail(ClaimedFollowupJob job, String errorCode, boolean retryable) {
        jobs.recordFailure(job.id(), job.leaseToken(), errorCode, retryable);
        return Optional.empty();
    }

    /** targets는 AI에 보낸 시점의 항목이다. */
    public record FollowupRun(ClaimedFollowupJob job, List<Item> targets, FollowupResponse response) {}
}
