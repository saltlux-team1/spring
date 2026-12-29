package com.nagalge.domain.knowledge.service;

import java.io.InputStream;
import java.nio.file.Path;

// 자료 원본을 두는 곳. 지금은 로컬 폴더, 나중에 다른 저장소로 바꿀 수 있다
public interface MaterialStorage {
    // 저장한 위치(storage_path)를 돌려준다
    String save(String companyId, String handoverId, InputStream content);

    // 원본을 읽을 수 있는 파일 위치
    Path file(String path);

    void delete(String path);

    // 지우고, 파일이 정말 없는지 돌려준다
    boolean remove(String path);

    void deleteCase(String companyId, String handoverId);
}
