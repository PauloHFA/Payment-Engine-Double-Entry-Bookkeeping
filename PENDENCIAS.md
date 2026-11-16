# Pendências e Próximos Passos — Motor-Pagamentos-Partidas-Dobradas

Documento técnico consolidando as correções aplicadas, o que ainda falta implementar/validar no projeto e o que depende de ambiente externo, credenciais ou decisões suas.

---

## Correções Já Implementadas nesta Rodada

- **Hardening de segurança (`DevSecurityConfig`, `DevAuthController`, `SecurityConfiguration`, `application.yml`, `application-dev.yml`):**
  - `coreledger.dev-auth.enabled` alterado para `matchIfMissing = false` (desativado por padrão fora do perfil `dev`).
  - `management.endpoint.health.show-details` alterado para `when-authorized`.
- **Consistência em transferências `EXTERNAL` (`TransferOrchestrator`, `LedgerTransferService`, `AcquirerGatewayClient`):**
  - Pré-validação de existência das contas e saldo suficiente (`validateAccountsAndBalance`) sob lock distribuído **antes** de autorizar na adquirente externa.
  - Compensação (`voidAuthorization` -> `POST /void`) caso a liquidação interna falhe após autorização externa.
  - Envio de `Idempotency-Key` para a adquirente e tradução de erros `4xx` para `BusinessRuleException` (sem retry/abertura indevida do Circuit Breaker).
- **Idempotência e tratamento de erros (`IdempotencyAspect`, `GlobalExceptionHandler`):**
  - Validação de fingerprint SHA-256 do payload (`422` em caso de reuso da mesma `Idempotency-Key` com payload divergente).
  - Mapeamento explícito de `DataIntegrityViolationException` -> `409 Conflict` e fallback `Exception` sanitizado -> `500` em RFC 7807.
- **Novos endpoints e resiliência de mensageria (`TransactionController`, `AccountController`, `LedgerController`, `OutboxAdminController`, `OutboxPublisher`, `OutboxConsumer`):**
  - `GET /api/v1/transactions/{id}`, `GET /api/v1/accounts`, `GET /api/v1/ledger/integrity` (soma zero global) e `POST /api/v1/admin/outbox/replay-failed`.
  - Deduplicação por `messageId` no `OutboxConsumer` via Redis e não-bloqueio de lote em erro permanente de parse JSON no `OutboxPublisher`.
- **Containerização e CI:** adicionados `Dockerfile`, `.github/workflows/ci.yml` e healthchecks no `docker-compose.yml`.

---

## 1. O que falta fazer no projeto (Pendências Técnicas / Melhorias Futuras)

### 1.1 Execução da suíte de integração real (`CoreLedgerIT.java`)
- **Situação atual:** Os testes unitários e de fatia (`mvn test`) rodam sem Docker, mas `CoreLedgerIT.java` (Testcontainers com PostgreSQL 16, Redis 7, RabbitMQ 3.13 e WireMock cobrindo CA-01 a CA-06) exige Docker daemon ativo.
- **O que falta:** Executar `mvn clean verify` em ambiente com Docker para validar `FOR UPDATE SKIP LOCKED`, `JSONB`, Redisson lock real, RabbitMQ Publisher Confirms/DLQ e métricas Prometheus.

### 1.2 Idempotência persistente após expiração do TTL de 24h no Redis
- **Situação atual:** `IdempotencyAspect` armazena o replay cacheado no Redis por **24 horas**, enquanto `transactions.idempotency_key` possui restrição `UNIQUE` permanente no PostgreSQL. Um reenvio após 24h agora retorna `409 Conflict` limpo (em vez de `500`), porém não devolve o payload original cacheado.
- **O que falta:** Caso o contrato exija replay transparente mesmo após expiração no Redis, consultar `transactionRepository.findByIdempotencyKey(key)` (ou persistir a resposta serializada em tabela dedicada `idempotency_records`) quando não houver entrada no Redis.

### 1.3 Conciliação assíncrona / Saga de estornos pendentes da adquirente
- **Situação atual:** `AcquirerGatewayClient.voidAuthorization(...)` executa estorno síncrono *best-effort* e registra métrica `acquirer.void.total{status=FAILURE}` + log de erro se o `/void` falhar.
- **O que falta:** Persistir um evento de compensação em `outbox_events` (ex.: `AcquirerVoidRequested`) quando `/void` falhar por indisponibilidade temporária, garantindo retentativa assíncrona garantida até confirmação.

### 1.4 Consistência contábil da conta Tesouraria (`0000-TREASURY`) e gestão de status de conta
- **Situação atual:** A conta `0000-TREASURY` é inicializada em `V2__outbox_retry_and_treasury.sql` com `balance_cents = 100000000000000` sem lançamento de abertura em `ledger_entries`, e `accounts` não possui coluna de status (`ACTIVE`/`FROZEN`/`CLOSED`).
- **O que falta:**
  - Ajustar `GET /api/v1/ledger/accounts/{id}/integrity` (ou registrar lançamento de gênese contábil para a Tesouraria) caso a conta Tesouraria também seja auditada pelo endpoint.
  - Adicionar ciclo de vida de contas (bloqueio/congelamento e encerramento) e controle de limites operacionais, se exigido pelo domínio.

### 1.5 Suíte de testes automatizados dedicada para `OutboxConsumer` / DLQ real e CI Failsafe
- **O que falta:** Estender `.github/workflows/ci.yml` com um job de `mvn -B verify` (aproveitando Docker disponível nos runners Linux do GitHub Actions) para rodar `CoreLedgerIT` automaticamente em cada PR/push.

---

## 2. O que depende de você (Decisões, Infraestrutura e Credenciais)

| Item | O que precisa ser definido / fornecido | Impacto direto |
|---|---|---|
| **1. Docker ativo para `mvn clean verify`** | Iniciar Docker Desktop / daemon no ambiente local ou rodar no GitHub Actions. | Permite validar `CoreLedgerIT` (CA-01 a CA-06) contra PostgreSQL, Redis e RabbitMQ reais. |
| **2. Provedor OAuth2 / OIDC (`JWKS_URI`)** | Informar URL JWKS real do provedor (Keycloak, Auth0, Entra ID, Cognito) e confirmar o nome da claim de escopos (`scope` / `scp`) e o escopo administrativo para `/api/v1/admin/outbox/replay-failed`. | Necessário para autenticação real em produção com `CORELEDGER_DEV_AUTH_ENABLED=false`. |
| **3. Contrato real da adquirente externa** | Definir `ACQUIRER_URL`, formato exato dos endpoints `/authorize` e `/void` (ou estorno/cancelamento), autenticação mTLS/API Key/Bearer e headers esperados. | Necessário para ativar transferências `Type.EXTERNAL` fora de mocks. |
| **4. Collector OpenTelemetry (OTLP) e Prometheus/Grafana** | Informar endpoint OTLP (`OTEL_EXPORTER_OTLP_ENDPOINT`) e instância Prometheus/Grafana de destino. | Fecha rastreamento distribuído ponta a ponta e alertas (`acquirer.void.total`, `ledger.outbox.deadletter.total`). |
| **5. Política de idempotência após 24h e ciclo de contas** | Decidir se reenvios após 24h devem retornar `409` (atual) ou replay completo via PostgreSQL, e se haverá bloqueio/encerramento de contas. | Define eventual migration `V3`. |
| **6. Registry e Deploy** | Definir registry (`GHCR`, `ECR`, `Docker Hub`), cluster/ambiente alvo e secrets de CI/CD. | Permite publicar a imagem do `Dockerfile` via workflow. |
| **7. Commit e Push das alterações** | Confirmar se deseja commitar e enviar as correções atuais + `PENDENCIAS.md` para `origin/main`. | Mantém o repositório remoto sincronizado. |

---

## 3. Referência rápida de execução

- **Testes unitários e de fatia:** `mvn test`
- **Testes de integração completos (requer Docker):** `mvn clean verify`
- **Execução local com Swagger JWT habilitado:**
  ```bash
  docker compose up -d
  mvn spring-boot:run -Dspring-boot.run.profiles=dev
  ```
- **Variáveis principais em produção:** `DB_URL`, `DB_USER`, `DB_PASS`, `REDIS_HOST`, `REDIS_PORT`, `RABBIT_HOST`, `RABBIT_PORT`, `RABBIT_USER`, `RABBIT_PASS`, `JWKS_URI`, `ACQUIRER_URL`, `CORELEDGER_DEV_AUTH_ENABLED=false`, `OUTBOX_MAX_RETRIES=5`.
