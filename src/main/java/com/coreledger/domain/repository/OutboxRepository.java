package com.coreledger.domain.repository;

import com.coreledger.domain.model.OutboxEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface OutboxRepository extends JpaRepository<OutboxEvent, UUID> {

    @Query(value = """
            select * from outbox_events
            where status = 'PENDING' and next_attempt_at <= CURRENT_TIMESTAMP
            order by created_at limit :batch for update skip locked
            """, nativeQuery = true)
    List<OutboxEvent> lockPendingBatch(@Param("batch") int batch);

    @Modifying
    @Query("update OutboxEvent e set e.status = 'PENDING', e.retryCount = 0, e.lastError = null, e.nextAttemptAt = CURRENT_TIMESTAMP where e.status = 'FAILED'")
    int replayFailedEvents();

    long countByStatus(String status);
}
