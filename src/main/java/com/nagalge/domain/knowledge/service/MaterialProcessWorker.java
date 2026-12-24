package com.nagalge.domain.knowledge.service;

import com.nagalge.domain.knowledge.entity.HandoverMaterial;
import com.nagalge.domain.knowledge.repository.ChunkRepository;
import com.nagalge.domain.knowledge.repository.ChunkRepository.SavedChunk;
import com.nagalge.domain.knowledge.repository.HandoverMaterialRepository;
import com.nagalge.domain.knowledge.repository.MaterialJobRepository;
import com.nagalge.domain.knowledge.repository.MaterialJobRepository.MaterialJob;
import com.nagalge.domain.knowledge.service.ExtractedText.Segment;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.MaterialSource;
import com.nagalge.domain.knowledge.service.MaterialRoundService.StoppedException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;

// JOB-02 자료 처리: 글자 뽑기, 가리기, 조각 나누기, 임베딩, 그래프 추출, 원본 삭제를 차례로 한다
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "nagalge.material.enabled")
public class MaterialProcessWorker {
    private static final int DIMENSION = 3072; // chunks.embedding과 같다
    private static final int BATCH = 50;
    private static final List<Duration> RETRY_DELAYS = List.of(Duration.ofSeconds(30), Duration.ofMinutes(2));

    private final MaterialJobRepository jobs;
    private final MaterialRoundService round;
    private final HandoverMaterialRepository materials;
    private final ChunkRepository chunks;
    private final MaterialStorage storage;
    private final TextExtractor extractor;
    private final PersonalInfoMasker masker;
    private final TextChunker chunker;
    private final EmbeddingClient ai;
    private final ObjectProvider<MaterialGraphExtractor> graph;
    private final OriginalCleaner originals;

    @Value("${nagalge.material.lease:3m}")
    private Duration lease;

    // 파일 하나를 처리한다. 처리할 파일이 없으면 false
    public boolean runNext() {
        Optional<MaterialJob> job = jobs.claimNext(lease);
        job.ifPresent(this::run);
        return job.isPresent();
    }

    private void run(MaterialJob job) {
        try {
            if (job.attempts() > MaterialJobRepository.MAX_ATTEMPTS)
                throw new MaterialProcessException(MaterialProcessException.INTERRUPTED, false);
            process(job);
        } catch (StoppedException e) {
            log.info("자료 처리를 멈췄어요. 건이 종료됐거나 다른 서버가 이어받았어요: materialId={}", job.materialId());
        } catch (CancellationException e) {
            release(job);
        } catch (MaterialProcessException e) {
            finish(job, e.getCode(), e.isRetryable());
        } catch (RuntimeException e) {
            // 오류 문구에 자료 내용이 섞일 수 있어 종류와 위치만 남긴다
            log.error("자료 처리 중 예상하지 못한 오류: materialId={}, {} at {}", job.materialId(), e.getClass().getName(),
                    Arrays.stream(e.getStackTrace()).filter(s -> s.getClassName().startsWith("com.nagalge"))
                            .findFirst().orElse(null));
            finish(job, "INTERNAL", true);
        }
    }

    // 일시 오류는 30초, 2분 뒤에 다시 해서 총 3회까지 시도한다
    private void finish(MaterialJob job, String code, boolean retryable) {
        if (Thread.currentThread().isInterrupted()) {
            release(job);
            return;
        }
        boolean again = retryable && job.attempts() < MaterialJobRepository.MAX_ATTEMPTS;
        log.warn("자료 처리 실패: materialId={}, code={}, {}번째 시도, 다시 시도={}",
                job.materialId(), code, job.attempts(), again);
        try {
            if (again) round.retryLater(job, RETRY_DELAYS.get(job.attempts() - 1));
            else round.fail(job, code);
        } catch (StoppedException e) {
            log.info("실패를 기록하기 전에 건이 종료됐거나 다른 서버가 이어받았어요: materialId={}", job.materialId());
        }
    }

    // 서버를 끄는 중이면 작업을 돌려놓는다. 중단 표시가 있으면 DB에 연결하지 못해 잠깐 지운다
    private void release(MaterialJob job) {
        Thread.interrupted();
        try {
            jobs.release(job);
        } finally {
            Thread.currentThread().interrupt();
        }
    }

    private void process(MaterialJob job) {
        round.stage(job, "extracting");
        HandoverMaterial material = materials.findByIdAndHandoverId(job.materialId(), job.handoverId());
        if (material == null) throw new StoppedException();
        Path file = original(material);
        ExtractedText extracted = extractor.extract(file, material.getFileFormat(), () -> round.renew(job));

        round.stage(job, "masking");
        List<Segment> masked = mask(extracted.segments());

        round.stage(job, "indexing");
        round.saveChunks(job, chunker.split(masked));
        embed(job);

        // 글자가 없는 자료는 조각이 없으므로 그래프도 부르지 않는다
        MaterialGraphExtractor graphExtractor = graph.getIfAvailable();
        if (graphExtractor != null && !masked.isEmpty()) {
            round.stage(job, "graph_extracting");
            var fileDate = extracted.datedAt() != null ? extracted.datedAt() : material.getFileDatedAt();
            graphExtractor.extract(job, new MaterialSource(
                    material.getFileName(), fileDate == null ? null : fileDate.toLocalDate()));
        }
        round.succeed(job, extracted.datedAt(), graphExtractor != null);
        originals.clean(job.materialId());
    }

    private Path original(HandoverMaterial material) {
        Path file = material.getStoragePath() == null ? null : storage.file(material.getStoragePath());
        if (file == null || !Files.isReadable(file))
            throw new MaterialProcessException(MaterialProcessException.STORAGE_UNAVAILABLE, true);
        return file;
    }

    private List<Segment> mask(List<Segment> segments) {
        try {
            return segments.stream().map(masker::mask).toList();
        } catch (RuntimeException | StackOverflowError e) {
            throw new MaterialProcessException(MaterialProcessException.MASKING_FAILED, false);
        }
    }

    // 벡터가 없는 조각만 보낸다. 도중에 실패하면 다음 시도에서 남은 조각부터 이어서 한다
    private void embed(MaterialJob job) {
        String traceId = "material-" + job.id() + "-" + job.attempts();
        List<SavedChunk> batch;
        while (!(batch = chunks.findWithoutEmbedding(job.materialId(), BATCH)).isEmpty()) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            round.renew(job);
            var response = ai.embed(job.companyId(), job.handoverId(),
                    batch.stream().map(c -> new EmbeddingClient.Input(Long.toString(c.id()), c.content())).toList(),
                    traceId);
            round.saveAiCalls(job, response.aiCalls());
            round.saveEmbeddings(job, vectors(batch, response));
        }
    }

    // 보낸 조각마다 3072차원 벡터가 하나씩 왔는지 확인한다
    private static Map<Long, String> vectors(List<SavedChunk> batch, EmbeddingClient.Response response) {
        var vectors = new LinkedHashMap<Long, String>();
        if (response.vectors().size() != batch.size()) throw MaterialProcessException.invalidAiOutput();
        for (int i = 0; i < batch.size(); i++) {
            var given = response.vectors().get(i);
            if (!Long.toString(batch.get(i).id()).equals(given.ref()) || given.vector() == null
                    || given.vector().length != DIMENSION)
                throw MaterialProcessException.invalidAiOutput();
            for (float value : given.vector()) if (!Float.isFinite(value)) throw MaterialProcessException.invalidAiOutput();
            vectors.put(batch.get(i).id(), Arrays.toString(given.vector()));
        }
        return vectors;
    }
}
