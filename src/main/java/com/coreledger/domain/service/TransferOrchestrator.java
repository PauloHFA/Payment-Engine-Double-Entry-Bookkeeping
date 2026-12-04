package com.coreledger.domain.service;

import com.coreledger.domain.exception.BusinessRuleException;
import com.coreledger.infrastructure.acquirer.AcquirerGatewayClient;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Tracer;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Orquestra a transferência: (opcional) autorização na adquirente, trava distribuída Redisson por conta
 * (fora da transação de banco) e execução ACID com retry em conflito otimista (@Version).
 */
@Service
public class TransferOrchestrator {

    public enum Type { INTERNAL, EXTERNAL }

    private static final int MAX_OPTIMISTIC_RETRIES = 3;
    private static final Logger log = LoggerFactory.getLogger(TransferOrchestrator.class);

    private final LedgerTransferService transferService;
    private final RedissonClient redisson;
    private final AcquirerGatewayClient acquirer;
    private final MeterRegistry meterRegistry;
    private final ObjectProvider<Tracer> tracer;
    private final long lockWaitSeconds;
    private final long lockLeaseSeconds;

    public TransferOrchestrator(LedgerTransferService transferService,
                                RedissonClient redisson,
                                AcquirerGatewayClient acquirer,
                                MeterRegistry meterRegistry,
                                ObjectProvider<Tracer> tracer,
                                @Value("${coreledger.lock.wait-seconds:15}") long lockWaitSeconds,
                                @Value("${coreledger.lock.lease-seconds:-1}") long lockLeaseSeconds) {
        this.transferService = transferService;
        this.redisson = redisson;
        this.acquirer = acquirer;
        this.meterRegistry = meterRegistry;
        this.tracer = tracer;
        this.lockWaitSeconds = lockWaitSeconds;
        this.lockLeaseSeconds = lockLeaseSeconds;
    }

    public UUID transfer(String idempotencyKey, UUID sourceId, UUID targetId, long amountCents,
                         String description, Type type) {
        if (amountCents <= 0) {
            throw new IllegalArgumentException("O valor deve ser maior que zero.");
        }
        if (sourceId.equals(targetId)) {
            throw new IllegalArgumentException("Conta de origem e destino devem ser diferentes.");
        }
        if (AccountService.TREASURY_ACCOUNT_ID.equals(sourceId)
                || AccountService.TREASURY_ACCOUNT_ID.equals(targetId)) {
            throw new BusinessRuleException("Operações diretas envolvendo a conta de Tesouraria Central não são permitidas.");
        }
        String traceId = currentTraceId();

        List<UUID> ids = new ArrayList<>(List.of(sourceId, targetId));
        ids.sort(UUID::compareTo);
        List<RLock> locks = new ArrayList<>();
        boolean acquirerAuthorized = false;
        try {
            for (UUID id : ids) {
                RLock lock = redisson.getLock("coreledger:lock:account:" + id);
                boolean acquired = lockLeaseSeconds <= 0
                        ? lock.tryLock(lockWaitSeconds, TimeUnit.SECONDS) // ativa watchdog do Redisson
                        : lock.tryLock(lockWaitSeconds, lockLeaseSeconds, TimeUnit.SECONDS);
                if (!acquired) {
                    throw new ConcurrencyFailureException("Conta em alta concorrência, tente novamente.");
                }
                locks.add(lock);
            }
            if (type == Type.EXTERNAL) {
                transferService.validateAccountsAndBalance(sourceId, targetId, amountCents);
                acquirer.authorizeWithFallback(idempotencyKey, amountCents);
                acquirerAuthorized = true;
            }
            return executeWithRetry(idempotencyKey, sourceId, targetId, amountCents, description, traceId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (acquirerAuthorized) {
                acquirer.voidAuthorization(idempotencyKey, amountCents);
            }
            throw new ConcurrencyFailureException("Interrompido aguardando trava da conta.", e);
        } catch (RuntimeException e) {
            if (acquirerAuthorized) {
                acquirer.voidAuthorization(idempotencyKey, amountCents);
            }
            throw e;
        } finally {
            for (int i = locks.size() - 1; i >= 0; i--) {
                RLock lock = locks.get(i);
                try {
                    if (lock.isHeldByCurrentThread()) {
                        lock.unlock();
                    }
                } catch (RuntimeException unlockEx) {
                    log.warn("Falha ao liberar lock distribuído {}: {}", lock.getName(), unlockEx.getMessage());
                }
            }
        }
    }

    private UUID executeWithRetry(String key, UUID s, UUID t, long amount, String description, String traceId) {
        for (int attempt = 1; ; attempt++) {
            try {
                return transferService.executeTransfer(key, s, t, amount, description, traceId);
            } catch (ConcurrencyFailureException ex) { // inclui ObjectOptimisticLockingFailureException
                meterRegistry.counter("ledger.optimistic.retries").increment();
                if (attempt >= MAX_OPTIMISTIC_RETRIES) {
                    throw ex;
                }
            }
        }
    }

    private String currentTraceId() {
        Tracer t = tracer.getIfAvailable();
        if (t == null || t.currentSpan() == null) {
            return null;
        }
        return t.currentSpan().context().traceId();
    }
}
