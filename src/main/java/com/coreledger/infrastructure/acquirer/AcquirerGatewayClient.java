package com.coreledger.infrastructure.acquirer;

import com.coreledger.domain.exception.AcquirerUnavailableException;
import com.coreledger.domain.exception.BusinessRuleException;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.ClientHttpRequestFactories;
import org.springframework.boot.web.client.ClientHttpRequestFactorySettings;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.Map;

/**
 * Cliente da adquirente externa protegido por Circuit Breaker + Retry (instância "acquirerGateway").
 * Falhas viram {@link AcquirerUnavailableException} (HTTP 503) e incrementam a métrica de fallback.
 */
@Component
public class AcquirerGatewayClient {

    private static final Logger log = LoggerFactory.getLogger(AcquirerGatewayClient.class);

    private final RestClient restClient;
    private final MeterRegistry meterRegistry;
    /** Referência ao próprio proxy para que as anotações Resilience4j sejam aplicadas. */
    private final AcquirerGatewayClient self;

    public AcquirerGatewayClient(@Value("${coreledger.acquirer.base-url}") String baseUrl,
                                 @Value("${coreledger.acquirer.connect-timeout:1s}") Duration connectTimeout,
                                 @Value("${coreledger.acquirer.read-timeout:2s}") Duration readTimeout,
                                 MeterRegistry meterRegistry,
                                 @Lazy AcquirerGatewayClient self) {
        var settings = ClientHttpRequestFactorySettings.DEFAULTS
                .withConnectTimeout(connectTimeout).withReadTimeout(readTimeout);
        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(ClientHttpRequestFactories.get(settings))
                .build();
        this.meterRegistry = meterRegistry;
        this.self = self;
    }

    public void authorizeWithFallback(String reference, long amountCents) {
        try {
            self.authorize(reference, amountCents);
        } catch (BusinessRuleException ex) {
            throw ex;
        } catch (Exception ex) {
            meterRegistry.counter("acquirer.fallback.total", "cause", ex.getClass().getSimpleName()).increment();
            throw new AcquirerUnavailableException("Adquirente indisponível, tente novamente mais tarde.", ex);
        }
    }

    @Retry(name = "acquirerGateway")
    @CircuitBreaker(name = "acquirerGateway")
    public void authorize(String reference, long amountCents) {
        try {
            restClient.post()
                    .uri("/authorize")
                    .header("Idempotency-Key", reference)
                    .body(Map.of("reference", reference, "amountCents", amountCents))
                    .retrieve()
                    .toBodilessEntity();
        } catch (HttpClientErrorException ex) {
            int status = ex.getStatusCode().value();
            if (isTransientOrInfraClientError(status)) {
                throw ex;
            }
            throw new BusinessRuleException("Autorização recusada pela adquirente (" + status + ").");
        }
    }

    /** Compensação (estorno) com retentativa automática quando a liquidação interna falha após autorização externa. */
    public void voidAuthorization(String reference, long amountCents) {
        try {
            self.executeVoid(reference, amountCents);
            meterRegistry.counter("acquirer.void.total", "status", "SUCCESS").increment();
        } catch (Exception ex) {
            meterRegistry.counter("acquirer.void.total", "status", "FAILURE").increment();
            log.error("Falha ao estornar autorização {} na adquirente (requer conciliação manual): {}",
                    reference, ex.getMessage());
        }
    }

    @Retry(name = "acquirerGateway")
    public void executeVoid(String reference, long amountCents) {
        restClient.post()
                .uri("/void")
                .header("Idempotency-Key", reference + "-void")
                .body(Map.of("reference", reference, "amountCents", amountCents))
                .retrieve()
                .toBodilessEntity();
    }

    private static boolean isTransientOrInfraClientError(int status) {
        return status == 408 || status == 429 || status == 401 || status == 403;
    }
}
