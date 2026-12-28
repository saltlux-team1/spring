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
    List<Handover> findByDueLessThanEqual(OffsetDateTime now);
    List<Handover> findByDueLessThanEqualAndStatusNotOrderById(OffsetDateTime now, String status);

    interface FailedJob {
        String getJobId();
        String getCode();
    }

    // 실패한 뒤에서 도는 작업 (jobs.error_code)
    @Query(value = """
            select cast(id as text) as "jobId", error_code as "code" from jobs
            where handover_id = :id and error_code is not null order by id
            """, nativeQuery = true)
    List<FailedJob> failures(long id);
}
