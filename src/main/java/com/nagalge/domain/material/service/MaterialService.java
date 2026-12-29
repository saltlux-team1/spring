package com.nagalge.domain.material.service;

import static com.nagalge.domain.material.dto.MaterialDto.LIMIT_BYTES;
import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.material.dto.MaterialDto;
import com.nagalge.domain.material.entity.HandoverMaterial;
import com.nagalge.domain.material.repository.HandoverMaterialRepository;
import com.nagalge.domain.material.repository.MaterialJobRepository;
import com.nagalge.domain.material.service.storage.MaterialStorage;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.response.FieldErrorDetail;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

/** 자료 올리기, 목록, 수집 끝내기, 다시 처리, 삭제 (API-020, 021, 023, 024, 025) */
@Service
@Transactional
@RequiredArgsConstructor
public class MaterialService {
    // 올릴 수 있는 형식 9가지. jpeg는 jpg로 본다
    private static final Set<String> FORMATS =
            Set.of("xlsx", "docx", "pdf", "eml", "hwpx", "pptx", "html", "png", "jpg");
    private static final int MAX_FILE_NAME_LENGTH = 255;
    private static final int HASH_BUFFER_BYTES = 64 * 1024;

    private static final String ACCEPTED = "accepted";
    private static final String REJECTED = "rejected";

    // 역할 (handover_access.role)
    private static final String SUPERVISOR = "supervisor";
    private static final String PREDECESSOR = "predecessor";
    private static final String ACTIVE_PREDECESSOR = "active_predecessor";

    // 건의 상태와 자료 처리 상태 (handovers.status, material_status)
    private static final String DRAFTING = "drafting";
    private static final String STATUS_APPROVAL_PENDING = "approval_pending";
    private static final String COLLECTING = "collecting";
    private static final String PROCESSING = "processing";
    private static final String COMPLETED = "completed";
    private static final String MATERIAL_FAILED = "failed";

    private final Sessions sessions;
    private final HandoverRepository handoverRepository;
    private final HandoverMaterialRepository handoverMaterialRepository;
    private final MaterialJobRepository materialJobRepository;
    private final MaterialStorage materialStorage;
    private final MaterialDeleteService materialDeleteService;

    // name: 쓸 수 없는 이름이면 null
    private record Upload(
            String name,
            long size,
            String hash,
            MultipartFile file
    ) {}

    /** API-020 자료와 처리 상태 보기 */
    // 건과 자료 목록을 같은 DB 스냅샷에서 읽는다
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public MaterialDto.MaterialList list(String token, String handoverId) {
        Member member = sessions.currentForRead(token);
        long id = Sessions.parseId(handoverId);
        Handover handover = findParticipating(id, member);
        checkSupervisorOrPredecessor(handover, member);

        List<MaterialDto.MaterialItem> items = handoverMaterialRepository.findByHandoverIdOrderById(id).stream()
                .map(MaterialService::toItem)
                .toList();
        long pendingCount = handoverMaterialRepository.countPending(Long.parseLong(handover.company.id()), id);

        return new MaterialDto.MaterialList(
                handover.materialStatus,
                handoverMaterialRepository.usedBytes(id),
                LIMIT_BYTES,
                pendingCount,
                items
        );
    }

    /** API-021 자료 올리기 */
    public MaterialDto.UploadResponse upload(String token, String handoverId, UUID key,
                                             List<MultipartFile> files, String replacesMaterialId) {
        if (token == null) throw new BusinessException(UNAUTHENTICATED);
        long id = Sessions.parseId(handoverId);
        if (files == null || files.isEmpty()) throw invalid("files", "required");
        if (replacesMaterialId != null && files.size() != 1) throw invalid("files", "invalid_length");
        Long replacesId = replacesMaterialId == null ? null : parseBodyId("replacesMaterialId", replacesMaterialId);
        List<Upload> uploads = files.stream().map(MaterialService::toUpload).toList();

        // 파일 지문을 계산한 뒤 건, 회원 순서로 잠그고 현재 권한을 검사한다 (DEC-API-06)
        handoverRepository.lockHandover(id);
        Member member = sessions.current(token);
        Handover handover = findWritable(id, member);

        return sessions.once(
                member,
                "material/" + handoverId + "/upload",
                key,
                toRequestBody(uploads, replacesMaterialId),
                MaterialDto.UploadResponse.class,
                () -> saveUploads(handover, member, uploads, replacesId)
        );
    }

    /** API-023 자료 삭제: 지금 쓰는 사람만, 작성 중이고 자료를 처리하고 있지 않을 때 지운다 */
    public MaterialDto.DeleteResponse delete(String token, String handoverId, String materialId, UUID key) {
        if (token == null) throw new BusinessException(UNAUTHENTICATED);
        long id = Sessions.parseId(handoverId);
        long targetId = Sessions.parseId(materialId);

        // 건을 회원보다 먼저 잠근다
        handoverRepository.lockHandover(id);
        Member member = sessions.current(token);
        Handover handover = findWritable(id, member);

        return sessions.once(
                member,
                "material/" + handoverId + "/delete/" + materialId,     // 키는 경로마다 따로 센다
                key,
                null,
                MaterialDto.DeleteResponse.class,
                () -> {
                    checkDrafting(handover);
                    // 처리 중에 지우면 이미 접수한 회차가 끝나지 못한다
                    if (handover.materialStatus.equals(PROCESSING)) throw new BusinessException(MATERIAL_PROCESSING);

                    return materialDeleteService.delete(handover, member, targetId, key);
                }
        );
    }

    /** API-024 수집 끝내기: 자료와 후속 작업을 회차 단위로 접수하고, 끝내 실패한 그래프 정리(JOB-03)도 다시 접수한다 */
    public MaterialDto.FinishCollectionResponse finishCollection(String token, String handoverId, UUID key) {
        if (token == null) throw new BusinessException(UNAUTHENTICATED);
        long id = Sessions.parseId(handoverId);

        // 건을 회원보다 먼저 잠근다
        handoverRepository.lockHandover(id);
        Member member = sessions.current(token);
        Handover handover = findWritable(id, member);

        return sessions.once(
                member,
                "material/" + handoverId + "/finish",
                key,
                null,
                MaterialDto.FinishCollectionResponse.class,
                () -> enqueueRound(handover)
        );
    }

    /** API-025 실패 파일 다시 처리: A·A'와 그 건의 C(직접 작성 전에도)가 실패한 파일 하나만 다시 접수한다 */
    public MaterialDto.RetryResponse retry(String token, String handoverId, String materialId, UUID key) {
        if (token == null) throw new BusinessException(UNAUTHENTICATED);
        long id = Sessions.parseId(handoverId);
        long targetId = Sessions.parseId(materialId);

        // 건을 회원보다 먼저 잠근다
        handoverRepository.lockHandover(id);
        Member member = sessions.current(token);
        Handover handover = findParticipating(id, member);
        checkSupervisorOrPredecessor(handover, member);

        return sessions.once(
                member,
                "material/" + handoverId + "/retry/" + materialId,      // 키는 경로마다 따로 센다
                key,
                null,
                MaterialDto.RetryResponse.class,
                () -> requeueFailed(handover, targetId)
        );
    }

    // 선행 작업이 모두 성공한 그래프 작업만 실행 시각을 열어 준다
    @Scheduled(fixedDelay = 5000)
    public void releaseReadyGraphRebuilds() {
        handoverMaterialRepository.releaseReadyGraphRebuilds();
    }

    // ---- 올리기 ----

    // replacesId: 실패한 자료를 바꾸는 것이 아니면 null
    private MaterialDto.UploadResponse saveUploads(Handover handover, Member member, List<Upload> uploads,
                                                   Long replacesId) {
        checkDrafting(handover);
        long handoverId = Long.parseLong(handover.id());
        if (replacesId != null) {
            checkReplaceable(handoverId, replacesId);
        }

        var results = new ArrayList<MaterialDto.UploadResult>();
        var seen = new HashSet<String>();
        for (Upload upload : uploads) {
            results.add(saveUpload(handover, member, upload, replacesId, seen));
        }

        // 처리가 끝난 건에 새 파일이 들어오면 다시 수집 중. 처리 중이면 다음 [수집 끝내기]를 기다린다
        boolean hasAccepted = results.stream().anyMatch(result -> result.outcome().equals(ACCEPTED));
        boolean finished = handover.materialStatus.equals(COMPLETED)
                || handover.materialStatus.equals(MATERIAL_FAILED);
        if (hasAccepted && finished) {
            handover.materialStatus = COLLECTING;
        }
        handoverMaterialRepository.flush();

        return new MaterialDto.UploadResponse(results, handoverMaterialRepository.usedBytes(handoverId), LIMIT_BYTES);
    }

    private MaterialDto.UploadResult saveUpload(Handover handover, Member member, Upload upload, Long replacesId,
                                                Set<String> seen) {
        long handoverId = Long.parseLong(handover.id());
        String reason = findRejectReason(handoverId, upload, seen);
        // 용량은 받을 수 있는 파일만 차지하므로 마지막에 확인한다
        if (reason == null && handoverMaterialRepository.reserve(handoverId, upload.size()) == 0) {
            reason = "capacity_exceeded";
        }
        if (reason != null) return new MaterialDto.UploadResult(upload.name(), REJECTED, null, reason);

        HandoverMaterial saved = handoverMaterialRepository.save(HandoverMaterial.uploaded(
                Long.valueOf(handover.company.id()),
                handoverId,
                Long.valueOf(member.id()),
                upload.name(),
                toFormat(upload.name()),
                upload.size(),
                upload.hash(),
                store(handover, upload.file()),
                replacesId
        ));

        return new MaterialDto.UploadResult(upload.name(), ACCEPTED, saved.getId().toString(), null);
    }

    // 받을 수 있으면 null. seen: 이번 요청에서 앞에 나온 파일
    private String findRejectReason(long handoverId, Upload upload, Set<String> seen) {
        if (upload.name() == null) return "invalid_name";
        String lowerName = upload.name().toLowerCase(Locale.ROOT);
        if (lowerName.equals(".env") || lowerName.startsWith(".env.") || lowerName.endsWith(".env")) return "env_file";
        if (!FORMATS.contains(toFormat(upload.name()))) return "unsupported_format";
        if (upload.size() == 0) return "empty_file";
        if (upload.size() > LIMIT_BYTES) return "capacity_exceeded";

        boolean duplicated = !seen.add(upload.name() + "\n" + upload.hash())
                || handoverMaterialRepository.existsByHandoverIdAndFileNameAndContentHash(
                        handoverId, upload.name(), upload.hash());

        return duplicated ? "duplicate" : null;
    }

    private void checkReplaceable(long handoverId, long materialId) {
        HandoverMaterial material = handoverMaterialRepository.findByIdAndHandoverId(materialId, handoverId)
                .orElseThrow(() -> new BusinessException(NOT_FOUND));
        if (!material.getStatus().equals(HandoverMaterial.FAILED)) throw new BusinessException(NOT_RETRYABLE);
    }

    // 저장은 커밋 전에 하고, 되돌려지면 파일도 지운다
    private String store(Handover handover, MultipartFile file) {
        String path = materialStorage.save(handover.company.id(), handover.id(), file, file.getSize());
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED) {
                    materialStorage.delete(path);
                }
            }
        });

        return path;
    }

    // ---- 처리 접수 ----

    private MaterialDto.FinishCollectionResponse enqueueRound(Handover handover) {
        checkDrafting(handover);
        long companyId = Long.parseLong(handover.company.id());
        long handoverId = Long.parseLong(handover.id());
        if (handover.materialStatus.equals(PROCESSING)) {
            return new MaterialDto.FinishCollectionResponse(
                    PROCESSING, handoverMaterialRepository.countLatestRoundMaterials(companyId, handoverId));
        }

        UUID round = UUID.randomUUID();
        int queuedCount = handoverMaterialRepository.enqueuePending(companyId, handoverId, round);
        boolean hasCleanup = handoverMaterialRepository.enqueueGraphRebuild(companyId, handoverId, round) > 0;
        // 상태를 처리 중으로 바꾸는 것과 한 트랜잭션이라, 다시 접수만 되고 건이 실패로 남는 일이 없다
        boolean hasRequeued = materialJobRepository.requeueFailedGraphBuilds(companyId, handoverId) > 0;
        if (queuedCount == 0 && !hasCleanup && !hasRequeued) throw new BusinessException(NOTHING_TO_PROCESS);
        handover.materialStatus = PROCESSING;

        return new MaterialDto.FinishCollectionResponse(PROCESSING, queuedCount);
    }

    private MaterialDto.RetryResponse requeueFailed(Handover handover, long materialId) {
        checkDrafting(handover);
        long companyId = Long.parseLong(handover.company.id());
        long handoverId = Long.parseLong(handover.id());
        HandoverMaterial material = handoverMaterialRepository.findByIdAndHandoverId(materialId, handoverId)
                .orElseThrow(() -> new BusinessException(NOT_FOUND));
        // 두 사람이 눌러도 한 번만 다시 처리한다
        if (materialJobRepository.isRetrying(companyId, handoverId, materialId)) {
            return new MaterialDto.RetryResponse(PROCESSING);
        }

        boolean requeued = material.getStatus().equals(HandoverMaterial.FAILED)
                && materialJobRepository.requeueFailed(companyId, handoverId, materialId);
        if (!requeued) throw new BusinessException(NOT_RETRYABLE);
        handoverMaterialRepository.updateStatus(materialId, HandoverMaterial.PENDING, null);
        handover.materialStatus = PROCESSING;

        return new MaterialDto.RetryResponse(PROCESSING);
    }

    // ---- 권한과 상태 ----

    // 지금 그 건에 참여하는 사람만. 없는 건, 종료된 건, 권한이 끝난 사람에게는 건을 숨긴다
    private Handover findParticipating(long handoverId, Member member) {
        Handover handover = handoverRepository.findById(handoverId)
                .orElseThrow(() -> new BusinessException(NOT_FOUND));
        boolean participating = handover.active(sessions.now()) && handover.role(member) != null;
        if (!participating) throw new BusinessException(NOT_FOUND);

        return handover;
    }

    // 지금 쓰는 사람만: 직접 작성 전환 전에는 A·A', 전환 뒤에는 C
    private Handover findWritable(long handoverId, Member member) {
        Handover handover = findParticipating(handoverId, member);
        String role = handover.role(member);
        boolean writable = handover.direct() ? role.equals(SUPERVISOR) : isPredecessor(role);
        if (!writable) throw new BusinessException(FORBIDDEN);

        return handover;
    }

    // C는 전환 전에도 할 수 있다. B는 건은 볼 수 있어도 자료는 볼 수 없다
    private static void checkSupervisorOrPredecessor(Handover handover, Member member) {
        String role = handover.role(member);
        if (!role.equals(SUPERVISOR) && !isPredecessor(role)) throw new BusinessException(FORBIDDEN);
    }

    // A(퇴사하는 전임자) 또는 A'(재직 중 전임자)
    private static boolean isPredecessor(String role) {
        return role.equals(PREDECESSOR) || role.equals(ACTIVE_PREDECESSOR);
    }

    private static void checkDrafting(Handover handover) {
        if (handover.status.equals(STATUS_APPROVAL_PENDING)) throw new BusinessException(APPROVAL_PENDING);
        if (!handover.status.equals(DRAFTING)) throw new BusinessException(HANDOVER_NOT_DRAFTING);
    }

    // ---- 입력 오류 ----

    private static BusinessException invalid(String field, String reason) {
        return new BusinessException(VALIDATION_FAILED, List.of(new FieldErrorDetail(field, reason)));
    }

    // 경로의 ID는 형식이 틀리면 404지만 본문의 ID는 422다 (DEC-API-03)
    private static long parseBodyId(String field, String value) {
        try {
            return Sessions.parseId(value);
        } catch (BusinessException e) {
            throw invalid(field, "invalid_format");
        }
    }

    // ---- 변환 ----

    private static MaterialDto.MaterialItem toItem(HandoverMaterial material) {
        return new MaterialDto.MaterialItem(
                material.getId().toString(),
                material.getFileName(),
                material.getFileFormat(),
                material.getSizeBytes(),
                material.getOrigin(),
                toSeoulTime(material.getAddedAt()),
                material.getStatus(),
                material.getFailureCode(),
                material.getOriginalDeletedAt() != null
        );
    }

    // DB에서 읽은 시각은 UTC라 응답에 쓰는 +09:00으로 바꾼다 (DEC-API-01)
    private static OffsetDateTime toSeoulTime(OffsetDateTime time) {
        return time.withOffsetSameInstant(ZoneOffset.ofHours(9));
    }

    private static Upload toUpload(MultipartFile file) {
        return new Upload(toFileName(file.getOriginalFilename()), file.getSize(), toHash(file), file);
    }

    // 같은 키로 다른 내용을 보냈는지 가리는 요청 지문. 모양이 바뀌면 전에 보낸 요청과 다른 것으로 본다
    private static Map<String, Object> toRequestBody(List<Upload> uploads, String replacesMaterialId) {
        var body = new LinkedHashMap<String, Object>();
        body.put("replacesMaterialId", replacesMaterialId);
        body.put("files", uploads.stream()
                .map(upload -> List.of(String.valueOf(upload.name()), upload.size(), upload.hash()))
                .toList());

        return body;
    }

    // 경로를 떼고 파일 이름만 남긴다. 쓸 수 없는 이름이면 null
    private static String toFileName(String original) {
        if (original == null) return null;

        int lastSlash = Math.max(original.lastIndexOf('/'), original.lastIndexOf('\\'));
        String name = original.substring(lastSlash + 1).strip();

        return name.isEmpty() || name.length() > MAX_FILE_NAME_LENGTH ? null : name;
    }

    private static String toFormat(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot < 0) return "";

        String extension = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);

        return extension.equals("jpeg") ? "jpg" : extension;
    }

    private static String toHash(MultipartFile file) {
        try (InputStream input = file.getInputStream()) {
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[HASH_BUFFER_BYTES];
            int length;
            while ((length = input.read(buffer)) > 0) {
                digest.update(buffer, 0, length);
            }

            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException e) {
            throw invalid("files", "invalid_format");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
