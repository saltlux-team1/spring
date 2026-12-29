package com.nagalge.domain.material.service;

import com.nagalge.domain.knowledge.entity.Chunk;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.MaterialSource;
import com.nagalge.domain.material.entity.HandoverMaterial;
import com.nagalge.domain.material.exception.MaterialProcessException;
import com.nagalge.domain.material.exception.StoppedException;
import com.nagalge.domain.material.repository.ChunkRepository;
import com.nagalge.domain.material.repository.HandoverMaterialRepository;
import com.nagalge.domain.material.repository.MaterialJobRepository.MaterialJob;
import com.nagalge.domain.material.repository.MaterialJobRepository;
import com.nagalge.domain.material.service.chunk.TextChunker;
import com.nagalge.domain.material.service.masker.PersonalInfoMasker;
import com.nagalge.domain.material.service.parser.ExtractedText.Segment;
import com.nagalge.domain.material.service.parser.ExtractedText;
import com.nagalge.domain.material.service.parser.TextExtractor;
import com.nagalge.domain.material.service.storage.MaterialStorage;
import com.nagalge.domain.material.service.storage.OriginalCleaner;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.CancellationException;

/** JOB-02 자료 처리: 글자 뽑기, 가리기, 조각 나누기, 임베딩, 그래프 추출, 원본 삭제를 차례로 한다 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "nagalge.material.enabled")
public class MaterialProcessWorker {
    private static final int VECTOR_DIMENSION = 3072; // chunks.embedding과 같다
    private static final int BATCH_SIZE = 50;
    private static final List<Duration> RETRY_DELAYS = List.of(Duration.ofSeconds(30), Duration.ofMinutes(2));

    private final MaterialJobRepository materialJobRepository;
    private final MaterialRoundService materialRoundService;
    private final HandoverMaterialRepository handoverMaterialRepository;
    private final ChunkRepository chunkRepository;
    private final MaterialStorage materialStorage;
    private final TextExtractor textExtractor;
    private final PersonalInfoMasker personalInfoMasker;
    private final TextChunker textChunker;
    private final EmbeddingClient embeddingClient;
    private final ObjectProvider<MaterialGraphExtractor> materialGraphExtractors;
    private final OriginalCleaner originalCleaner;

    @Value("${nagalge.material.lease:3m}")
    private Duration lease;

    // 파일 하나를 처리한다. 처리할 파일이 없으면 false
    public boolean runNext() {
        Optional<MaterialJob> job = materialJobRepository.claimNext(lease);
        job.ifPresent(this::run);
        return job.isPresent();
    }

    private void run(MaterialJob job) {
        try {
            if (job.attempts() > MaterialJobRepository.MAX_ATTEMPTS) {
                throw new MaterialProcessException(MaterialProcessException.INTERRUPTED, false);
            }
            runStages(job);
        } catch (StoppedException e) {
            log.info("자료 처리를 멈췄어요. 건이 종료됐거나 다른 서버가 이어받았어요: materialId={}", job.materialId());
        } catch (CancellationException e) {
            release(job);
        } catch (MaterialProcessException e) {
            failOrRetryLater(job, e.getCode(), e.isRetryable());
        } catch (RuntimeException e) {
            // 오류 문구에 자료 내용이 섞일 수 있어 종류와 위치만 남긴다
            log.error("자료 처리 중 예상하지 못한 오류: materialId={}, {} at {}",
                    job.materialId(), e.getClass().getName(), findOwnFrame(e));
            failOrRetryLater(job, "INTERNAL", true);
        }
    }

    // 우리 코드에서 오류가 난 줄. 없으면 null
    private static StackTraceElement findOwnFrame(RuntimeException e) {
        return Arrays.stream(e.getStackTrace())
                .filter(frame -> frame.getClassName().startsWith("com.nagalge"))
                .findFirst()
                .orElse(null);
    }

    // 일시 오류는 30초, 2분 뒤에 다시 해서 총 3회까지 시도한다
    private void failOrRetryLater(MaterialJob job, String code, boolean retryable) {
        if (Thread.currentThread().isInterrupted()) {
            release(job);
            return;
        }
        boolean again = retryable && job.attempts() < MaterialJobRepository.MAX_ATTEMPTS;
        log.warn("자료 처리 실패: materialId={}, code={}, {}번째 시도, 다시 시도={}",
                job.materialId(), code, job.attempts(), again);
        try {
            if (again) {
                materialRoundService.retryLater(job, RETRY_DELAYS.get(job.attempts() - 1));
            } else {
                materialRoundService.fail(job, code);
            }
        } catch (StoppedException e) {
            log.info("실패를 기록하기 전에 건이 종료됐거나 다른 서버가 이어받았어요: materialId={}", job.materialId());
        }
    }

    // 서버를 끄는 중이면 작업을 돌려놓는다. 중단 표시가 있으면 DB에 연결하지 못해 잠깐 지운다
    private void release(MaterialJob job) {
        Thread.interrupted();
        try {
            materialJobRepository.release(job);
        } finally {
            Thread.currentThread().interrupt();
        }
    }

    private void runStages(MaterialJob job) {
        materialRoundService.updateStatus(job, HandoverMaterial.EXTRACTING);
        HandoverMaterial material = handoverMaterialRepository
                .findByIdAndHandoverId(job.materialId(), job.handoverId())
                .orElseThrow(StoppedException::new);
        ExtractedText extracted = textExtractor.extract(
                findOriginal(material), material.getFileFormat(), () -> materialRoundService.renew(job));

        materialRoundService.updateStatus(job, HandoverMaterial.MASKING);
        List<Segment> masked = mask(extracted.segments());

        materialRoundService.updateStatus(job, HandoverMaterial.INDEXING);
        materialRoundService.saveChunks(job, textChunker.split(masked));
        embed(job);

        boolean graphExtracted = extractGraph(job, material, extracted.datedAt(), !masked.isEmpty());
        materialRoundService.succeed(job, extracted.datedAt(), graphExtracted);
        originalCleaner.clean(job.materialId());
    }

    private Path findOriginal(HandoverMaterial material) {
        Path file = material.getStoragePath() == null ? null : materialStorage.file(material.getStoragePath());
        if (file == null || !Files.isReadable(file)) {
            throw MaterialProcessException.storageUnavailable();
        }

        return file;
    }

    private List<Segment> mask(List<Segment> segments) {
        try {
            return segments.stream().map(personalInfoMasker::mask).toList();
        } catch (RuntimeException | StackOverflowError e) {
            throw new MaterialProcessException(MaterialProcessException.MASKING_FAILED, false);
        }
    }

    // 벡터가 없는 조각만 보낸다. 도중에 실패하면 다음 시도에서 남은 조각부터 이어서 한다
    private void embed(MaterialJob job) {
        String traceId = "material-" + job.id() + "-" + job.attempts();
        List<Chunk> batch = chunkRepository.findWithoutEmbedding(job.materialId(), BATCH_SIZE);
        while (!batch.isEmpty()) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            materialRoundService.renew(job);

            List<EmbeddingClient.Input> inputs = batch.stream()
                    .map(chunk -> new EmbeddingClient.Input(chunk.getId().toString(), chunk.getContent()))
                    .toList();
            var response = embeddingClient.embed(job.companyId(), job.handoverId(), inputs, traceId);

            // 벡터가 잘못 왔어도 비용은 들었으므로 호출 기록을 먼저 남긴다
            materialRoundService.saveAiCalls(job, response.aiCalls());
            materialRoundService.saveEmbeddings(job, toVectors(batch, response.vectors()));
            batch = chunkRepository.findWithoutEmbedding(job.materialId(), BATCH_SIZE);
        }
    }

    // 보낸 조각마다 벡터가 하나씩, 보낸 순서대로 왔는지 확인하고 조각 번호와 묶는다
    private static Map<Long, String> toVectors(List<Chunk> batch, List<EmbeddingClient.Vector> received) {
        if (received.size() != batch.size()) throw MaterialProcessException.invalidAiOutput();

        var vectors = new LinkedHashMap<Long, String>();
        for (int i = 0; i < batch.size(); i++) {
            Long chunkId = batch.get(i).getId();
            EmbeddingClient.Vector vector = received.get(i);
            boolean valid = chunkId.toString().equals(vector.ref()) && isValid(vector.vector());
            if (!valid) throw MaterialProcessException.invalidAiOutput();
            vectors.put(chunkId, Arrays.toString(vector.vector()));
        }

        return vectors;
    }

    private static boolean isValid(float[] vector) {
        if (vector == null || vector.length != VECTOR_DIMENSION) return false;
        for (float value : vector) {
            if (!Float.isFinite(value)) return false;
        }

        return true;
    }

    // 그래프 추출이 꺼져 있으면 false. 글자가 없는 자료는 조각이 없어 부르지 않지만 끝난 것으로 본다
    private boolean extractGraph(MaterialJob job, HandoverMaterial material, OffsetDateTime datedAt, boolean hasText) {
        MaterialGraphExtractor materialGraphExtractor = materialGraphExtractors.getIfAvailable();
        if (materialGraphExtractor == null) return false;
        if (!hasText) return true;

        materialRoundService.updateStatus(job, HandoverMaterial.GRAPH_EXTRACTING);
        OffsetDateTime fileDate = datedAt != null ? datedAt : material.getFileDatedAt();
        materialGraphExtractor.extract(job, new MaterialSource(
                material.getFileName(), fileDate == null ? null : fileDate.toLocalDate()));

        return true;
    }
}
