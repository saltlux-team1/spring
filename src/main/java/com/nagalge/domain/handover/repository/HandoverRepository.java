package com.nagalge.domain.handover.repository;

import com.nagalge.domain.handover.entity.Handover;
import com.nagalge.domain.account.service.Sessions;
import org.springframework.data.jpa.repository.*;
import java.time.OffsetDateTime;
import java.util.List;

public interface HandoverRepository extends JpaRepository<Handover, Long> {
    default Handover find(String id) {
        return findById(Sessions.parseId(id)).orElse(null);
    }

    // 같은 건의 상태 변경을 순서대로 처리하면서 하위 행의 외래 키 참조는 허용한다.
    @Query(value = "select id from handovers where id = :id for no key update", nativeQuery = true)
    Long lockHandover(long id);

    List<Handover> findByCompanyIdOrderById(Long companyId);

    // 딸린 행은 DB의 ON DELETE CASCADE로 함께 지워진다.
    // 미뤄 둔 변경을 먼저 저장하고, 지운 건이 영속성 컨텍스트에 남지 않게 비운다
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "delete from handovers where id = :id", nativeQuery = true)
    void deleteWithRelatedRows(long id);

    // 종료일이 됐지만 아직 종료하지 않은 건. 평가 전용 건은 종료일을 가질 수 없어 나오지 않는다
    @Query("select h.id from Handover h where h.due <= :now and h.status <> 'closed' order by h.due, h.id")
    List<Long> findDueIds(OffsetDateTime now);

    interface FailedJob {
        String getJobId();
        String getCode();
    }

    // 실패한 뒤에서 도는 작업 (jobs.error_code)
    @Query(value = """
            select cast(id as text) as "jobId", error_code as "code" from jobs
            where handover_id = :id and error_code is not null order by id
            """, nativeQuery = true)
    List<FailedJob> findFailures(long id);
}
