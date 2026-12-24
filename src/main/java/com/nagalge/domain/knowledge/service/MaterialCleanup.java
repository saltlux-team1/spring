package com.nagalge.domain.knowledge.service;

import com.nagalge.domain.handover.service.CaseCleanup;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.*;

// 건을 닫으면 자료 행은 DB가 함께 지우고(ON DELETE CASCADE), 원본 파일은 커밋 뒤 폴더째 지운다
@Component
public class MaterialCleanup implements CaseCleanup {
    private final MaterialStorage storage;

    public MaterialCleanup(MaterialStorage storage) {
        this.storage = storage;
    }

    @Override
    public void clean(Closed event) {
        Runnable work = () -> storage.deleteCase(event.companyId(), event.handoverId());
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            work.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                work.run();
            }
        });
    }
}
