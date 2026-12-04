package com.coreledger.infrastructure.idempotency;

import com.coreledger.domain.exception.BusinessRuleException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.aspectj.lang.ProceedingJoinPoint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class IdempotencyAspectTest {

    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOperations;
    private ObjectMapper objectMapper;
    private IdempotencyAspect aspect;
    private ProceedingJoinPoint pjp;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        valueOperations = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        objectMapper = new ObjectMapper();
        aspect = new IdempotencyAspect(redisTemplate, objectMapper);
        pjp = mock(ProceedingJoinPoint.class);
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
        SecurityContextHolder.clearContext();
    }

    private void mockRequest(String idempotencyKey) {
        mockRequest("POST", "/api/v1/transactions", "operador-1", idempotencyKey);
    }

    private void mockRequest(String method, String uri, String subject, String idempotencyKey) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        if (idempotencyKey != null) {
            request.addHeader(IdempotencyAspect.HEADER, idempotencyKey);
        }
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        if (subject != null) {
            SecurityContextHolder.getContext().setAuthentication(
                    new TestingAuthenticationToken(subject, "n/a", "SCOPE_payment:write"));
        } else {
            SecurityContextHolder.clearContext();
        }
    }

    private static String defaultRedisKey(String idempotencyKey) {
        return IdempotencyAspect.buildRedisKey("operador-1", "POST", "/api/v1/transactions", idempotencyKey);
    }

    @Test
    @DisplayName("Rejeita requisição sem cabeçalho Idempotency-Key com 400 Bad Request")
    void missingIdempotencyKeyThrows400() {
        mockRequest(null);
        assertThatThrownBy(() -> aspect.checkIdempotency(pjp))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    @DisplayName("Primeira execução adquire lock IN_PROGRESS e grava COMPLETED ao concluir")
    void firstExecutionSucceeds() throws Throwable {
        mockRequest("K-123");
        String redisKey = defaultRedisKey("K-123");

        when(valueOperations.setIfAbsent(eq(redisKey), eq("IN_PROGRESS"), any(Duration.class))).thenReturn(true);
        when(pjp.proceed()).thenReturn(ResponseEntity.status(HttpStatus.CREATED).body(Map.of("id", "tx-1")));

        Object result = aspect.checkIdempotency(pjp);

        assertThat(result).isNotNull();
        verify(valueOperations).setIfAbsent(eq(redisKey), eq("IN_PROGRESS"), eq(IdempotencyAspect.IN_PROGRESS_TTL));
        verify(valueOperations).set(eq(redisKey), contains("COMPLETED|201"), eq(IdempotencyAspect.COMPLETED_TTL));
    }

    @Test
    @DisplayName("Requisição concorrente com chave IN_PROGRESS retorna 409 Conflict")
    void concurrentExecutionReturns409() {
        mockRequest("K-CONCURRENT");
        String redisKey = defaultRedisKey("K-CONCURRENT");

        when(valueOperations.setIfAbsent(eq(redisKey), eq("IN_PROGRESS"), any(Duration.class))).thenReturn(false);
        when(valueOperations.get(redisKey)).thenReturn("IN_PROGRESS");

        assertThatThrownBy(() -> aspect.checkIdempotency(pjp))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    @DisplayName("Reenvio com chave COMPLETED retorna resposta original com header Idempotent-Replayed")
    void replayCompletedReturnsCachedResponse() throws Throwable {
        mockRequest("K-REPLAY");
        String redisKey = defaultRedisKey("K-REPLAY");

        when(valueOperations.setIfAbsent(eq(redisKey), eq("IN_PROGRESS"), any(Duration.class))).thenReturn(false);
        when(valueOperations.get(redisKey)).thenReturn("COMPLETED|201|{\"transactionId\":\"tx-99\"}");

        Object result = aspect.checkIdempotency(pjp);

        assertThat(result).isInstanceOf(ResponseEntity.class);
        ResponseEntity<?> response = (ResponseEntity<?>) result;
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        verify(pjp, never()).proceed();
    }

    @Test
    @DisplayName("Reenvio de operação rejeitada por regra de negócio retorna 422")
    void replayFailedBusinessRuleReturns422() {
        mockRequest("K-FAIL");
        String redisKey = defaultRedisKey("K-FAIL");

        when(valueOperations.setIfAbsent(eq(redisKey), eq("IN_PROGRESS"), any(Duration.class))).thenReturn(false);
        when(valueOperations.get(redisKey)).thenReturn("FAILED|Saldo insuficiente para a operação.");

        assertThatThrownBy(() -> aspect.checkIdempotency(pjp))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
    }

    @Test
    @DisplayName("Exceção transitória ou inesperada deleta a chave no Redis permitindo nova tentativa")
    void unexpectedExceptionClearsKey() throws Throwable {
        mockRequest("K-ERR");
        String redisKey = defaultRedisKey("K-ERR");

        when(valueOperations.setIfAbsent(eq(redisKey), eq("IN_PROGRESS"), any(Duration.class))).thenReturn(true);
        when(pjp.proceed()).thenThrow(new RuntimeException("DB Connection Timeout"));

        assertThatThrownBy(() -> aspect.checkIdempotency(pjp)).isInstanceOf(RuntimeException.class);
        verify(redisTemplate).delete(redisKey);
    }

    @Test
    @DisplayName("Violação de regra de negócio grava FAILED no Redis")
    void businessRuleExceptionStoresFailed() throws Throwable {
        mockRequest("K-BIZ");
        String redisKey = defaultRedisKey("K-BIZ");

        when(valueOperations.setIfAbsent(eq(redisKey), eq("IN_PROGRESS"), any(Duration.class))).thenReturn(true);
        when(pjp.proceed()).thenThrow(new BusinessRuleException("Conta bloqueada"));

        assertThatThrownBy(() -> aspect.checkIdempotency(pjp)).isInstanceOf(BusinessRuleException.class);
        verify(valueOperations).set(eq(redisKey), eq("FAILED|422|Conta bloqueada"), any(Duration.class));
    }

    @Test
    @DisplayName("Rejeita com 422 quando a mesma Idempotency-Key é reutilizada com payload divergente")
    void rejectsPayloadMismatchWith422() throws Throwable {
        mockRequest("K-HASH");
        String redisKey = defaultRedisKey("K-HASH");

        ProceedingJoinPoint firstPjp = mock(ProceedingJoinPoint.class);
        when(firstPjp.getArgs()).thenReturn(new Object[]{Map.of("amountCents", 1000)});
        when(valueOperations.setIfAbsent(eq(redisKey), startsWith("IN_PROGRESS|"), any(Duration.class))).thenReturn(true);
        when(firstPjp.proceed()).thenReturn(ResponseEntity.status(HttpStatus.CREATED).body(Map.of("id", "tx-1")));

        aspect.checkIdempotency(firstPjp);

        org.mockito.ArgumentCaptor<String> storedCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(valueOperations).set(eq(redisKey), storedCaptor.capture(), any(Duration.class));
        String storedCompleted = storedCaptor.getValue();

        ProceedingJoinPoint secondPjp = mock(ProceedingJoinPoint.class);
        when(secondPjp.getArgs()).thenReturn(new Object[]{Map.of("amountCents", 9999)});
        when(valueOperations.setIfAbsent(eq(redisKey), startsWith("IN_PROGRESS|"), any(Duration.class))).thenReturn(false);
        when(valueOperations.get(redisKey)).thenReturn(storedCompleted);

        assertThatThrownBy(() -> aspect.checkIdempotency(secondPjp))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
    }

    @Test
    @DisplayName("Isola chaves de idempotência entre usuários distintos impedindo vazamento cross-user")
    void isolatesKeysAcrossDifferentSubjects() throws Throwable {
        String keyAlice = IdempotencyAspect.buildRedisKey("alice", "POST", "/api/v1/transactions", "ORDER-1");
        String keyBob = IdempotencyAspect.buildRedisKey("bob", "POST", "/api/v1/transactions", "ORDER-1");
        assertThat(keyAlice).isNotEqualTo(keyBob);

        mockRequest("POST", "/api/v1/transactions", "alice", "ORDER-1");
        when(valueOperations.setIfAbsent(eq(keyAlice), eq("IN_PROGRESS"), any(Duration.class))).thenReturn(true);
        when(pjp.proceed()).thenReturn(ResponseEntity.status(HttpStatus.CREATED).body(Map.of("id", "tx-alice")));
        aspect.checkIdempotency(pjp);

        mockRequest("POST", "/api/v1/transactions", "bob", "ORDER-1");
        ProceedingJoinPoint bobPjp = mock(ProceedingJoinPoint.class);
        when(valueOperations.setIfAbsent(eq(keyBob), eq("IN_PROGRESS"), any(Duration.class))).thenReturn(true);
        when(bobPjp.proceed()).thenReturn(ResponseEntity.status(HttpStatus.CREATED).body(Map.of("id", "tx-bob")));
        Object bobResult = aspect.checkIdempotency(bobPjp);

        verify(bobPjp).proceed();
        assertThat(((ResponseEntity<?>) bobResult).getBody()).isEqualTo(Map.of("id", "tx-bob"));
    }

    @Test
    @DisplayName("Isola chaves de idempotência entre rotas HTTP distintas")
    void isolatesKeysAcrossDifferentRoutes() {
        String txKey = IdempotencyAspect.buildRedisKey("alice", "POST", "/api/v1/transactions", "REQ-1");
        String accKey = IdempotencyAspect.buildRedisKey("alice", "POST", "/api/v1/accounts", "REQ-1");
        assertThat(txKey).isNotEqualTo(accKey);
    }

    @Test
    @DisplayName("Falha ao gravar cache no Redis após commit bem-sucedido ainda retorna a resposta ao cliente")
    void returnsResponseWhenRedisWriteFailsAfterCommit() throws Throwable {
        mockRequest("K-REDIS-POST-COMMIT");
        String redisKey = defaultRedisKey("K-REDIS-POST-COMMIT");
        ResponseEntity<Map<String, String>> expected = ResponseEntity.status(HttpStatus.CREATED).body(Map.of("id", "tx-ok"));

        when(valueOperations.setIfAbsent(eq(redisKey), eq("IN_PROGRESS"), eq(IdempotencyAspect.IN_PROGRESS_TTL)))
                .thenReturn(true);
        when(pjp.proceed()).thenReturn(expected);
        doThrow(new RuntimeException("Redis timeout")).when(valueOperations)
                .set(eq(redisKey), contains("COMPLETED|201"), eq(IdempotencyAspect.COMPLETED_TTL));

        Object result = aspect.checkIdempotency(pjp);

        assertThat(result).isSameAs(expected);
        verify(redisTemplate, never()).delete(redisKey);
    }

    @Test
    @DisplayName("Preserva HTTP 400 no replay de IllegalArgumentException em vez de converter para 422")
    void replaysIllegalArgumentExceptionAs400() throws Throwable {
        mockRequest("K-400");
        String redisKey = defaultRedisKey("K-400");

        when(valueOperations.setIfAbsent(eq(redisKey), eq("IN_PROGRESS"), eq(IdempotencyAspect.IN_PROGRESS_TTL)))
                .thenReturn(true);
        when(pjp.proceed()).thenThrow(new IllegalArgumentException("Conta de origem e destino devem ser diferentes."));

        assertThatThrownBy(() -> aspect.checkIdempotency(pjp)).isInstanceOf(IllegalArgumentException.class);

        org.mockito.ArgumentCaptor<String> storedCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(valueOperations).set(eq(redisKey), storedCaptor.capture(), eq(IdempotencyAspect.COMPLETED_TTL));

        when(valueOperations.setIfAbsent(eq(redisKey), eq("IN_PROGRESS"), eq(IdempotencyAspect.IN_PROGRESS_TTL)))
                .thenReturn(false);
        when(valueOperations.get(redisKey)).thenReturn(storedCaptor.getValue());

        assertThatThrownBy(() -> aspect.checkIdempotency(pjp))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    @DisplayName("Rejeita Idempotency-Key acima de 120 caracteres com 400 sem acessar o Redis")
    void rejectsOversizedIdempotencyKeyWith400() {
        mockRequest("k".repeat(121));

        assertThatThrownBy(() -> aspect.checkIdempotency(pjp))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));

        verifyNoInteractions(valueOperations);
    }
}
