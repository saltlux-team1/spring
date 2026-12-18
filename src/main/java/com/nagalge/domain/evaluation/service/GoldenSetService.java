package com.nagalge.domain.evaluation.service;

import static com.nagalge.global.exception.ErrorCode.*;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.evaluation.dto.GoldenSetDto.*;
import com.nagalge.domain.evaluation.entity.GoldenQuestion;
import com.nagalge.domain.evaluation.repository.GoldenQuestionRepository;
import com.nagalge.global.exception.BusinessException;
import com.nagalge.global.response.FieldErrorDetail;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.*;

@Service
@Transactional
public class GoldenSetService {
    private final Sessions sessions;
    private final GoldenSetParser parser;
    private final GoldenQuestionRepository questions;
    private final ObjectMapper json;

    public GoldenSetService(Sessions sessions, GoldenSetParser parser, GoldenQuestionRepository questions,
                            ObjectMapper json) {
        this.sessions = sessions;
        this.parser = parser;
        this.questions = questions;
        this.json = json;
    }

    /**
     * API-052 골든셋 보기. 문항 수는 용도로 좁혀도 용도별 전체 수를 준다.
     * 정답 구간·기대 답·사실은 여기(관리 화면)와 평가 채점에서만 쓴다
     */
    public ListResponse list(String token, String purpose) {
        sessions.current(token).require("super_admin");
        if (purpose != null && !purpose.equals("dev") && !purpose.equals("test")) {
            throw new BusinessException(VALIDATION_FAILED,
                    List.of(new FieldErrorDetail("purpose", "invalid_format")), null);
        }
        List<GoldenQuestion> found = purpose == null
                ? questions.findAllByOrderByIdAsc()
                : questions.findByPurposeOrderByIdAsc(purpose);
        return new ListResponse(questions.countByPurpose("dev"), questions.countByPurpose("test"),
                found.stream().map(q -> Item.of(q, json)).toList());
    }

    /** API-051 골든셋 올리기. 검증을 모두 통과해야 기존 세트를 통째로 바꾼다 */
    public UploadResponse upload(String token, UUID key, MultipartFile file) {
        Member m = sessions.current(token);
        m.require("super_admin");
        byte[] content = read(file);
        // 같은 요청 키는 파일 내용이 같을 때만 첫 응답을 돌려준다 (DEC-API-06)
        Map<String, String> fingerprint = Map.of("fileSha256", sha256(content));
        return sessions.once(m, "golden-set", key, fingerprint, UploadResponse.class, () -> replace(content));
    }

    private UploadResponse replace(byte[] content) {
        List<Row> rows = parser.parse(content);
        questions.lockForReplace();
        // 지운 문항을 가리키던 평가 결과는 golden_question_id 만 비고, 고정해 둔 질문·사실은 남는다
        questions.deleteAllInBatch();
        OffsetDateTime now = sessions.now();
        questions.saveAll(rows.stream()
                .map(r -> new GoldenQuestion(r.purpose(), r.question(), r.expectedAnswer(),
                        r.requiredFacts(), r.optionalFacts(), r.evidenceSpans(), now))
                .toList());
        int dev = (int) rows.stream().filter(r -> r.purpose().equals("dev")).count();
        return new UploadResponse(dev, rows.size() - dev);
    }

    private byte[] read(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(VALIDATION_FAILED, List.of(new FieldErrorDetail("file", "required")), null);
        }
        try {
            return file.getBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
