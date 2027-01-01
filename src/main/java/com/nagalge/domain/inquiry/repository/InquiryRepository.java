package com.nagalge.domain.inquiry.repository;

import com.nagalge.domain.inquiry.entity.Inquiry;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface InquiryRepository extends JpaRepository<Inquiry, Long> {

    /** 이 건의 문의 전체 (최신순) */
    @Query("""
            select inquiry from Inquiry inquiry
             where inquiry.handoverId = :handoverId
             order by inquiry.sentAt desc, inquiry.id desc
            """)
    List<Inquiry> findReceived(@Param("handoverId") Long handoverId);

    /** 이 건에서 본인이 보낸 문의 (최신순) */
    @Query("""
            select inquiry from Inquiry inquiry
             where inquiry.handoverId = :handoverId
               and inquiry.senderId = :senderId
             order by inquiry.sentAt desc, inquiry.id desc
            """)
    List<Inquiry> findSent(
            @Param("handoverId") Long handoverId,
            @Param("senderId") Long senderId
    );
}
