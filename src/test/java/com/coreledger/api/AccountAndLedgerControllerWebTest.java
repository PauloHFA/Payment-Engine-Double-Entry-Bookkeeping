package com.coreledger.api;

import com.coreledger.domain.model.Account;
import com.coreledger.domain.service.AccountService;
import com.coreledger.domain.service.OutboxAdminService;
import com.coreledger.infrastructure.security.ProblemDetailSecurityHandlers;
import com.coreledger.infrastructure.security.SecurityConfiguration;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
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
    @MockBean OutboxAdminService outboxAdminService;
    @MockBean JwtDecoder jwtDecoder;

    @Test
    void listAccountsPaginatedWorksWithReadScopeAndDeterministicSort() throws Exception {
        Account acc = new Account(UUID.randomUUID(), "Maria", "0001-1", 25_000L);
        when(accountService.list(any(Pageable.class))).thenReturn(new PageImpl<>(List.of(acc)));

        mvc.perform(get("/api/v1/accounts")
                        .with(jwt().authorities(() -> "SCOPE_ledger:read")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].accountNumber").value("0001-1"))
                .andExpect(jsonPath("$.content[0].balanceCents").value(25000));

        ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);
        verify(accountService).list(pageableCaptor.capture());
        assertThat(pageableCaptor.getValue().getSort())
                .isEqualTo(Sort.by(Sort.Direction.ASC, "createdAt", "id"));
    }

    @Test
    void rejectsInvalidPaginationAndDateRangeWith400() throws Exception {
        mvc.perform(get("/api/v1/accounts?page=-1&size=10")
                        .with(jwt().authorities(() -> "SCOPE_ledger:read")))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/v1/ledger/accounts/" + UUID.randomUUID() + "/entries")
                        .param("from", "2026-02-10T00:00:00Z")
                        .param("to", "2026-02-01T00:00:00Z")
                        .with(jwt().authorities(() -> "SCOPE_ledger:read")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void globalIntegrityReturnsZeroSumCheck() throws Exception {
        when(accountService.globalIntegrity())
                .thenReturn(new AccountService.GlobalIntegrity(50_000L, 50_000L, 0L, true));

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
        when(outboxAdminService.replayFailedEvents()).thenReturn(3);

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
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.instance").value("/actuator/prometheus"));

        mvc.perform(get("/actuator/prometheus")
                        .with(jwt().authorities(() -> "SCOPE_ledger:read")))
                .andExpect(status().isForbidden());

        mvc.perform(get("/swagger-ui.html"))
                .andExpect(status().isUnauthorized());

        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isUnauthorized());
    }
}
