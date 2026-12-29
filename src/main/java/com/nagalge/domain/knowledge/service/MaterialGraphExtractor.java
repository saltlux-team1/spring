package com.nagalge.domain.knowledge.service;

import com.nagalge.domain.knowledge.repository.MaterialJobRepository.MaterialJob;
import com.nagalge.domain.knowledge.service.GraphPersistenceService.MaterialSource;

// 색인된 자료의 조각을 읽어 임시 그래프에 반영한다.
public interface MaterialGraphExtractor {
    void extract(MaterialJob job, MaterialSource material);
}
