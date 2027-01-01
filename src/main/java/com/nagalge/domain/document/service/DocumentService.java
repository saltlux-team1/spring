package com.nagalge.domain.document.service;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.document.dto.ApprovalContent;
import com.nagalge.domain.document.dto.DocumentDto.Document;
import com.nagalge.domain.document.dto.DocumentDto.DocumentContent;
import com.nagalge.domain.document.dto.DocumentDto.DocumentItem;
import com.nagalge.domain.document.dto.DocumentDto.DocumentSection;
import com.nagalge.domain.document.repository.DocumentQueryRepository;
import com.nagalge.domain.document.repository.DocumentQueryRepository.DocumentRow;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.entity.HandoverAccess;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static com.nagalge.global.exception.ErrorCode.*;

/** API-039 최신 승인본 보기, API-040에 쓸 승인본 읽기 (DOC-002) */
@Service
@RequiredArgsConstructor
public class DocumentService {

    private static final ZoneOffset KST = ZoneOffset.ofHours(9);

    private final Sessions sessions;
    private final HandoverRepository handoverRepository;
    private final DocumentQueryRepository documentQueryRepository;
    private final ObjectMapper objectMapper;

    /** API-039 최신 승인본 보기. 감사 기록은 남기지 않는다 */
    @Transactional(readOnly = true)
    public Document get(String memberId, String handoverId) {
        Member member = sessions.currentForRead(memberId);
        Handover handover = findVisible(handoverId, member);
        checkPublished(handover);

        return findDocument(handover);
    }

    /** API-040 파일로 만들 최신 승인본. 이 건의 B만 읽는다 */
    @Transactional(readOnly = true)
    public Document getForDownload(String memberId, String handoverId) {

        return findDocument(findDownloadable(memberId, handoverId));
    }

    /** API-040 지금도 내려받을 수 있는지 확인. 파일을 보내는 동안 되풀이해서 부른다 */
    @Transactional(readOnly = true)
    public void checkDownloadable(String memberId, String handoverId) {
        findDownloadable(memberId, handoverId);
    }

    private Document findDocument(Handover handover) {
        DocumentRow document = documentQueryRepository
                .findLatest(Long.parseLong(handover.company.id()), Long.parseLong(handover.id()))
                .orElseThrow(() -> new BusinessException(NOT_PUBLISHED));

        return toDocument(handover, document);
    }

    private Handover findDownloadable(String memberId, String handoverId) {
        Member member = sessions.currentForRead(memberId);
        Handover handover = findVisible(handoverId, member);
        if (!HandoverAccess.SUCCESSOR.equals(handover.role(member))) throw new BusinessException(FORBIDDEN);
        checkPublished(handover);

        return handover;
    }

    // 볼 수 없는 사람이 409를 보고 건이 있는 것을 알지 못하게, 공개 여부보다 먼저 확인한다
    private Handover findVisible(String handoverId, Member member) {
        Handover handover = handoverRepository.find(handoverId);
        if (handover == null || !handover.isActive(sessions.now())) throw new BusinessException(NOT_FOUND);

        // 이 건의 A·A'·B·C는 모두 볼 수 있다. 다른 회사, 접근이 끝난 A·A'는 역할이 null이다
        if (handover.role(member) == null) throw new BusinessException(NOT_FOUND);

        return handover;
    }

    private static void checkPublished(Handover handover) {
        if (handover.approved == null) throw new BusinessException(NOT_PUBLISHED);
    }

    private Document toDocument(Handover handover, DocumentRow document) {
        ApprovalContent content = objectMapper.readValue(document.getContent(), ApprovalContent.class);

        // 승인 뒤에는 직접 작성으로 전환할 수 없어, 새 버전에서도 selfApproved가 그대로다
        return new Document(
                document.getVersionNo(),
                toKst(handover.approved),
                handover.isDirect(),
                toKst(handover.due),
                toDocumentContent(content));
    }

    // 자료 조각 번호, 출처, 자료 쪽 값은 내보내지 않는다
    private static DocumentContent toDocumentContent(ApprovalContent content) {
        List<DocumentSection> sections = content.sections().stream()
                .map(section -> new DocumentSection(
                        section.name(),
                        section.items().stream().map(DocumentService::toDocumentItem).toList()))
                .toList();

        return new DocumentContent(sections, content.qaPairs());
    }

    private static DocumentItem toDocumentItem(ApprovalContent.Item item) {

        return new DocumentItem(
                item.questionId(),
                item.text(),
                item.required(),
                item.content(),
                item.sourceType(),
                item.materialValue() != null);
    }

    private static OffsetDateTime toKst(OffsetDateTime time) {

        return time == null ? null : time.withOffsetSameInstant(KST);
    }
}
