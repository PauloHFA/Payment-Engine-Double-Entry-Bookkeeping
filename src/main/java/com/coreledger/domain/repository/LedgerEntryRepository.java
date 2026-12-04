package com.coreledger.domain.repository;

import com.coreledger.domain.model.GlobalLedgerTotals;
import com.coreledger.domain.model.LedgerEntry;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, UUID> {

    Page<LedgerEntry> findByAccountIdAndCreatedAtBetweenOrderByCreatedAtDesc(
            UUID accountId, OffsetDateTime from, OffsetDateTime to, Pageable pageable);

    List<LedgerEntry> findByTransactionId(UUID transactionId);

    @Query("""
            select coalesce(sum(case when e.entryType = 'CREDIT' then e.amountCents else -e.amountCents end), 0)
            from LedgerEntry e where e.accountId = :accountId
            """)
    long sumSignedByAccount(@Param("accountId") UUID accountId);

    @Query("""
            select new com.coreledger.domain.model.GlobalLedgerTotals(
              coalesce(sum(case when e.entryType = 'CREDIT' then e.amountCents else 0L end), 0L),
              coalesce(sum(case when e.entryType = 'DEBIT' then e.amountCents else 0L end), 0L)
            )
            from LedgerEntry e
            """)
    GlobalLedgerTotals sumGlobalTotals();

    @Query("select coalesce(sum(e.amountCents), 0) from LedgerEntry e where e.entryType = 'CREDIT'")
    long sumTotalCredits();

    @Query("select coalesce(sum(e.amountCents), 0) from LedgerEntry e where e.entryType = 'DEBIT'")
    long sumTotalDebits();
}
