package com.nagalge.domain.material.service.storage;

import org.springframework.core.io.InputStreamSource;

import java.nio.file.Path;
import java.util.function.Function;

/** 자료 원본을 두는 곳. 로컬은 서버 폴더, 배포는 S3를 쓴다 (nagalge.storage.type) */
public interface MaterialStorage {

    // 저장한 위치(storage_path)를 돌려준다
    String save(String companyId, String handoverId, InputStreamSource content, long size);

    // 원본을 파일로 넘겨준다. S3는 임시 파일로 받으므로 reader가 끝나면 그 파일을 쓸 수 없다
    <T> T read(String path, Function<Path, T> reader);

    // 지우고, 파일이 정말 없는지 돌려준다. 남은 파일은 건을 닫을 때 함께 지운다
    boolean delete(String path);

    // 건의 원본을 모두 지운다. 하나라도 지우지 못하면 예외를 던진다
    void deleteCase(String companyId, String handoverId);
}
