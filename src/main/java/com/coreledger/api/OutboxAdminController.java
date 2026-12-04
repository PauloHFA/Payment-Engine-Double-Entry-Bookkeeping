package com.coreledger.api;

import com.coreledger.domain.service.OutboxAdminService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/admin/outbox")
@Tag(name = "Outbox (Operação)")
public class OutboxAdminController {

    private final OutboxAdminService outboxAdminService;

    public OutboxAdminController(OutboxAdminService outboxAdminService) {
        this.outboxAdminService = outboxAdminService;
    }

    @PostMapping("/replay-failed")
    @Operation(summary = "Reenfileira eventos Outbox marcados como FAILED para PENDING")
    public Map<String, Object> replayFailed() {
        int replayed = outboxAdminService.replayFailedEvents();
        return Map.of(
                "replayedCount", replayed,
                "status", "PENDING"
        );
    }
}
