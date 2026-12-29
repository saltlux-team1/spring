package com.nagalge.domain.material.service;

import com.nagalge.domain.knowledge.service.GraphPersistenceService.MaterialSource;
import com.nagalge.domain.material.repository.MaterialJobRepository.MaterialJob;

/** 색인된 자료의 조각을 읽어 임시 그래프에 반영한다. */
public interface MaterialGraphExtractor {
    void extract(MaterialJob job, MaterialSource material);
}
