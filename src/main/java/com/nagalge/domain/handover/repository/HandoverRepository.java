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

    List<Handover> findByOwnerCompanyIdOrderById(Long companyId);
    List<Handover> findByDueLessThanEqual(OffsetDateTime now);
}
