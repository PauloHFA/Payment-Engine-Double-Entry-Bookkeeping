package com.coreledger.api;

import com.coreledger.domain.repository.OutboxRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/admin/outbox")
@Tag(name = "Outbox (Operação)")
public class OutboxAdminController {

    private final OutboxRepository outboxRepository;

    public OutboxAdminController(OutboxRepository outboxRepository) {
        this.outboxRepository = outboxRepository;
    }

    @PostMapping("/replay-failed")
    @Transactional
    @Operation(summary = "Reenfileira eventos Outbox marcados como FAILED para PENDING")
    public Map<String, Object> replayFailed() {
        int replayed = outboxRepository.replayFailedEvents();
        return Map.of(
                "replayedCount", replayed,
                "status", "PENDING"
        );
    }
}
