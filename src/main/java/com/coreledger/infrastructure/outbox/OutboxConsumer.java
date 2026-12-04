package com.coreledger.infrastructure.outbox;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** Consumidor de exemplo: restaura o traceId do HTTP original no MDC dos logs e deduplica por messageId. */
@Component
public class OutboxConsumer {

    public static final String TRACE_HEADER = "x-trace-id";
    private static final String DEDUP_PREFIX = "coreledger:outbox:consumed:";
    private static final Duration DEDUP_TTL = Duration.ofHours(24);
    private static final Logger log = LoggerFactory.getLogger(OutboxConsumer.class);

    private final MeterRegistry meterRegistry;
    private final StringRedisTemplate redisTemplate;

    public OutboxConsumer(MeterRegistry meterRegistry) {
        this(meterRegistry, null);
    }

    @Autowired
    public OutboxConsumer(MeterRegistry meterRegistry, ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this.meterRegistry = meterRegistry;
        this.redisTemplate = redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null;
    }

    @RabbitListener(queues = RabbitConfig.QUEUE)
    public void onMessage(@Payload String payload,
                          @Header(name = TRACE_HEADER, required = false) String traceId,
                          @Header(name = AmqpHeaders.MESSAGE_ID, required = false) String messageId) {
        String dedupKey = (messageId != null && !messageId.isBlank()) ? DEDUP_PREFIX + messageId : null;
        boolean dedupKeySet = false;
        if (dedupKey != null && redisTemplate != null) {
            try {
                Boolean fresh = redisTemplate.opsForValue().setIfAbsent(dedupKey, "1", DEDUP_TTL);
                if (Boolean.FALSE.equals(fresh)) {
                    log.debug("Mensagem outbox duplicada ignorada: {}", messageId);
                    meterRegistry.counter("ledger.events.deduplicated").increment();
                    return;
                }
                dedupKeySet = Boolean.TRUE.equals(fresh);
            } catch (Exception e) {
                log.warn("Falha ao consultar deduplicação no Redis para messageId {}: {}", messageId, e.getMessage());
            }
        }
        try {
            onEvent(payload, traceId);
        } catch (RuntimeException ex) {
            if (dedupKeySet && redisTemplate != null) {
                try {
                    redisTemplate.delete(dedupKey);
                } catch (Exception deleteEx) {
                    log.warn("Falha ao liberar chave de deduplicação no Redis para messageId {}: {}",
                            messageId, deleteEx.getMessage());
                }
            }
            throw ex;
        }
    }

    public void onEvent(String payload, String traceId) {
        String previous = MDC.get("traceId");
        if (traceId != null) {
            MDC.put("traceId", traceId);
        }
        try {
            log.info("Evento de transação consumido: {}", payload);
            meterRegistry.counter("ledger.events.consumed").increment();
        } finally {
            if (previous == null) {
                MDC.remove("traceId");
            } else {
                MDC.put("traceId", previous);
            }
        }
    }
}
