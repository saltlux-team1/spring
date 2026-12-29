package com.nagalge.domain.document.service;

import com.nagalge.domain.document.dto.ApprovalContent;
import com.nagalge.domain.document.dto.ApprovalContent.Section;
import com.nagalge.domain.document.dto.ApprovalContent.Source;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Citation;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Item;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Kind;
import com.nagalge.domain.knowledge.dto.GraphApprovalSnapshot.Target;
import com.nagalge.domain.knowledge.dto.GraphExtractionRequest.Scope;
import com.nagalge.domain.knowledge.service.GraphApprovalService;
import com.nagalge.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.nagalge.global.exception.ErrorCode.GRAPH_UPDATE_FAILED;

/** API-036 승인 요청본을 승인된 지식 그래프에 반영한다 (KG-003) */
@Slf4j
@Service
@RequiredArgsConstructor
public class ApprovalGraphService {

    private static final String CONTENT_TARGET = "content";      // 내용의 근거라는 표시
    private static final ZoneOffset KST = ZoneOffset.ofHours(9);

    private final GraphApprovalService graphApprovalService;
    private final ObjectMapper objectMapper;

    // 비공개로 저장한다. publish 전에는 베타봇이 읽지 못한다
    public void prepare(Scope scope, UUID revision, String content) {
        try {
            ApprovalContent approvalContent = objectMapper.readValue(content, ApprovalContent.class);
            graphApprovalService.prepare(scope, revision, toSnapshot(approvalContent));
        } catch (RuntimeException e) {
            throw toUpdateFailed(scope, e);
        }
    }

    // 공개로 바꾼다. 이때부터 베타봇이 읽을 수 있다
    public void publish(Scope scope, UUID revision) {
        try {
            graphApprovalService.publish(scope, revision);
        } catch (RuntimeException e) {
            throw toUpdateFailed(scope, e);
        }
    }

    // 공개하지 않은 그래프만 지운다. 못 지워도 승인본과 연결되지 않아 베타봇은 읽지 않는다
    public void discardUnpublished(Scope scope, UUID revision) {
        try {
            graphApprovalService.rollbackPending(scope, revision);
        } catch (RuntimeException e) {
            log.warn("공개하지 않은 그래프를 지우지 못했어요: handoverId={}, revision={}", scope.handoverId(), revision, e);
        }
    }

    // 원인은 로그에 남기고, 화면에는 503 GRAPH_UPDATE_FAILED로 알린다
    private static BusinessException toUpdateFailed(Scope scope, RuntimeException e) {
        log.error("승인 내용을 지식 그래프에 반영하지 못했어요: handoverId={}", scope.handoverId(), e);

        return new BusinessException(GRAPH_UPDATE_FAILED);
    }

    // 승인 요청본을 그래프 저장 형식으로 바꾼다. 문항 하나가 항목 하나가 된다
    private static GraphApprovalSnapshot toSnapshot(ApprovalContent content) {
        List<Item> items = new ArrayList<>();

        for (Section section : orEmpty(content.sections())) {
            for (ApprovalContent.Item item : orEmpty(section.items())) {
                // 비워 둔 선택 항목은 근거가 될 수 없다
                if (!isBlank(item.content())) items.add(toItem(item));
            }
        }

        return new GraphApprovalSnapshot(items);
    }

    // 항목의 내용과 출처를 정한다
    private static Item toItem(ApprovalContent.Item item) {
        String materialValue = isBlank(item.materialValue()) ? null : item.materialValue();
        List<Citation> citations = new ArrayList<>();
        boolean fromMaterial = false;

        for (Source source : orEmpty(item.sources())) {
            if (isBlank(source.chunkId())) continue;

            if (source.target() == null || CONTENT_TARGET.equals(source.target())) {
                // 내용의 근거. 베타봇이 답할 때 쓰는 출처
                citations.add(toCitation(Target.CONTENT, source));
                fromMaterial = true;
            } else if (materialValue != null) {
                // 자료에 적힌 다른 값의 출처. 비교용이라 베타봇은 쓰지 않는다
                citations.add(toCitation(Target.MATERIAL_VALUE, source));
            }
        }

        // 자료 근거가 없으면 작성자가 쓴 내용이다
        if (!fromMaterial) {
            citations.add(new Citation(Target.CONTENT, Kind.AUTHOR, item.questionId(), null, null, null));
        }

        return new Item(item.questionId(), item.text(), item.content(), materialValue, citations);
    }

    // 자료 조각 출처. 날짜는 한국 시간 기준으로 남긴다
    private static Citation toCitation(Target target, Source source) {
        String date = source.fileDatedAt() == null
                ? null
                : source.fileDatedAt().withOffsetSameInstant(KST).toLocalDate().toString();

        return new Citation(target, Kind.MATERIAL, source.chunkId(), source.fileName(), source.location(), date);
    }

    private static boolean isBlank(String text) {

        return text == null || text.isBlank();
    }

    private static <T> List<T> orEmpty(List<T> list) {

        return list == null ? List.of() : list;
    }
}
