package com.coreledger.domain.service;

import com.coreledger.domain.repository.OutboxRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OutboxAdminService {

    private final OutboxRepository outboxRepository;

    public OutboxAdminService(OutboxRepository outboxRepository) {
        this.outboxRepository = outboxRepository;
    }

    @Transactional
    public int replayFailedEvents() {
        return outboxRepository.replayFailedEvents();
    }
}
