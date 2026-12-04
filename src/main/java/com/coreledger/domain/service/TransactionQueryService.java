package com.coreledger.domain.service;

import com.coreledger.domain.exception.TransactionNotFoundException;
import com.coreledger.domain.model.LedgerEntry;
import com.coreledger.domain.model.TransactionEntity;
import com.coreledger.domain.repository.LedgerEntryRepository;
import com.coreledger.domain.repository.TransactionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
public class TransactionQueryService {

    public record TransactionWithEntries(TransactionEntity transaction, List<LedgerEntry> entries) {
    }

    private final TransactionRepository transactionRepository;
    private final LedgerEntryRepository ledgerEntryRepository;

    public TransactionQueryService(TransactionRepository transactionRepository,
                                   LedgerEntryRepository ledgerEntryRepository) {
        this.transactionRepository = transactionRepository;
        this.ledgerEntryRepository = ledgerEntryRepository;
    }

    @Transactional(readOnly = true)
    public TransactionWithEntries getDetails(UUID transactionId) {
        TransactionEntity tx = transactionRepository.findById(transactionId)
                .orElseThrow(() -> new TransactionNotFoundException("Transação não encontrada"));
        List<LedgerEntry> entries = ledgerEntryRepository.findByTransactionId(transactionId);
        return new TransactionWithEntries(tx, entries);
    }
}
