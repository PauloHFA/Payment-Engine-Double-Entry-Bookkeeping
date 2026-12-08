package com.coreledger.domain.service;

import com.coreledger.domain.exception.AccountNotFoundException;
import com.coreledger.domain.exception.BusinessRuleException;
import com.coreledger.domain.model.Account;
import com.coreledger.domain.model.GlobalLedgerTotals;
import com.coreledger.domain.model.LedgerEntry;
import com.coreledger.domain.model.TransactionEntity;
import com.coreledger.domain.repository.AccountRepository;
import com.coreledger.domain.repository.LedgerEntryRepository;
import com.coreledger.domain.repository.TransactionRepository;
import io.micrometer.tracing.Tracer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.UUID;

@Service
public class AccountService {

    public static final UUID TREASURY_ACCOUNT_ID = UUID.fromString("00000000-0000-0000-0000-000000000000");
    public static final String TREASURY_ACCOUNT_NUMBER = "0000-TREASURY";
    private static final long TREASURY_INITIAL_POOL = 100_000_000_000_000L;

    public record AccountIntegrity(UUID accountId, long balanceCents, long ledgerSumCents, boolean consistent) {
    }

    public record GlobalIntegrity(long totalCreditsCents, long totalDebitsCents, long netSumCents, boolean consistent) {
    }

    private final AccountRepository accountRepository;
    private final TransactionRepository transactionRepository;
    private final LedgerEntryRepository entryRepository;
    private final ObjectProvider<Tracer> tracer;

    public AccountService(AccountRepository accountRepository, TransactionRepository transactionRepository,
                          LedgerEntryRepository entryRepository) {
        this(accountRepository, transactionRepository, entryRepository, null);
    }

    @Autowired
    public AccountService(AccountRepository accountRepository, TransactionRepository transactionRepository,
                          LedgerEntryRepository entryRepository, ObjectProvider<Tracer> tracer) {
        this.accountRepository = accountRepository;
        this.transactionRepository = transactionRepository;
        this.entryRepository = entryRepository;
        this.tracer = tracer;
    }

    /**
     * Cria a conta. Se houver saldo inicial, a operação é liquidada como Double-Entry Bookkeeping
     * debitando a conta de Tesouraria Central e creditando a nova conta, mantendo a soma global zero.
     */
    @Transactional
    public Account create(String holderName, String accountNumber, long initialBalanceCents) {
        if (initialBalanceCents < 0) {
            throw new IllegalArgumentException("Saldo inicial não pode ser negativo.");
        }
        if (accountRepository.existsByAccountNumber(accountNumber)) {
            throw new BusinessRuleException("Número de conta já existente.");
        }
        Account account = new Account(holderName, accountNumber);
        if (initialBalanceCents > 0) {
            Account treasury = accountRepository.findByIdWithLock(TREASURY_ACCOUNT_ID)
                    .orElseGet(() -> accountRepository.save(
                            new Account(TREASURY_ACCOUNT_ID, "CoreLedger Central Treasury",
                                    TREASURY_ACCOUNT_NUMBER, TREASURY_INITIAL_POOL)));
            treasury.debit(initialBalanceCents);
            account.credit(initialBalanceCents);
            accountRepository.save(treasury);
            accountRepository.save(account);

            TransactionEntity tx = transactionRepository.save(new TransactionEntity(
                    "OPENING-" + account.getId(), initialBalanceCents, "OPENING", "Saldo de abertura", currentTraceId()));
            entryRepository.save(new LedgerEntry(tx.getId(), treasury.getId(), LedgerEntry.DEBIT, initialBalanceCents));
            entryRepository.save(new LedgerEntry(tx.getId(), account.getId(), LedgerEntry.CREDIT, initialBalanceCents));
        } else {
            accountRepository.save(account);
        }
        return account;
    }

    @Transactional(readOnly = true)
    public Page<Account> list(Pageable pageable) {
        return accountRepository.findByIdNot(TREASURY_ACCOUNT_ID, pageable);
    }

    @Transactional(readOnly = true)
    public Account get(UUID id) {
        return accountRepository.findById(id).orElseThrow(() -> new AccountNotFoundException("Conta não encontrada"));
    }

    @Transactional(readOnly = true)
    public Page<LedgerEntry> statement(
            UUID accountId, OffsetDateTime from, OffsetDateTime to, Pageable pageable) {
        get(accountId);
        return entryRepository.findByAccountIdAndCreatedAtBetweenOrderByCreatedAtDesc(accountId, from, to, pageable);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AccountIntegrity checkAccountIntegrity(UUID accountId) {
        Account account = get(accountId);
        long ledgerSum = entryRepository.sumSignedByAccount(accountId);
        return new AccountIntegrity(accountId, account.getBalanceCents(), ledgerSum,
                account.getBalanceCents() == ledgerSum);
    }

    @Transactional(readOnly = true)
    public long ledgerSum(UUID accountId) {
        get(accountId);
        return entryRepository.sumSignedByAccount(accountId);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public GlobalIntegrity globalIntegrity() {
        GlobalLedgerTotals totals = entryRepository.sumGlobalTotals();
        long credits = totals.totalCreditsCents();
        long debits = totals.totalDebitsCents();
        long net = credits - debits;
        return new GlobalIntegrity(credits, debits, net, net == 0);
    }

    private String currentTraceId() {
        Tracer t = tracer != null ? tracer.getIfAvailable() : null;
        if (t == null || t.currentSpan() == null) {
            return null;
        }
        return t.currentSpan().context().traceId();
    }
}
