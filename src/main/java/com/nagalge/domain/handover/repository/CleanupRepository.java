package com.nagalge.domain.handover.repository;

import com.nagalge.domain.handover.entity.CleanupTask;
import org.springframework.data.jpa.repository.*;
import java.util.List;

public interface CleanupRepository extends JpaRepository<CleanupTask, Long> {
    @Query(value = "select * from handover_cleanup order by id limit 50 for update skip locked", nativeQuery = true)
    List<CleanupTask> claim();
}
