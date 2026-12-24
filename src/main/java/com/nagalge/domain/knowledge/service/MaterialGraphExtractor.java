package com.nagalge.domain.knowledge.service;

// 임시 그래프 추출(KG-001, IAPI-002)을 붙이는 자리. 구현한 빈이 있으면 색인 다음에 부른다.
// 저장된 조각(chunks)을 읽어 쓰고, 다시 불려도 결과가 한 벌이어야 한다.
// 실패하면 MaterialProcessException을 던진다.
public interface MaterialGraphExtractor {
    void extract(long companyId, long handoverId, long materialId);
}
