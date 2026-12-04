package com.coreledger.infrastructure.acquirer;

import com.coreledger.domain.exception.AcquirerUnavailableException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class AcquirerGatewayClientTest {

    private SimpleMeterRegistry meterRegistry;
    private AcquirerGatewayClient proxyMock;
    private AcquirerGatewayClient client;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        proxyMock = mock(AcquirerGatewayClient.class);
        client = new AcquirerGatewayClient(
                "http://localhost:9999",
                Duration.ofSeconds(1),
                Duration.ofSeconds(2),
                meterRegistry,
                proxyMock
        );
    }

    @Test
    @DisplayName("Executa com sucesso sem acionar fallback")
    void authorizeSuccess() {
        doNothing().when(proxyMock).authorize("ref-1", 5000L);

        client.authorizeWithFallback("ref-1", 5000L);

        verify(proxyMock).authorize("ref-1", 5000L);
        assertThat(meterRegistry.find("acquirer.fallback.total").counter()).isNull();
    }

    @Test
    @DisplayName("Aciona fallback e incrementa métrica quando adquirente falha")
    void authorizeFailsTriggersFallback() {
        doThrow(new RuntimeException("Connection Timeout")).when(proxyMock).authorize("ref-2", 10000L);

        assertThatThrownBy(() -> client.authorizeWithFallback("ref-2", 10000L))
                .isInstanceOf(AcquirerUnavailableException.class)
                .hasMessageContaining("Adquirente indisponível");

        assertThat(meterRegistry.get("acquirer.fallback.total").tag("cause", "RuntimeException").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("Recusa 4xx da adquirente propaga BusinessRuleException sem incrementar fallback")
    void authorizeClientErrorPropagatesBusinessRuleWithoutFallback() {
        doThrow(new com.coreledger.domain.exception.BusinessRuleException("Recusada"))
                .when(proxyMock).authorize("ref-3", 2000L);

        assertThatThrownBy(() -> client.authorizeWithFallback("ref-3", 2000L))
                .isInstanceOf(com.coreledger.domain.exception.BusinessRuleException.class);

        assertThat(meterRegistry.find("acquirer.fallback.total").counter()).isNull();
    }

    @Test
    @DisplayName("429 e 408 da adquirente são tratados como falha transitória (503) e não como regra de negócio (422)")
    void rateLimitAndTimeoutAreNotConvertedToBusinessRule() {
        com.github.tomakehurst.wiremock.WireMockServer wireMock = new com.github.tomakehurst.wiremock.WireMockServer(0);
        wireMock.start();
        try {
            wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(
                    com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo("/authorize"))
                    .withHeader("Idempotency-Key", com.github.tomakehurst.wiremock.client.WireMock.equalTo("ref-429"))
                    .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(429)));
            wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(
                    com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo("/authorize"))
                    .withHeader("Idempotency-Key", com.github.tomakehurst.wiremock.client.WireMock.equalTo("ref-422"))
                    .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(422)));

            AcquirerGatewayClient realClient = new AcquirerGatewayClient(
                    "http://localhost:" + wireMock.port(),
                    Duration.ofSeconds(1),
                    Duration.ofSeconds(2),
                    meterRegistry,
                    null);

            assertThatThrownBy(() -> realClient.authorize("ref-429", 1000L))
                    .isInstanceOf(org.springframework.web.client.HttpClientErrorException.TooManyRequests.class);

            assertThatThrownBy(() -> realClient.authorize("ref-422", 1000L))
                    .isInstanceOf(com.coreledger.domain.exception.BusinessRuleException.class);
        } finally {
            wireMock.stop();
        }
    }

    @Test
    @DisplayName("voidAuthorization delega ao proxy com retry e registra métrica de sucesso/falha")
    void voidAuthorizationDelegatesToSelfAndTracksMetrics() {
        doNothing().when(proxyMock).executeVoid("ref-v1", 3000L);
        client.voidAuthorization("ref-v1", 3000L);
        verify(proxyMock).executeVoid("ref-v1", 3000L);
        assertThat(meterRegistry.get("acquirer.void.total").tag("status", "SUCCESS").counter().count()).isEqualTo(1.0);

        doThrow(new RuntimeException("Acquirer down")).when(proxyMock).executeVoid("ref-v2", 3000L);
        client.voidAuthorization("ref-v2", 3000L);
        assertThat(meterRegistry.get("acquirer.void.total").tag("status", "FAILURE").counter().count()).isEqualTo(1.0);
    }
}
