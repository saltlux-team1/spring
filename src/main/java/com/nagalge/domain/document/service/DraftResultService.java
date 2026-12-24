package com.nagalge.domain.document.service;

import com.nagalge.domain.document.repository.DraftJobRepository;
import com.nagalge.domain.document.repository.DraftJobRepository.ClaimedDraftJob;
import com.nagalge.domain.document.repository.FollowupJobRepository;
import com.nagalge.domain.document.service.DraftAiClient.DraftAnswer;
import com.nagalge.domain.document.service.DraftJobWorker.DraftRun;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

@Service
@RequiredArgsConstructor
public class DraftResultService {
    private final DraftJobRepository jobs;
    private final FollowupJobRepository followupJobs;
    private final JdbcClient jdbc;

    @Transactional
    public void save(DraftRun run) {
        var job = run.job();
        List<Long> questions = currentQuestions(job);
        var answers = new HashMap<Long, DraftAnswer>();
        if (run.response().answers() == null) throw invalidResponse();
        for (DraftAnswer answer : run.response().answers()) {
            if (answer == null || answers.putIfAbsent(id(answer.questionId()), answer) != null) {
                throw invalidResponse();
            }
        }
        if (!answers.keySet().equals(new HashSet<>(questions))) throw invalidResponse();

        for (long questionId : questions) {
            saveAnswer(job, questionId, answers.get(questionId));
        }
        if (!jobs.markSucceeded(job.id(), job.leaseToken())) throw staleResult();

        // 초안과 함께 저장되거나 함께 취소된다. 빈 필수 항목이 있는지는 보완질문작업을 실행할 때 확인한다.
        followupJobs.enqueueForEmptyItems(job.companyId(), job.handoverId(), job.roundKey());
    }

    private List<Long> currentQuestions(ClaimedDraftJob job) {
        var handover = jdbc.sql("""
                        select h.id from handovers h
                        where h.company_id = :companyId and h.id = :handoverId and h.status = 'drafting'
                        for update
                        """)
                .param("companyId", job.companyId())
                .param("handoverId", job.handoverId())
                .query(Long.class)
                .optional();
        if (handover.isEmpty()) throw staleResult();

        var snapshotQuestions = jdbc.sql("""
                        select question->>'questionId' from jobs j
                        cross join lateral jsonb_array_elements(j.payload->'questions') as question
                        where j.id = :jobId and j.company_id = :companyId and j.handover_id = :handoverId
                          and j.round_key = :roundKey and j.kind = 'draft' and j.status = 'running'
                          and j.lease_token = :leaseToken and j.lease_expires_at > clock_timestamp()
                          and not exists (select 1 from jobs newer where newer.handover_id = j.handover_id
                                          and newer.kind = 'draft' and newer.id > j.id)
                          and not exists (select 1 from work_items w where w.handover_id = j.handover_id)
                        """)
                .param("jobId", job.id())
                .param("companyId", job.companyId())
                .param("handoverId", job.handoverId())
                .param("roundKey", job.roundKey())
                .param("leaseToken", job.leaseToken())
                .query(String.class)
                .list();
        var current = jdbc.sql("""
                        select id from handover_questions
                        where company_id = :companyId and handover_id = :handoverId
                        order by section_order, question_order
                        """)
                .param("companyId", job.companyId())
                .param("handoverId", job.handoverId())
                .query(Long.class)
                .list();
        if (current.isEmpty() || current.size() != snapshotQuestions.size()
                || !new HashSet<>(current).equals(new HashSet<>(snapshotQuestions.stream().map(this::id).toList()))) {
            throw staleResult();
        }
        return current;
    }

    private void saveAnswer(ClaimedDraftJob job, long questionId, DraftAnswer answer) {
        String content = answer.content() == null || answer.content().isBlank() ? "" : answer.content();
        var sources = answer.sourceChunkIds();
        if (sources == null || content.isEmpty() != sources.isEmpty()) throw invalidResponse();

        long itemId = jdbc.sql("""
                        insert into work_items (company_id, handover_id, question_id, draft_content, content, source_type)
                        values (:companyId, :handoverId, :questionId, :content, :content, :sourceType)
                        returning id
                        """)
                .param("companyId", job.companyId())
                .param("handoverId", job.handoverId())
                .param("questionId", questionId)
                .param("content", content)
                .param("sourceType", content.isEmpty() ? null : "material")
                .query(Long.class)
                .single();

        for (long chunkId : sources.stream().map(this::id).distinct().toList()) {
            int inserted = jdbc.sql("""
                            insert into work_item_sources (company_id, handover_id, work_item_id, chunk_id, target)
                            select c.company_id, c.handover_id, :itemId, c.id, 'content'
                            from chunks c
                            join handover_materials m on m.handover_id = c.handover_id and m.id = c.material_id
                            where c.company_id = :companyId and c.handover_id = :handoverId
                              and c.id = :chunkId and m.status = 'succeeded'
                            """)
                    .param("itemId", itemId)
                    .param("companyId", job.companyId())
                    .param("handoverId", job.handoverId())
                    .param("chunkId", chunkId)
                    .update();
            if (inserted != 1) throw staleResult();
        }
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

    private RejectedDraftResult staleResult() {
        return new RejectedDraftResult("DRAFT_RESULT_STALE");
    }

    private RejectedDraftResult invalidResponse() {
        return new RejectedDraftResult("IAPI_004_RESPONSE_INVALID");
    }

    static class RejectedDraftResult extends RuntimeException {
        RejectedDraftResult(String errorCode) {
            super(errorCode);
        }
    }
}
