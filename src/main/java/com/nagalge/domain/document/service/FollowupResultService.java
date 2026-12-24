package com.nagalge.domain.document.service;

import com.nagalge.domain.document.repository.FollowupItemRepository;
import com.nagalge.domain.document.repository.FollowupItemRepository.Item;
import com.nagalge.domain.document.repository.FollowupJobRepository;
import com.nagalge.domain.document.repository.FollowupJobRepository.ClaimedFollowupJob;
import com.nagalge.domain.document.service.FollowupAiClient.FollowupResult;
import com.nagalge.domain.document.service.FollowupJobWorker.FollowupRun;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class FollowupResultService {
    private final FollowupJobRepository jobs;
    private final FollowupItemRepository items;

    /** AI 응답을 저장하고 작업을 성공으로 마친다. 중간에 실패하면 전부 취소된다. */
    @Transactional
    public void save(FollowupRun run) {
        var job = run.job();
        Map<Long, FollowupResult> results = validResults(run);

        if (!items.lockDrafting(job.companyId(), job.handoverId())) throw staleResult();
        if (job.approvalRequestId() != null && items.findCurrentRejectReason(
                job.companyId(), job.handoverId(), job.approvalRequestId()).isEmpty()) {
            throw staleResult();
        }

        for (Item item : run.targets()) {
            FollowupResult result = results.get(item.id());
            if (result == null) continue; // 근거가 서로 충돌하면 AI가 결과를 생략한다.
            if (!saveResult(job, item, result)) {
                log.info("보완질문 결과를 건너뜀: jobId={}, workItemId={}, action={}",
                        job.id(), item.id(), result.action());
            }
        }
        if (!jobs.markSucceeded(job.id(), job.leaseToken())) throw staleResult();
    }

    /** 그 사이 바뀐 항목은 건너뛰고 false를 돌려준다. 나머지 항목은 계속 저장한다. */
    private boolean saveResult(ClaimedFollowupJob job, Item item, FollowupResult result) {
        if (!items.lockIfUnchanged(job.companyId(), job.handoverId(), item)) return false;
        if (result.action().equals("ask")) {
            items.ask(job.companyId(), job.handoverId(), item, result.question());
            return true;
        }
        // 이미 글이 있는 항목은 채우지 않는다.
        if (!item.isEmpty()) return false;
        List<Long> chunkIds = result.sourceChunkIds().stream().map(this::id).distinct().toList();
        return items.fill(job.companyId(), job.handoverId(), item, result.content(), chunkIds);
    }

    /** 응답 형식을 저장 전에 모두 확인한다. */
    private Map<Long, FollowupResult> validResults(FollowupRun run) {
        if (run.response().results() == null) throw invalidResponse();
        var targetIds = run.targets().stream().map(Item::id).toList();
        var results = new HashMap<Long, FollowupResult>();
        for (FollowupResult result : run.response().results()) {
            if (result == null || result.action() == null) throw invalidResponse();
            boolean valid = switch (result.action()) {
                case "fill" -> hasText(result.content())
                        && result.sourceChunkIds() != null && !result.sourceChunkIds().isEmpty();
                case "ask" -> hasText(result.question());
                default -> false;
            };
            long itemId = id(result.workItemId());
            if (!valid || !targetIds.contains(itemId) || results.put(itemId, result) != null) {
                throw invalidResponse();
            }
            if (result.action().equals("fill")) result.sourceChunkIds().forEach(this::id);
        }
        return results;
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private long id(String value) {
        try {
            long parsed = Long.parseLong(value);
            if (parsed > 0 && Long.toString(parsed).equals(value)) return parsed;
        } catch (NumberFormatException ex) {
            throw invalidResponse();
        }
        throw invalidResponse();
    }

    private RejectedFollowupResult staleResult() {
        return new RejectedFollowupResult("FOLLOWUP_RESULT_STALE");
    }

    private RejectedFollowupResult invalidResponse() {
        return new RejectedFollowupResult("IAPI_005_RESPONSE_INVALID");
    }

    static class RejectedFollowupResult extends RuntimeException {
        RejectedFollowupResult(String errorCode) {
            super(errorCode);
        }
    }
}
