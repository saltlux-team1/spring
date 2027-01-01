package com.nagalge.domain.inquiry.service;

import com.nagalge.domain.account.entity.Member;
import com.nagalge.domain.account.service.Sessions;
import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.handover.entity.HandoverAccess;
import com.nagalge.domain.handover.repository.HandoverRepository;
import com.nagalge.domain.inquiry.dto.InquiryDto.Inquiries;
import com.nagalge.domain.inquiry.dto.InquiryDto.InquiryItem;
import com.nagalge.domain.inquiry.entity.Inquiry;
import com.nagalge.domain.inquiry.repository.InquiryRepository;
import com.nagalge.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static com.nagalge.global.exception.ErrorCode.*;

/** API-048 문의함과 문의 현황 (INQ-002) */
@Service
@RequiredArgsConstructor
public class InquiryService {

    private static final ZoneOffset KST = ZoneOffset.ofHours(9);

    private final Sessions sessions;
    private final HandoverRepository handoverRepository;
    private final InquiryRepository inquiryRepository;

    /** API-048 문의함과 문의 현황. C는 이 건의 문의 전체, B는 본인이 보낸 문의만 본다 */
    @Transactional(readOnly = true)
    public Inquiries list(String memberId, String handoverId) {
        Member member = sessions.currentForRead(memberId);
        Handover handover = findVisible(handoverId, member);
        boolean successor = handover.role(member).equals(HandoverAccess.SUCCESSOR);

        // 공개 전이면 B에게는 대기 화면을 안내하고, C에게는 빈 문의함을 보여 준다
        if (handover.approved == null) {
            if (successor) throw new BusinessException(NOT_PUBLISHED);

            return toInquiries(List.of());
        }

        Long id = Long.valueOf(handover.id());
        List<Inquiry> inquiries = successor
                ? inquiryRepository.findSent(id, Long.valueOf(member.id()))
                : inquiryRepository.findReceived(id);

        return toInquiries(inquiries);
    }

    // 건이 없거나 볼 수 없으면 404, 이 건의 사람이지만 B나 C가 아니면 403
    private Handover findVisible(String handoverId, Member member) {
        Handover handover = handoverRepository.find(handoverId);
        if (handover == null || !handover.isActive(sessions.now())) throw new BusinessException(NOT_FOUND);

        String role = handover.role(member);
        if (role == null) throw new BusinessException(NOT_FOUND);

        boolean allowed = role.equals(HandoverAccess.SUCCESSOR) || role.equals(Member.SUPERVISOR);
        if (!allowed) throw new BusinessException(FORBIDDEN);

        return handover;
    }

    private static Inquiries toInquiries(List<Inquiry> inquiries) {
        int answeredCount = (int) inquiries.stream().filter(Inquiry::isAnswered).count();

        return new Inquiries(
                inquiries.size() - answeredCount,
                answeredCount,
                inquiries.stream().map(InquiryService::toItem).toList());
    }

    private static InquiryItem toItem(Inquiry inquiry) {
        // 그래프에 반영하는 중이면 답이 저장돼 있어도 아직 답 대기다. 반영이 끝나기 전에는 보여 주지 않는다
        boolean answered = inquiry.isAnswered();

        return new InquiryItem(
                inquiry.getId().toString(),
                inquiry.getMessageId().toString(),
                inquiry.getContent(),
                inquiry.getStatus(),
                toKst(inquiry.getSentAt()),
                answered ? inquiry.getAnswer() : null,
                answered ? toKst(inquiry.getAnsweredAt()) : null);
    }

    private static OffsetDateTime toKst(OffsetDateTime time) {

        return time == null ? null : time.withOffsetSameInstant(KST);
    }
}
