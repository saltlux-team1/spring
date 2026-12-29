package com.nagalge.domain.latestitem.service;

import com.nagalge.domain.knowledge.dto.GraphExtractionRequest;
import com.nagalge.domain.knowledge.service.GraphPersistenceService;
import com.nagalge.domain.latestitem.dto.LatestGroupingDto.Group;
import com.nagalge.domain.latestitem.dto.LatestGroupingDto.GroupValues;
import com.nagalge.domain.latestitem.dto.LatestGroupingDto.GroupedValues;
import com.nagalge.domain.latestitem.dto.LatestGroupingDto.Scope;
import com.nagalge.domain.latestitem.repository.LatestPickJobRepository;
import com.nagalge.domain.latestitem.repository.LatestPickJobRepository.LatestPickJob;
import com.nagalge.domain.latestitem.service.LatestPicker.DatedValue;
import com.nagalge.domain.material.exception.MaterialProcessException;
import com.nagalge.domain.material.exception.StoppedException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.exceptions.Neo4jException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/** JOB-04 최신본 고르기 (LATEST-001): 그래프의 값을 IAPI-003으로 묶고, 값이 다른 항목을 확정 목록에 올린다 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "nagalge.latest.enabled")
public class LatestPickWorker {
    private static final List<Duration> RETRY_DELAYS = List.of(Duration.ofSeconds(30), Duration.ofMinutes(2));
    private static final String GRAPH_STORE_UNAVAILABLE = "GRAPH_STORE_UNAVAILABLE";
    private static final String INTERNAL = "INTERNAL";

    private final LatestPickJobRepository latestPickJobRepository;
    private final LatestResultService latestResultService;
    private final LatestPicker latestPicker;
    private final LatestGroupingClient latestGroupingClient;
    private final GraphPersistenceService graphPersistenceService;

    @Value("${nagalge.latest.lease:3m}")
    private Duration lease;

    // 작업 하나를 처리한다. 처리할 작업이 없으면 false
    public boolean runNext() {
        Optional<LatestPickJob> job = latestPickJobRepository.claimNext(lease);
        job.ifPresent(this::run);

        return job.isPresent();
    }

    private void run(LatestPickJob job) {
        try {
            if (job.attempts() > LatestPickJobRepository.MAX_ATTEMPTS) {
                throw new MaterialProcessException(MaterialProcessException.INTERRUPTED, false);
            }
            pick(job);
        } catch (StoppedException e) {
            log.info("최신본 고르기를 멈췄어요. 건이 종료됐거나 자료를 더 처리하고 있어요: jobId={}", job.id());
            latestPickJobRepository.stop(job);
        } catch (MaterialProcessException e) {
            failOrRetryLater(job, e.getCode(), e.isRetryable());
        } catch (Neo4jException e) {
            failOrRetryLater(job, GRAPH_STORE_UNAVAILABLE, true);
        } catch (RuntimeException e) {
            // 오류 문구에 자료 내용이 섞일 수 있어 종류만 남긴다
            log.error("최신본 고르기 중 예상하지 못한 오류: jobId={}, {}", job.id(), e.getClass().getName());
            failOrRetryLater(job, INTERNAL, true);
        }
    }

    // 그래프와 AI 서버를 부르는 동안 DB 연결을 잡지 않게 저장만 트랜잭션으로 묶는다
    private void pick(LatestPickJob job) {
        latestResultService.checkCurrent(job);
        var scope = new GraphExtractionRequest.Scope(
                Long.toString(job.companyId()), Long.toString(job.handoverId()));
        List<DatedValue> values = latestPicker.toValues(graphPersistenceService.findDraft(scope));

        List<Group> groups = group(job, values);
        latestResultService.save(job, latestPicker.pick(groups, values));
    }

    // 값이 없으면 AI를 부르지 않고 빈 목록을 만든다
    private List<Group> group(LatestPickJob job, List<DatedValue> values) {
        if (values.isEmpty()) return List.of();

        var scope = new Scope(Long.toString(job.companyId()), Long.toString(job.handoverId()));
        var request = new GroupValues(scope, values.stream().map(DatedValue::value).toList());
        GroupedValues response = latestGroupingClient.group(
                request, "latest-pick-" + job.id() + "-" + job.attempts());

        // 묶음이 잘못 왔어도 비용은 들었으므로 호출 기록을 먼저 남긴다
        latestResultService.saveAiCalls(job, response.aiCalls());

        return response.groups();
    }

    // 일시 오류는 30초, 2분 뒤에 다시 해서 총 3회까지 시도한다
    private void failOrRetryLater(LatestPickJob job, String code, boolean retryable) {
        if (Thread.currentThread().isInterrupted()) {
            release(job);
            return;
        }

        boolean again = retryable && job.attempts() < LatestPickJobRepository.MAX_ATTEMPTS;
        log.warn("최신본 고르기 실패: jobId={}, code={}, {}번째 시도, 다시 시도={}",
                job.id(), code, job.attempts(), again);
        if (again) {
            latestPickJobRepository.retryLater(job, RETRY_DELAYS.get(job.attempts() - 1));
        } else {
            latestPickJobRepository.fail(job, code);
        }
    }

    // 서버를 끄는 중이면 작업을 돌려놓는다. 중단 표시가 있으면 DB에 연결하지 못해 잠깐 지운다
    private void release(LatestPickJob job) {
        Thread.interrupted();
        try {
            latestPickJobRepository.release(job);
        } finally {
            Thread.currentThread().interrupt();
        }
    }
}
