package com.coreledger.infrastructure.outbox;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import static org.assertj.core.api.Assertions.assertThat;

class OutboxConsumerTest {

    private SimpleMeterRegistry meterRegistry;
    private OutboxConsumer consumer;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        consumer = new OutboxConsumer(meterRegistry);
    }

    @Test
    @DisplayName("Propaga traceId para o MDC durante processamento e limpa ao concluir")
    void propagatesTraceIdToMdcAndIncrementsCounter() {
        String testTraceId = "trace-otel-999";
        String payload = "{\"transactionId\":\"tx-123\"}";

        Logger logger = (Logger) LoggerFactory.getLogger(OutboxConsumer.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            consumer.onEvent(payload, testTraceId);
        } finally {
            logger.detachAppender(appender);
        }

        // Verifica que traceId estava presente no MDC no momento do log durante a execução
        assertThat(appender.list).hasSize(1);
        assertThat(appender.list.get(0).getMDCPropertyMap()).containsEntry("traceId", testTraceId);

        // MDC deve ser limpo após a conclusão
        assertThat(MDC.get("traceId")).isNull();
        assertThat(meterRegistry.get("ledger.events.consumed").counter().count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("Consome evento sem traceId preservando MDC anterior")
    void consumesWithoutTraceId() {
        MDC.put("traceId", "previous-trace");
        consumer.onEvent("{}", null);

        assertThat(MDC.get("traceId")).isEqualTo("previous-trace");
        MDC.remove("traceId");

        assertThat(meterRegistry.get("ledger.events.consumed").counter().count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("Ignora mensagem duplicada com mesmo messageId usando deduplicação Redis")
    @SuppressWarnings("unchecked")
    void deduplicatesRepeatedMessageId() {
        org.springframework.data.redis.core.StringRedisTemplate redis =
                org.mockito.Mockito.mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        org.springframework.data.redis.core.ValueOperations<String, String> ops =
                org.mockito.Mockito.mock(org.springframework.data.redis.core.ValueOperations.class);
        org.mockito.Mockito.when(redis.opsForValue()).thenReturn(ops);
        org.mockito.Mockito.when(ops.setIfAbsent(
                org.mockito.ArgumentMatchers.eq("coreledger:outbox:consumed:msg-1"),
                org.mockito.ArgumentMatchers.eq("1"),
                org.mockito.ArgumentMatchers.any(java.time.Duration.class)))
                .thenReturn(true, false);

        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<org.springframework.data.redis.core.StringRedisTemplate> provider =
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        org.mockito.Mockito.when(provider.getIfAvailable()).thenReturn(redis);

        OutboxConsumer dedupConsumer = new OutboxConsumer(meterRegistry, provider);
        dedupConsumer.onMessage("{}", "tr-1", "msg-1");
        dedupConsumer.onMessage("{}", "tr-1", "msg-1");

        assertThat(meterRegistry.get("ledger.events.consumed").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get("ledger.events.deduplicated").counter().count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("Libera chave de deduplicação no Redis quando processamento da mensagem falha")
    @SuppressWarnings("unchecked")
    void releasesDedupKeyWhenProcessingFails() {
        org.springframework.data.redis.core.StringRedisTemplate redis =
                org.mockito.Mockito.mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        org.springframework.data.redis.core.ValueOperations<String, String> ops =
                org.mockito.Mockito.mock(org.springframework.data.redis.core.ValueOperations.class);
        org.mockito.Mockito.when(redis.opsForValue()).thenReturn(ops);
        org.mockito.Mockito.when(ops.setIfAbsent(
                org.mockito.ArgumentMatchers.eq("coreledger:outbox:consumed:msg-fail"),
                org.mockito.ArgumentMatchers.eq("1"),
                org.mockito.ArgumentMatchers.any(java.time.Duration.class)))
                .thenReturn(true);

        org.springframework.beans.factory.ObjectProvider<org.springframework.data.redis.core.StringRedisTemplate> provider =
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        org.mockito.Mockito.when(provider.getIfAvailable()).thenReturn(redis);

        OutboxConsumer failingConsumer = new OutboxConsumer(meterRegistry, provider) {
            @Override
            public void onEvent(String payload, String traceId) {
                throw new IllegalStateException("Falha transitória ao processar evento");
            }
        };

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> failingConsumer.onMessage("{}", "tr-1", "msg-fail"))
                .isInstanceOf(IllegalStateException.class);

        org.mockito.Mockito.verify(redis).delete("coreledger:outbox:consumed:msg-fail");
    }
}
