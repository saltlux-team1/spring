package com.nagalge.domain.knowledge.service;

import java.io.InputStream;

// 자료 원본을 두는 곳. 지금은 로컬 폴더, 나중에 다른 저장소로 바꿀 수 있다
public interface MaterialStorage {
    // 저장한 위치(storage_path)를 돌려준다
    String save(String companyId, String handoverId, InputStream content);

    void delete(String path);

    void deleteCase(String companyId, String handoverId);
}
