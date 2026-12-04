package com.coreledger.infrastructure.idempotency;

import com.coreledger.domain.exception.BusinessRuleException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;

/**
 * Idempotência via Redis (SETNX + TTL) com validação de fingerprint do payload.
 * Estados v2:
 *  - IN_PROGRESS|<hash> (409)
 *  - COMPLETED|<hash>|<status>|<json> (reenvio com mesmo payload devolve resposta original)
 *  - FAILED|<hash>|<mensagem> (erro determinístico; reenvio devolve 422)
 * Também aceita formato legado sem hash. Falhas transitórias liberam a chave.
 */
@Aspect
@Component
public class IdempotencyAspect {

    public static final String HEADER = "Idempotency-Key";
    public static final int MAX_KEY_LENGTH = 120;
    static final String PREFIX = "coreledger:idemp:";
    static final Duration IN_PROGRESS_TTL = Duration.ofSeconds(120);
    static final Duration COMPLETED_TTL = Duration.ofHours(24);
    private static final Logger log = LoggerFactory.getLogger(IdempotencyAspect.class);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public IdempotencyAspect(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    @Around("@annotation(com.coreledger.infrastructure.idempotency.IdempotentEndpoint)")
    public Object checkIdempotency(ProceedingJoinPoint pjp) throws Throwable {
        HttpServletRequest request = currentRequest();
        String key = request.getHeader(HEADER);
        if (key == null || key.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Cabeçalho Idempotency-Key ausente.");
        }
        if (key.length() > MAX_KEY_LENGTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Cabeçalho Idempotency-Key excede o limite máximo de " + MAX_KEY_LENGTH + " caracteres.");
        }
        String requestHash = computeArgsHash(pjp.getArgs());
        String redisKey = buildRedisKey(currentSubject(), request.getMethod(), request.getRequestURI(), key);
        String initialValue = requestHash.isEmpty() ? "IN_PROGRESS" : "IN_PROGRESS|" + requestHash;

        Boolean acquired = redisTemplate.opsForValue().setIfAbsent(redisKey, initialValue, IN_PROGRESS_TTL);
        if (Boolean.FALSE.equals(acquired)) {
            return replay(redisTemplate.opsForValue().get(redisKey), requestHash);
        }
        try {
            Object response = pjp.proceed();
            try {
                redisTemplate.opsForValue().set(redisKey, serialize(response, requestHash), COMPLETED_TTL);
            } catch (Exception cacheEx) {
                log.error("Operação concluída com sucesso, mas falhou ao gravar cache de idempotência no Redis (chave={}): {}",
                        key, cacheEx.getMessage());
            }
            return response;
        } catch (BusinessRuleException | IllegalArgumentException ex) {
            int status = (ex instanceof IllegalArgumentException)
                    ? HttpStatus.BAD_REQUEST.value()
                    : HttpStatus.UNPROCESSABLE_ENTITY.value();
            String msg = ex.getMessage() != null ? ex.getMessage() : "";
            String failedValue = requestHash.isEmpty()
                    ? "FAILED|" + status + "|" + msg
                    : "FAILED|" + requestHash + "|" + status + "|" + msg;
            try {
                redisTemplate.opsForValue().set(redisKey, failedValue, COMPLETED_TTL);
            } catch (Exception cacheEx) {
                log.warn("Falha ao gravar estado FAILED de idempotência no Redis (chave={}): {}",
                        key, cacheEx.getMessage());
            }
            throw ex;
        } catch (Throwable ex) {
            try {
                redisTemplate.delete(redisKey);
            } catch (Exception deleteEx) {
                log.warn("Falha ao limpar chave de idempotência no Redis após erro transitório (chave={}): {}",
                        key, deleteEx.getMessage());
            }
            throw ex;
        }
    }

    private Object replay(String state, String requestHash) throws Exception {
        if (state == null || "IN_PROGRESS".equals(state)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Transação já está em processamento.");
        }
        if (state.startsWith("IN_PROGRESS|")) {
            String storedHash = state.substring("IN_PROGRESS|".length());
            verifyHashMatches(storedHash, requestHash);
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Transação já está em processamento.");
        }
        if (state.startsWith("FAILED|")) {
            String rest = state.substring("FAILED|".length());
            int sep = rest.indexOf('|');
            if (sep > 0 && looksLikeHash(rest.substring(0, sep))) {
                verifyHashMatches(rest.substring(0, sep), requestHash);
                rest = rest.substring(sep + 1);
            }
            int statusSep = rest.indexOf('|');
            if (statusSep > 0 && looksLikeHttpStatus(rest.substring(0, statusSep))) {
                int statusCode = Integer.parseInt(rest.substring(0, statusSep));
                throw new ResponseStatusException(HttpStatus.valueOf(statusCode), rest.substring(statusSep + 1));
            }
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, rest);
        }
        // COMPLETED|<hash>|<status>|<json> ou legado COMPLETED|<status>|<json>
        String[] parts = state.split("\\|", 4);
        if (parts.length == 4 && looksLikeHash(parts[1])) {
            verifyHashMatches(parts[1], requestHash);
            return buildReplayedResponse(Integer.parseInt(parts[2]), parts[3]);
        }
        String[] legacy = state.split("\\|", 3);
        return buildReplayedResponse(Integer.parseInt(legacy[1]), legacy[2]);
    }

    private ResponseEntity<?> buildReplayedResponse(int statusCode, String jsonBody) throws Exception {
        return ResponseEntity.status(statusCode)
                .header("Idempotent-Replayed", "true")
                .header("Content-Type", "application/json")
                .body(objectMapper.readTree(jsonBody));
    }

    private void verifyHashMatches(String storedHash, String currentHash) {
        if (!storedHash.isEmpty() && !currentHash.isEmpty() && !storedHash.equals(currentHash)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Chave de idempotência reutilizada com payload divergente.");
        }
    }

    private boolean looksLikeHash(String token) {
        return token.length() == 64 && token.chars().allMatch(c ->
                (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'));
    }

    private boolean looksLikeHttpStatus(String token) {
        return token.length() == 3 && token.chars().allMatch(Character::isDigit);
    }

    private String computeArgsHash(Object[] args) {
        if (args == null || args.length == 0) {
            return "";
        }
        try {
            byte[] serialized = objectMapper.writeValueAsBytes(args);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(serialized);
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            return "";
        }
    }

    private String serialize(Object response, String requestHash) throws Exception {
        int status = 200;
        Object body = response;
        if (response instanceof ResponseEntity<?> entity) {
            status = entity.getStatusCode().value();
            body = entity.getBody();
        }
        String json = objectMapper.writeValueAsString(body);
        if (requestHash.isEmpty()) {
            return "COMPLETED|" + status + "|" + json;
        }
        return "COMPLETED|" + requestHash + "|" + status + "|" + json;
    }

    /** Monta a chave Redis isolada por sujeito autenticado, método HTTP e rota. */
    public static String buildRedisKey(String subject, String method, String uri, String idempotencyKey) {
        String normalizedSubject = (subject == null || subject.isBlank()) ? "anonymous" : subject;
        String normalizedMethod = (method == null || method.isBlank()) ? "UNKNOWN" : method.toUpperCase();
        String normalizedUri = (uri == null || uri.isBlank()) ? "/" : uri;
        String scopeHash = sha256Hex(normalizedSubject + "\0" + normalizedMethod + "\0" + normalizedUri);
        return PREFIX + scopeHash + ":" + idempotencyKey;
    }

    private String currentSubject() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth.getName() == null || auth.getName().isBlank()) {
            return "anonymous";
        }
        return auth.getName();
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("Algoritmo SHA-256 indisponível", e);
        }
    }

    private HttpServletRequest currentRequest() {
        RequestAttributes attrs = RequestContextHolder.currentRequestAttributes();
        return ((ServletRequestAttributes) attrs).getRequest();
    }
}
