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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.*;

/** 골든셋 관리 (API-051~054) */
@Service
@Transactional
public class GoldenSetService {
    // 골든셋 파일(400문항 JSON) 한도. 자료 올리기와 함께 쓰는 multipart 설정에는 파일별 한도가 없다
    static final long MAX_FILE_BYTES = 5 * 1024 * 1024;

    private static final String SUPER_ADMIN = "super_admin";

    private final Sessions sessions;
    private final GoldenSetParser goldenSetParser;
    private final GoldenQuestionRepository goldenQuestionRepository;
    private final ObjectMapper objectMapper;

    public GoldenSetService(
            Sessions sessions,
            GoldenSetParser goldenSetParser,
            GoldenQuestionRepository goldenQuestionRepository,
            ObjectMapper objectMapper
    ) {
        this.sessions = sessions;
        this.goldenSetParser = goldenSetParser;
        this.goldenQuestionRepository = goldenQuestionRepository;
        this.objectMapper = objectMapper;
    }

    /**
     * API-052 골든셋 보기. 문항 수는 용도로 좁혀도 용도별 전체 수를 준다.
     * 정답 구간·기대 답·사실은 여기(관리 화면)와 평가 채점에서만 쓴다
     */
    public ListResponse list(String token, String purpose) {
        sessions.current(token).require(SUPER_ADMIN);
        if (purpose != null && !GoldenSetParser.REQUIRED_COUNTS.containsKey(purpose)) {
            throw new BusinessException(VALIDATION_FAILED,
                    List.of(new FieldErrorDetail("purpose", "invalid_format")));
        }
        List<GoldenQuestion> found = purpose == null
                ? goldenQuestionRepository.findAllByOrderByIdAsc()
                : goldenQuestionRepository.findByPurposeOrderByIdAsc(purpose);

        return new ListResponse(
                goldenQuestionRepository.countByPurpose(GoldenQuestion.DEV),
                goldenQuestionRepository.countByPurpose(GoldenQuestion.TEST),
                found.stream().map(goldenQuestion -> Item.of(goldenQuestion, objectMapper)).toList());
    }

    /** API-051 골든셋 올리기. 검증을 모두 통과해야 기존 세트를 통째로 바꾼다 */
    public UploadResponse upload(String token, UUID key, MultipartFile file) {
        Member member = sessions.current(token);
        member.require(SUPER_ADMIN);
        byte[] content = readFile(file);
        // 같은 요청 키는 파일 내용이 같을 때만 첫 응답을 돌려준다 (DEC-API-06)
        Map<String, String> fingerprint = Map.of("fileSha256", sha256(content));
        return sessions.once(member, "golden-set", key, fingerprint, UploadResponse.class, () -> replace(content));
    }

    private UploadResponse replace(byte[] content) {
        List<Row> rows = goldenSetParser.parse(content);
        goldenQuestionRepository.lockForReplace();
        // 지운 문항을 가리키던 평가 결과는 golden_question_id 만 비고, 고정해 둔 질문·사실은 남는다
        goldenQuestionRepository.deleteAllInBatch();
        OffsetDateTime now = sessions.now();
        goldenQuestionRepository.saveAll(rows.stream()
                .map(row -> new GoldenQuestion(
                        row.purpose(),
                        row.question(),
                        row.expectedAnswer(),
                        row.requiredFacts(),
                        row.optionalFacts(),
                        row.evidenceSpans(),
                        now))
                .toList());
        int devCount = (int) rows.stream().filter(row -> row.purpose().equals(GoldenQuestion.DEV)).count();
        return new UploadResponse(devCount, rows.size() - devCount);
    }

    /** API-053 문항 고치기. 진행 중이거나 끝난 평가는 시작 때 복사한 내용을 쓰므로 다음 평가부터 적용된다 */
    public EditResponse update(String token, String questionId, JsonNode body) {
        sessions.current(token).require(SUPER_ADMIN);
        long id = Sessions.parseId(questionId);
        Edit edit = goldenSetParser.parseEdit(body);
        // 행만 잠그면 전체 교체와 교착이 생기고, 같은 질문을 동시에 저장하는 것도 막지 못한다
        goldenQuestionRepository.lockForReplace();
        GoldenQuestion goldenQuestion = goldenQuestionRepository.findById(id)
                .orElseThrow(() -> new BusinessException(NOT_FOUND));
        if (!goldenQuestion.getUpdatedAt().toInstant().equals(edit.baseUpdatedAt().toInstant())) {
            throw new BusinessException(STALE_VERSION);
        }
        if (goldenQuestionRepository.existsByQuestionAndIdNot(edit.question(), id)) {
            throw new BusinessException(DUPLICATE_QUESTION);
        }
        goldenQuestion.update(
                edit.question(),
                edit.expectedAnswer(),
                edit.requiredFacts(),
                edit.optionalFacts(),
                edit.evidenceSpans(),
                sessions.now());

        return new EditResponse(Item.of(goldenQuestion, objectMapper));
    }

    /**
     * API-054 문항 삭제. 이미 없는 문항도 성공으로 본다 (DEC-API-07).
     * 평가 결과는 golden_question_id 만 비고, 고정해 둔 질문·사실·정답 구간과 판정은 남는다
     */
    public void delete(String token, String questionId) {
        sessions.current(token).require(SUPER_ADMIN);
        goldenQuestionRepository.deleteQuestion(Sessions.parseId(questionId));
    }

    private byte[] readFile(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(VALIDATION_FAILED, List.of(new FieldErrorDetail("file", "required")));
        }
        if (file.getSize() > MAX_FILE_BYTES) throw new BusinessException(VALIDATION_FAILED);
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
