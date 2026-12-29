package com.nagalge.domain.document.service;

import com.nagalge.domain.aicall.repository.AiCallRepository;
import com.nagalge.domain.document.dto.FollowupAiDto.FollowupResult;
import com.nagalge.domain.document.dto.FollowupAiDto.PlannedFollowups;
import com.nagalge.domain.document.repository.FollowupItemRepository;
import com.nagalge.domain.document.repository.FollowupItemRepository.Item;
import com.nagalge.domain.document.repository.FollowupJobRepository;
import com.nagalge.domain.document.repository.FollowupJobRepository.ClaimedFollowupJob;
import com.nagalge.domain.document.service.FollowupJobWorker.FollowupRun;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** JOB-07 보완질문작업의 결과 저장. 빈 항목을 채우거나 작성자에게 물을 질문을 만든다 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FollowupResultService {

    private static final String RESULT_STALE = "FOLLOWUP_RESULT_STALE";
    private static final String RESPONSE_INVALID = "IAPI_005_RESPONSE_INVALID";
    private static final String FILL = "fill";
    private static final String ASK = "ask";

    private final FollowupJobRepository followupJobRepository;
    private final FollowupItemRepository followupItemRepository;
    private final AiCallRepository aiCallRepository;

    /** AI 응답과 호출 기록을 저장하고 작업을 성공으로 마친다. 중간에 실패하면 전부 취소된다 */
    @Transactional
    public void save(FollowupRun run) {
        ClaimedFollowupJob job = run.job();
        Map<Long, FollowupResult> results = toResultsByItem(run);
        lockCurrentHandover(job);

        for (Item item : run.targets()) {
            FollowupResult result = results.get(item.id());
            // 근거가 서로 충돌하면 AI가 결과를 생략한다
            if (result == null) continue;

            if (!saveResult(job, item, result)) {
                log.info("보완질문 결과를 건너뜀: jobId={}, workItemId={}, action={}",
                        job.id(), item.id(), result.action());
            }
        }

        if (!followupJobRepository.markSucceeded(job.id(), job.leaseToken())) throw staleResult();
        saveAiCalls(job, run.response());
    }

    // 건을 먼저 잠근 뒤 반려본을 확인해야 저장하는 사이에 새 승인 요청이 끼어들지 않는다
    private void lockCurrentHandover(ClaimedFollowupJob job) {
        if (!followupItemRepository.lockDrafting(job.companyId(), job.handoverId())) throw staleResult();
        if (job.approvalRequestId() == null) return;

        followupItemRepository.findCurrentRejectReason(job.companyId(), job.handoverId(), job.approvalRequestId())
                .orElseThrow(this::staleResult);
    }

    // 그 사이 바뀐 항목은 건너뛰고 false를 돌려준다. 나머지 항목은 계속 저장한다
    private boolean saveResult(ClaimedFollowupJob job, Item item, FollowupResult result) {
        if (!followupItemRepository.lockIfUnchanged(job.companyId(), job.handoverId(), item)) return false;

        if (ASK.equals(result.action())) {
            followupItemRepository.ask(job.companyId(), job.handoverId(), item, result.question());
            return true;
        }

        // 이미 글이 있는 항목은 채우지 않는다
        if (!item.isEmpty()) return false;

        List<Long> chunkIds = result.sourceChunkIds().stream().map(this::parseId).distinct().toList();
        return followupItemRepository.fill(job.companyId(), job.handoverId(), item, result.content(), chunkIds);
    }

    private void saveAiCalls(ClaimedFollowupJob job, PlannedFollowups response) {
        aiCallRepository.save(
                job.companyId(),
                job.handoverId(),
                null,    // 베타봇 대화가 아니다
                response.aiCalls(),
                response.toolCalls());
    }

    // 일부만 저장되지 않게 응답 형식을 저장 전에 모두 확인한다
    private Map<Long, FollowupResult> toResultsByItem(FollowupRun run) {
        if (run.response().results() == null) throw invalidResponse();

        List<Long> targetIds = run.targets().stream().map(Item::id).toList();
        Map<Long, FollowupResult> results = new HashMap<>();
        for (FollowupResult result : run.response().results()) {
            checkResult(result);
            long itemId = parseId(result.workItemId());
            // 보내지 않은 항목이거나 같은 항목의 결과가 두 개면 받지 않는다
            if (!targetIds.contains(itemId) || results.put(itemId, result) != null) throw invalidResponse();
        }

        return results;
    }

    private void checkResult(FollowupResult result) {
        if (result == null || result.action() == null) throw invalidResponse();

        boolean valid = switch (result.action()) {
            case FILL -> hasText(result.content())
                    && result.sourceChunkIds() != null
                    && !result.sourceChunkIds().isEmpty();
            case ASK -> hasText(result.question());
            default -> false;
        };
        if (!valid) throw invalidResponse();

        if (FILL.equals(result.action())) result.sourceChunkIds().forEach(this::parseId);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    // AI가 준 번호가 "007"이나 "-1"처럼 우리가 보낸 모양이 아니면 받지 않는다
    private long parseId(String value) {
        try {
            long parsed = Long.parseLong(value);
            if (parsed > 0 && Long.toString(parsed).equals(value)) return parsed;
        } catch (NumberFormatException e) {
            throw invalidResponse();
        }
        throw invalidResponse();
    }

    private RejectedFollowupResult staleResult() {
        return new RejectedFollowupResult(RESULT_STALE);
    }

    private RejectedFollowupResult invalidResponse() {
        return new RejectedFollowupResult(RESPONSE_INVALID);
    }

    // 저장을 모두 취소하면서 jobs.error_code에 남길 코드를 스케줄러에 넘긴다. 화면에 나가는 오류가 아니다
    static class RejectedFollowupResult extends RuntimeException {
        RejectedFollowupResult(String errorCode) {
            super(errorCode);
        }
    }
}
