package com.coreledger.domain.model;

/** Totais agregados de créditos e débitos do razão em uma única consulta consistente. */
public record GlobalLedgerTotals(long totalCreditsCents, long totalDebitsCents) {
}
