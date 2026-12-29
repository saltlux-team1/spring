package com.nagalge.domain.document.service;

import com.nagalge.domain.aicall.repository.AiCallRepository;
import com.nagalge.domain.document.dto.DraftAiDto.DraftAnswer;
import com.nagalge.domain.document.dto.DraftAiDto.WrittenDraft;
import com.nagalge.domain.document.entity.WorkItem;
import com.nagalge.domain.document.repository.DraftItemRepository;
import com.nagalge.domain.document.repository.DraftJobRepository;
import com.nagalge.domain.document.repository.DraftJobRepository.ClaimedDraftJob;
import com.nagalge.domain.document.repository.FollowupJobRepository;
import com.nagalge.domain.document.service.DraftJobWorker.DraftRun;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** JOB-06 초안작성작업의 결과 저장. AI 응답을 확인하고 작업본을 만든다 */
@Service
@RequiredArgsConstructor
public class DraftResultService {

    private static final String RESULT_STALE = "DRAFT_RESULT_STALE";
    private static final String RESPONSE_INVALID = "IAPI_004_RESPONSE_INVALID";

    private final DraftJobRepository draftJobRepository;
    private final DraftItemRepository draftItemRepository;
    private final FollowupJobRepository followupJobRepository;
    private final AiCallRepository aiCallRepository;

    /** 문항별 초안과 AI 호출 기록을 저장하고 작업을 성공으로 마친다. 중간에 실패하면 전부 취소된다 */
    @Transactional
    public void save(DraftRun run) {
        ClaimedDraftJob job = run.job();
        // 건을 먼저 잠가야 문항을 확인하고 저장하는 사이에 건 상태가 바뀌지 않는다
        if (!draftItemRepository.lockDrafting(job.companyId(), job.handoverId())) throw staleResult();

        List<Long> questionIds = findUnchangedQuestionIds(job);
        Map<Long, DraftAnswer> answers = toAnswersByQuestion(run.response());
        if (!answers.keySet().equals(new HashSet<>(questionIds))) throw invalidResponse();

        for (Long questionId : questionIds) {
            saveAnswer(job, questionId, answers.get(questionId));
        }
        if (!draftJobRepository.markSucceeded(job.id(), job.leaseToken())) throw staleResult();

        // 초안과 함께 저장되거나 함께 취소된다. 빈 필수 항목이 있는지는 보완질문작업을 실행할 때 확인한다
        followupJobRepository.enqueueForEmptyItems(job.companyId(), job.handoverId(), job.roundKey());
        saveAiCalls(job, run.response());
    }

    // 작업을 등록한 뒤로 문항이 바뀌었으면 AI가 쓴 초안을 쓸 수 없다
    private List<Long> findUnchangedQuestionIds(ClaimedDraftJob job) {
        List<Long> requestedIds = draftJobRepository.findRequestedQuestionIds(job).stream()
                .map(this::parseId)
                .toList();
        List<Long> currentIds = draftItemRepository.findQuestionIds(job.companyId(), job.handoverId());

        boolean unchanged = !currentIds.isEmpty()
                && currentIds.size() == requestedIds.size()
                && new HashSet<>(currentIds).equals(new HashSet<>(requestedIds));
        if (!unchanged) throw staleResult();

        return currentIds;
    }

    private Map<Long, DraftAnswer> toAnswersByQuestion(WrittenDraft response) {
        if (response.answers() == null) throw invalidResponse();

        Map<Long, DraftAnswer> answers = new HashMap<>();
        for (DraftAnswer answer : response.answers()) {
            // 같은 문항의 답이 두 개면 어느 쪽이 맞는지 알 수 없다
            if (answer == null || answers.putIfAbsent(parseId(answer.questionId()), answer) != null) {
                throw invalidResponse();
            }
        }

        return answers;
    }

    private void saveAnswer(ClaimedDraftJob job, long questionId, DraftAnswer answer) {
        String content = answer.content() == null || answer.content().isBlank() ? "" : answer.content();
        List<String> sourceChunkIds = answer.sourceChunkIds();
        // 글이 있으면 출처도 있어야 하고, 글이 없으면 출처도 없어야 한다
        if (sourceChunkIds == null || content.isEmpty() != sourceChunkIds.isEmpty()) throw invalidResponse();

        String sourceType = content.isEmpty() ? null : WorkItem.MATERIAL;
        long itemId = draftItemRepository.createItem(
                job.companyId(), job.handoverId(), questionId, content, sourceType);

        for (Long chunkId : sourceChunkIds.stream().map(this::parseId).distinct().toList()) {
            if (!draftItemRepository.createSource(job.companyId(), job.handoverId(), itemId, chunkId)) {
                throw staleResult();
            }
        }
    }

    private void saveAiCalls(ClaimedDraftJob job, WrittenDraft response) {
        aiCallRepository.save(
                job.companyId(),
                job.handoverId(),
                null,    // 베타봇 대화가 아니다
                response.aiCalls(),
                response.toolCalls());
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

    private RejectedDraftResult staleResult() {
        return new RejectedDraftResult(RESULT_STALE);
    }

    private RejectedDraftResult invalidResponse() {
        return new RejectedDraftResult(RESPONSE_INVALID);
    }

    // 저장을 모두 취소하면서 jobs.error_code에 남길 코드를 스케줄러에 넘긴다. 화면에 나가는 오류가 아니다
    static class RejectedDraftResult extends RuntimeException {
        RejectedDraftResult(String errorCode) {
            super(errorCode);
        }
    }
}
