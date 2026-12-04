package com.coreledger.api;

import com.coreledger.api.dto.GlobalIntegrityResponse;
import com.coreledger.domain.model.Account;
import com.coreledger.domain.repository.OutboxRepository;
import com.coreledger.domain.service.AccountService;
import com.coreledger.infrastructure.security.ProblemDetailSecurityHandlers;
import com.coreledger.infrastructure.security.SecurityConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest({AccountController.class, LedgerController.class, OutboxAdminController.class})
@Import({SecurityConfiguration.class, ProblemDetailSecurityHandlers.class, GlobalExceptionHandler.class})
class AccountAndLedgerControllerWebTest {

    @Autowired MockMvc mvc;
    @MockBean AccountService accountService;
    @MockBean OutboxRepository outboxRepository;
    @MockBean JwtDecoder jwtDecoder;

    @Test
    void listAccountsPaginatedWorksWithReadScope() throws Exception {
        Account acc = new Account(UUID.randomUUID(), "Maria", "0001-1", 25_000L);
        when(accountService.list(any(Pageable.class))).thenReturn(new PageImpl<>(List.of(acc)));

        mvc.perform(get("/api/v1/accounts")
                        .with(jwt().authorities(() -> "SCOPE_ledger:read")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].accountNumber").value("0001-1"))
                .andExpect(jsonPath("$.content[0].balanceCents").value(25000));
    }

    @Test
    void globalIntegrityReturnsZeroSumCheck() throws Exception {
        when(accountService.globalIntegrity()).thenReturn(new GlobalIntegrityResponse(50_000L, 50_000L, 0L, true));

        mvc.perform(get("/api/v1/ledger/integrity")
                        .with(jwt().authorities(() -> "SCOPE_ledger:read")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.consistent").value(true))
                .andExpect(jsonPath("$.netSumCents").value(0));
    }

    @Test
    void accountIntegrityUsesSingleConsistentServiceCall() throws Exception {
        UUID accountId = UUID.randomUUID();
        when(accountService.checkAccountIntegrity(accountId))
                .thenReturn(new AccountService.AccountIntegrity(accountId, 12_000L, 12_000L, true));

        mvc.perform(get("/api/v1/ledger/accounts/" + accountId + "/integrity")
                        .with(jwt().authorities(() -> "SCOPE_ledger:read")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.consistent").value(true))
                .andExpect(jsonPath("$.balanceCents").value(12000))
                .andExpect(jsonPath("$.ledgerSumCents").value(12000));
    }

    @Test
    void replayFailedOutboxRequiresOutboxAdminScopeOnly() throws Exception {
        when(outboxRepository.replayFailedEvents()).thenReturn(3);

        mvc.perform(post("/api/v1/admin/outbox/replay-failed")
                        .with(jwt().authorities(() -> "SCOPE_ledger:read")))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/admin/outbox/replay-failed")
                        .with(jwt().authorities(() -> "SCOPE_payment:write")))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/admin/outbox/replay-failed")
                        .with(jwt().authorities(() -> "SCOPE_outbox:admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayedCount").value(3))
                .andExpect(jsonPath("$.status").value("PENDING"));
    }

    @Test
    void prometheusAndSwaggerAreNotPublicByDefault() throws Exception {
        mvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isUnauthorized());

        mvc.perform(get("/actuator/prometheus")
                        .with(jwt().authorities(() -> "SCOPE_ledger:read")))
                .andExpect(status().isForbidden());

        mvc.perform(get("/swagger-ui.html"))
                .andExpect(status().isUnauthorized());

        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isUnauthorized());
    }
}
