package com.nagalge.domain.material.service;

import static com.nagalge.global.exception.ErrorCode.NOT_FOUND;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.audit.service.AuditService;
import com.nagalge.domain.document.repository.FollowupJobRepository;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.latestitem.repository.LatestItemRepository;
import com.nagalge.domain.material.dto.MaterialDto;
import com.nagalge.domain.material.entity.HandoverMaterial;
import com.nagalge.domain.material.repository.HandoverMaterialRepository;
import com.nagalge.domain.material.repository.MaterialDeleteRepository;
import com.nagalge.domain.material.repository.MaterialJobRepository;
import com.nagalge.domain.material.service.storage.MaterialStorage;
import com.nagalge.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;

/** API-023 자료와 그 자료에서 뽑은 내용을 지우고, 감사 기록과 정리 작업(JOB-03)을 함께 저장한다 (SRC-005) */
@Service
@Transactional(propagation = Propagation.MANDATORY)     // 건을 잠그고 권한을 확인한 MaterialService 안에서만 쓴다
@RequiredArgsConstructor
public class MaterialDeleteService {
    private static final String COLLECTING = "collecting";

    private final HandoverMaterialRepository handoverMaterialRepository;
    private final MaterialDeleteRepository materialDeleteRepository;
    private final MaterialJobRepository materialJobRepository;
    private final LatestItemRepository latestItemRepository;
    private final FollowupJobRepository followupJobRepository;
    private final MaterialStorage materialStorage;
    private final AuditService auditService;

    public MaterialDto.DeleteResponse delete(Handover handover, Member member, long materialId, UUID key) {
        long handoverId = Long.parseLong(handover.id());
        HandoverMaterial material = handoverMaterialRepository.findByIdAndHandoverId(materialId, handoverId)
                .orElseThrow(() -> new BusinessException(NOT_FOUND));

        // 자료를 지우면 조각과 출처도 DB가 함께 지우므로, 그 자료를 근거로 쓴 곳을 먼저 찾아 정리한다
        latestItemRepository.requireReconfirmByMaterial(handoverId, materialId);
        int clearedCount = materialDeleteRepository.clearWorkItems(handoverId, materialId);
        materialDeleteRepository.clearMaterialValues(handoverId, materialId);

        remove(material);
        enqueueJobs(material, clearedCount > 0);
        handover.materialStatus = COLLECTING;

        // 기록에 실패하면 위 삭제도 모두 취소된다
        auditService.record(
                member, handover.company.id(), "deleted", handover.id(), "material", Long.toString(materialId), key);
        deleteOriginalAfterCommit(material.getStoragePath());

        return new MaterialDto.DeleteResponse(Long.toString(materialId), clearedCount, COLLECTING);
    }

    private void remove(HandoverMaterial material) {
        handoverMaterialRepository.delete(material);
        // 아래 SQL이 지운 결과를 볼 수 있게 먼저 DB에 보낸다
        handoverMaterialRepository.flush();
        handoverMaterialRepository.release(material.getHandoverId(), material.getSizeBytes());
        latestItemRepository.deleteItemsWithoutCandidates(material.getHandoverId());
    }

    private void enqueueJobs(HandoverMaterial material, boolean hasCleared) {
        long companyId = material.getCompanyId();
        long handoverId = material.getHandoverId();
        UUID roundKey = UUID.randomUUID();
        materialJobRepository.clearErrorCode(handoverId, material.getId());
        materialJobRepository.enqueueCleanup(
                companyId, handoverId, material.getId(), roundKey, material.getStoragePath());

        // 다시 확정할 값이 있으면 확정과 그래프 반영이 끝난 뒤에 빈 항목을 채운다 (ASK-001)
        if (hasCleared && !latestItemRepository.existsUnconfirmed(handoverId)) {
            followupJobRepository.enqueueForEmptyItems(companyId, handoverId, roundKey);
        }
    }

    // 파일은 되살릴 수 없어 삭제가 저장된 뒤에 지운다. 지우지 못하면 OriginalCleaner가 다시 지운다.
    // path: 처리가 끝나 원본을 이미 지웠으면 null
    private void deleteOriginalAfterCommit(String path) {
        if (path == null) return;

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) {
                    materialStorage.delete(path);
                }
            }
        });
    }
}
