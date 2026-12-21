package com.nagalge.domain.knowledge.service;

import static com.nagalge.domain.knowledge.dto.MaterialDto.LIMIT_BYTES;
import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.entity.RequestReplay;
import com.nagalge.domain.account.repository.RequestReplayRepository;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.knowledge.dto.MaterialDto;
import com.nagalge.domain.knowledge.entity.HandoverMaterial;
import com.nagalge.domain.knowledge.repository.HandoverMaterialRepository;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.response.FieldErrorDetail;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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
    private final MaterialStorage storage;
    private final RequestReplayRepository replays;

    // multipart 경계·헤더 몫. 요청 크기는 파일 합계보다 이만큼까지 클 수 있다
    static final long MULTIPART_SLACK = 1024L * 1024;

    private record Upload(String name, long size, String hash, MultipartFile file) {}

    // API-021 자료 올리기
    public MaterialDto.UploadResponse upload(String token, String handoverId, UUID key,
                                             List<MultipartFile> files, String replacesMaterialId) {
        Member m = sessions.current(token);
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
        // 저장된 첫 응답을 다시 줄 때도 지금 권한이 있어야 한다. 상태는 새로 처리할 때만 본다 (DEC-API-06)
        materialRepository.lockHandover(caseKey);
        Handover h = writer(caseKey, m);
        return sessions.once(m, op(handoverId), key, body,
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

    // 본문을 받기 전에 요청 크기로 남은 용량을 넘는지 본다 (MaterialSizeGuard)
    public void checkSize(String token, String handoverId, UUID key, long contentLength) {
        if (contentLength < 0) return; // 크기를 모르면 파일을 받은 뒤 파일마다 본다
        Member m = sessions.current(token);
        long caseKey = Sessions.parseId(handoverId);
        Handover h = writer(caseKey, m);
        // 이미 처리한 요청을 같은 키로 다시 보내면 첫 응답을 돌려줘야 하므로 막지 않는다
        RequestReplay saved = replays.findByMemberIdAndApiAndRequestKey(m.id(), op(handoverId), key);
        if (saved != null && saved.active(sessions.now())) return;
        requireDrafting(h);
        long remaining = LIMIT_BYTES - materialRepository.usedBytes(caseKey);
        if (contentLength > remaining + MULTIPART_SLACK) throw invalid("files", "capacity_exceeded");
    }

    // ---- 권한과 상태 ----

    private static String op(String handoverId) {
        return "material/" + handoverId + "/upload";
    }

    // 지금 쓰는 사람만: 직접 작성 전환 전에는 A·A', 전환 뒤에는 C. 권한이 끝난 사람에게는 건을 숨긴다
    private Handover writer(long caseKey, Member m) {
        Handover h = cases.findById(caseKey).orElse(null);
        if (h == null || !h.active(sessions.now()) || h.role(m) == null) throw new BusinessException(NOT_FOUND);
        String role = h.role(m);
        boolean writer = h.direct()
                ? role.equals("supervisor")
                : role.equals("predecessor") || role.equals("active_predecessor");
        if (!writer) throw new BusinessException(FORBIDDEN);
        return h;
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
