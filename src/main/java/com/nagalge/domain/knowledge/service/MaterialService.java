package com.nagalge.domain.knowledge.service;

import static com.nagalge.domain.knowledge.dto.MaterialDto.LIMIT_BYTES;
import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.knowledge.dto.MaterialDto;
import com.nagalge.domain.knowledge.entity.HandoverMaterial;
import com.nagalge.domain.knowledge.repository.HandoverMaterialRepository;
import com.nagalge.domain.knowledge.repository.MaterialJobRepository;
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
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

@Service
@Transactional
@RequiredArgsConstructor
public class MaterialService {
    // 올릴 수 있는 형식 9가지. jpeg는 jpg로 본다
    static final Set<String> FORMATS = Set.of("xlsx", "docx", "pdf", "eml", "hwpx", "pptx", "html", "png", "jpg");

    private final Sessions sessions;
    private final HandoverRepository cases;
    private final HandoverMaterialRepository materialRepository;
    private final MaterialJobRepository jobs;
    private final MaterialStorage storage;

    private record Upload(String name, long size, String hash, MultipartFile file) {}

    // API-020 자료와 처리 상태 보기: 건과 자료 목록을 같은 DB 스냅샷에서 읽는다
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public MaterialDto.MaterialList list(String token, String handoverId) {
        Member m = sessions.currentForRead(token);
        long caseKey = Sessions.parseId(handoverId);
        Handover h = participant(caseKey, m);
        // C는 전환 전에도 읽는다. B는 건은 볼 수 있어도 자료는 볼 수 없다
        String role = h.role(m);
        if (!role.equals("supervisor") && !writes(role)) throw new BusinessException(FORBIDDEN);
        List<MaterialDto.MaterialItem> items = materialRepository.findByHandoverIdOrderById(caseKey).stream()
                .map(MaterialService::item).toList();
        long pending = materialRepository.countPending(Long.parseLong(h.company.id()), caseKey);
        return new MaterialDto.MaterialList(
                h.materialStatus, materialRepository.usedBytes(caseKey), LIMIT_BYTES, pending, items);
    }

    private static MaterialDto.MaterialItem item(HandoverMaterial f) {
        return new MaterialDto.MaterialItem(f.getId().toString(), f.getFileName(), f.getFileFormat(),
                f.getSizeBytes(), f.getOrigin(), seoul(f.getAddedAt()), f.getStatus(), f.getFailureCode(),
                f.getOriginalDeletedAt() != null);
    }

    // DB에서 읽은 시각은 UTC라 응답에 쓰는 +09:00으로 바꾼다 (DEC-API-01)
    private static OffsetDateTime seoul(OffsetDateTime time) {
        return time.withOffsetSameInstant(ZoneOffset.ofHours(9));
    }

    // API-021 자료 올리기
    public MaterialDto.UploadResponse upload(String token, String handoverId, UUID key,
                                             List<MultipartFile> files, String replacesMaterialId) {
        if (token == null) throw new BusinessException(UNAUTHENTICATED);
        long caseKey = Sessions.parseId(handoverId);
        if (files == null || files.isEmpty()) throw invalid("files", "required");
        if (replacesMaterialId != null && files.size() != 1) throw invalid("files", "invalid_length");
        Long replacesId = replacesMaterialId == null ? null : bodyId("replacesMaterialId", replacesMaterialId);
        List<Upload> uploads = files.stream()
                .map(f -> new Upload(name(f.getOriginalFilename()), f.getSize(), hash(f), f))
                .toList();
        // 같은 키로 다른 내용을 보냈는지 가리는 요청 지문
        var body = new LinkedHashMap<String, Object>();
        body.put("replacesMaterialId", replacesMaterialId);
        body.put("files", uploads.stream()
                .map(u -> List.of(String.valueOf(u.name()), u.size(), u.hash())).toList());
        // 파일 지문을 계산한 뒤 건, 회원 순서로 잠그고 현재 권한을 검사한다 (DEC-API-06).
        cases.lockHandover(caseKey);
        Member m = sessions.current(token);
        Handover h = writer(caseKey, m);
        return sessions.once(m, "material/" + handoverId + "/upload", key, body,
                MaterialDto.UploadResponse.class, () -> {
                    requireDrafting(h);
                    Long replaced = null;
                    if (replacesId != null) {
                        HandoverMaterial target = materialRepository.findByIdAndHandoverId(replacesId, caseKey);
                        if (target == null) throw new BusinessException(NOT_FOUND);
                        if (!"failed".equals(target.getStatus())) throw new BusinessException(NOT_RETRYABLE);
                        replaced = target.getId();
                    }
                    var results = new ArrayList<MaterialDto.UploadResult>();
                    var seen = new HashSet<String>();
                    for (Upload u : uploads) {
                        String reason = reject(caseKey, u, seen);
                        if (reason == null && materialRepository.reserve(caseKey, u.size()) == 0)
                            reason = "capacity_exceeded";
                        if (reason != null) {
                            results.add(new MaterialDto.UploadResult(u.name(), "rejected", null, reason));
                            continue;
                        }
                        String path = store(h, u.file());
                        HandoverMaterial saved = materialRepository.save(HandoverMaterial.uploaded(
                                Long.valueOf(h.company.id()), caseKey, Long.valueOf(m.id()),
                                u.name(), format(u.name()), u.size(), u.hash(), path, replaced));
                        results.add(new MaterialDto.UploadResult(
                                u.name(), "accepted", saved.getId().toString(), null));
                    }
                    // 처리가 끝난 건에 새 파일이 들어오면 다시 수집 중. 처리 중이면 다음 [수집 끝내기]를 기다린다
                    if (results.stream().anyMatch(r -> r.outcome().equals("accepted"))
                            && (h.materialStatus.equals("completed") || h.materialStatus.equals("failed")))
                        h.materialStatus = "collecting";
                    materialRepository.flush();
                    return new MaterialDto.UploadResponse(results, materialRepository.usedBytes(caseKey), LIMIT_BYTES);
                });
    }

    // API-024 수집 끝내기: 자료와 후속 작업을 회차 단위로 접수한다.
    public MaterialDto.FinishCollectionResponse finishCollection(String token, String handoverId, UUID key) {
        if (token == null) throw new BusinessException(UNAUTHENTICATED);
        long caseKey = Sessions.parseId(handoverId);
        cases.lockHandover(caseKey);
        Member m = sessions.current(token);
        Handover h = writer(caseKey, m);
        long companyKey = Long.parseLong(h.company.id());

        return sessions.once(m, "material/" + handoverId + "/finish", key, null,
                MaterialDto.FinishCollectionResponse.class, () -> {
                    requireDrafting(h);
                    if (h.materialStatus.equals("processing")) {
                        return new MaterialDto.FinishCollectionResponse("processing",
                                materialRepository.countLatestRoundMaterials(companyKey, caseKey));
                    }

                    UUID round = UUID.randomUUID();
                    int queued = materialRepository.enqueuePending(companyKey, caseKey, round);
                    boolean hasCleanup = materialRepository.enqueueGraphRebuild(companyKey, caseKey, round) > 0;
                    if (queued == 0 && !hasCleanup) throw new BusinessException(NOTHING_TO_PROCESS);

                    h.materialStatus = "processing";
                    return new MaterialDto.FinishCollectionResponse("processing", queued);
                });
    }

    // API-025 실패 파일 다시 처리: A·A'와 그 건의 C(직접 작성 전에도)가 실패한 파일 하나만 다시 접수한다
    public MaterialDto.RetryResponse retry(String token, String handoverId, String materialId, UUID key) {
        if (token == null) throw new BusinessException(UNAUTHENTICATED);
        long caseKey = Sessions.parseId(handoverId);
        long materialKey = Sessions.parseId(materialId);
        cases.lockHandover(caseKey);
        Member m = sessions.current(token);
        Handover h = participant(caseKey, m);
        String role = h.role(m);
        if (!role.equals("supervisor") && !writes(role)) throw new BusinessException(FORBIDDEN);
        long companyKey = Long.parseLong(h.company.id());

        return sessions.once(m, "material/" + handoverId + "/retry", key, Map.of("materialId", materialId),
                MaterialDto.RetryResponse.class, () -> {
                    requireDrafting(h);
                    HandoverMaterial target = materialRepository.findByIdAndHandoverId(materialKey, caseKey);
                    if (target == null) throw new BusinessException(NOT_FOUND);
                    // 두 사람이 눌러도 한 번만 다시 처리한다
                    if (!jobs.isRetrying(companyKey, caseKey, materialKey)) {
                        if (!"failed".equals(target.getStatus())
                                || !jobs.requeueFailed(companyKey, caseKey, materialKey))
                            throw new BusinessException(NOT_RETRYABLE);
                        jobs.setStatus(materialKey, "pending", null);
                        h.materialStatus = "processing";
                    }
                    return new MaterialDto.RetryResponse("processing");
                });
    }

    // 선행 작업이 모두 성공한 그래프 작업만 실행 시각을 열어 준다.
    @Scheduled(fixedDelay = 5000)
    public void releaseReadyGraphRebuilds() {
        materialRepository.releaseReadyGraphRebuilds();
    }

    // ---- 권한과 상태 ----

    // 지금 그 건에 참여하는 사람만. 없는 건, 종료된 건, 권한이 끝난 사람에게는 건을 숨긴다
    private Handover participant(long caseKey, Member m) {
        Handover h = cases.findById(caseKey).orElse(null);
        if (h == null || !h.active(sessions.now()) || h.role(m) == null) throw new BusinessException(NOT_FOUND);
        return h;
    }

    // 지금 쓰는 사람만: 직접 작성 전환 전에는 A·A', 전환 뒤에는 C
    private Handover writer(long caseKey, Member m) {
        Handover h = participant(caseKey, m);
        String role = h.role(m);
        if (h.direct() ? !role.equals("supervisor") : !writes(role)) throw new BusinessException(FORBIDDEN);
        return h;
    }

    // A(퇴사하는 전임자) 또는 A'(재직 중 전임자)
    private static boolean writes(String role) {
        return role.equals("predecessor") || role.equals("active_predecessor");
    }

    private static void requireDrafting(Handover h) {
        if (h.status.equals("approval_pending")) throw new BusinessException(APPROVAL_PENDING);
        if (!h.status.equals("drafting")) throw new BusinessException(HANDOVER_NOT_DRAFTING);
    }

    // ---- 입력 오류 ----

    private static BusinessException invalid(String field, String reason) {
        return new BusinessException(VALIDATION_FAILED, List.of(new FieldErrorDetail(field, reason)));
    }

    // 경로의 ID는 형식이 틀리면 404지만 본문의 ID는 422다 (DEC-API-03)
    private static long bodyId(String field, String value) {
        try {
            return Sessions.parseId(value);
        } catch (BusinessException e) {
            throw invalid(field, "invalid_format");
        }
    }

    // ---- 파일 ----

    private String reject(long caseKey, Upload u, Set<String> seen) {
        if (u.name() == null) return "invalid_name";
        String lower = u.name().toLowerCase(Locale.ROOT);
        if (lower.equals(".env") || lower.startsWith(".env.") || lower.endsWith(".env")) return "env_file";
        if (!FORMATS.contains(format(u.name()))) return "unsupported_format";
        if (u.size() == 0) return "empty_file";
        if (u.size() > LIMIT_BYTES) return "capacity_exceeded";
        if (!seen.add(u.name() + "\n" + u.hash())
                || materialRepository.existsByHandoverIdAndFileNameAndContentHash(caseKey, u.name(), u.hash()))
            return "duplicate";
        return null;
    }

    // 경로를 떼고 파일 이름만 남긴다. 비었으면 null
    static String name(String original) {
        if (original == null) return null;
        String n = original.substring(Math.max(original.lastIndexOf('/'), original.lastIndexOf('\\')) + 1).strip();
        return n.isEmpty() || n.length() > 255 ? null : n;
    }

    static String format(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0) return "";
        String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        return ext.equals("jpeg") ? "jpg" : ext;
    }

    private static String hash(MultipartFile f) {
        try (InputStream in = f.getInputStream()) {
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) digest.update(buf, 0, n);
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException e) {
            throw invalid("files", "invalid_format");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // 저장은 커밋 전에 하고, 되돌려지면 파일도 지운다
    private String store(Handover h, MultipartFile f) {
        String path;
        try {
            path = storage.save(h.company.id(), h.id(), f.getInputStream());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED) storage.delete(path);
            }
        });
        return path;
    }
}
