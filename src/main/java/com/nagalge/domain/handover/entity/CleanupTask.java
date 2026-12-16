package com.nagalge.domain.handover.entity;

import com.nagalge.domain.handover.service.CaseCleanup.Closed;
import jakarta.persistence.*;

@Entity
@Table(name = "handover_cleanup")
public class CleanupTask {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Embedded public Closed event;

    protected CleanupTask() {}

    public CleanupTask(Closed event) {
        this.event = event;
    }
}
