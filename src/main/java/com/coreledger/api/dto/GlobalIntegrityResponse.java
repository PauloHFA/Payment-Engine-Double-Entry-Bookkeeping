package com.coreledger.api.dto;

public record GlobalIntegrityResponse(
        long totalCreditsCents,
        long totalDebitsCents,
        long netSumCents,
        boolean consistent
) {
}
