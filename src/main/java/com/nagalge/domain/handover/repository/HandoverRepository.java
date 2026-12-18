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

    List<Handover> findByCompanyIdOrderById(Long companyId);
    List<Handover> findByDueLessThanEqual(OffsetDateTime now);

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
