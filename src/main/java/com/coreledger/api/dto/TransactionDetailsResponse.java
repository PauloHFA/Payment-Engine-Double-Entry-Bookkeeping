package com.coreledger.api.dto;

import com.coreledger.domain.model.LedgerEntry;
import com.coreledger.domain.model.TransactionEntity;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public record TransactionDetailsResponse(
        UUID transactionId,
        String idempotencyKey,
        long amountCents,
        String status,
        String description,
        String traceId,
        OffsetDateTime createdAt,
        List<LedgerEntryResponse> entries
) {
    public static TransactionDetailsResponse from(TransactionEntity tx, List<LedgerEntry> entries) {
        return new TransactionDetailsResponse(
                tx.getId(),
                tx.getIdempotencyKey(),
                tx.getAmountCents(),
                tx.getStatus(),
                tx.getDescription(),
                tx.getTraceId(),
                tx.getCreatedAt(),
                entries.stream().map(LedgerEntryResponse::from).toList()
        );
    }
}
