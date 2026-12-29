package com.nagalge.domain.material.service.storage;

import com.nagalge.domain.audit.service.AuditService;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.material.entity.HandoverMaterial;
import com.nagalge.domain.material.repository.HandoverMaterialRepository;
import com.nagalge.domain.material.repository.MaterialJobRepository;
import com.nagalge.domain.material.repository.MaterialJobRepository.LeftOriginal;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** SRC-004 원본 파일 삭제: 모든 단계가 성공한 자료의 원본만 지우고 감사 기록을 남긴다 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OriginalCleaner {
    private static final int BATCH_SIZE = 100;

    private final HandoverMaterialRepository handoverMaterialRepository;
    private final MaterialJobRepository materialJobRepository;
    private final HandoverRepository handoverRepository;
    private final MaterialStorage materialStorage;
    private final AuditService auditService;
    private final TransactionTemplate transactionTemplate;

    // 지운 원본은 되살릴 수 없어 그래프 추출을 붙이고 확인할 때까지 꺼 둔다
    @Value("${nagalge.material.delete-originals:false}")
    private boolean enabled;

    public void clean(long materialId) {
        if (!enabled) return;

        handoverMaterialRepository.findDeletableOriginal(materialId).ifPresent(this::delete);
    }

    // 지우지 못했거나 감사 기록을 남기지 못한 원본을 다시 지운다
    public void cleanLeft() {
        if (!enabled) return;

        handoverMaterialRepository.findDeletableOriginals(BATCH_SIZE).forEach(this::delete);
    }

    // 사람이 지운 자료(API-023)의 원본이 남았으면 다시 지운다. 삭제를 요청한 파일이라 enabled와 상관없이 지운다.
    // 감사 기록은 자료를 지울 때 이미 남겼다
    public void cleanDeleted() {
        for (LeftOriginal original : materialJobRepository.findLeftOriginals(BATCH_SIZE)) {
            try {
                if (materialStorage.delete(original.storagePath())) {
                    materialJobRepository.forgetOriginal(original.jobId());
                } else {
                    log.warn("지운 자료의 원본이 남아 다시 시도할게요: jobId={}", original.jobId());
                }
            } catch (RuntimeException e) {
                log.warn("지운 자료의 원본을 지우지 못해 다시 시도할게요: jobId={}, {}",
                        original.jobId(), e.getClass().getSimpleName());
            }
        }
    }

    private void delete(HandoverMaterial material) {
        try {
            if (!materialStorage.delete(material.getStoragePath())) {
                log.warn("원본을 지우지 못해 다시 시도할게요: materialId={}", material.getId());
                return;
            }
            // 삭제 표시와 감사 기록은 함께 저장한다. 하나라도 실패하면 둘 다 남지 않아 다음에 다시 한다
            transactionTemplate.executeWithoutResult(status -> recordDeletion(material));
        } catch (RuntimeException e) {
            log.warn("원본 삭제를 기록하지 못해 다시 시도할게요: materialId={}, {}",
                    material.getId(), e.getClass().getSimpleName());
        }
    }

    private void recordDeletion(HandoverMaterial material) {
        handoverRepository.lockHandover(material.getHandoverId());
        // 다른 서버가 먼저 표시했으면 감사 기록을 또 남기지 않는다
        if (handoverMaterialRepository.markOriginalDeleted(material.getId()) == 0) return;

        auditService.record(
                null,
                material.getCompanyId().toString(),
                "deleted",
                material.getHandoverId().toString(),
                "material",
                material.getId().toString(),
                toRequestKey(material.getId())
        );
    }

    // 자료마다 하나로 정해진 키라 여러 번 시도해도 감사 기록은 1건이다
    private static UUID toRequestKey(long materialId) {
        return UUID.nameUUIDFromBytes(("original_delete/" + materialId).getBytes(StandardCharsets.UTF_8));
    }
}
