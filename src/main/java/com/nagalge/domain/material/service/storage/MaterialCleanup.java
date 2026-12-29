package com.nagalge.domain.material.service.storage;

import com.nagalge.domain.handover.service.CaseCleanup;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 자료 행은 건을 지울 때 DB가 함께 지운다(ON DELETE CASCADE). 원본 파일은 건 행보다 먼저 폴더째 지운다.
 * 파일을 지우지 못하면 건 행도 남겨 종료 작업(JOB-09)이 다시 시도한다
 */
@Component
@RequiredArgsConstructor
public class MaterialCleanup implements CaseCleanup {
    private final MaterialStorage materialStorage;

    @Override
    public void clean(Closed event) {
        materialStorage.deleteCase(event.companyId(), event.handoverId());
    }
}
