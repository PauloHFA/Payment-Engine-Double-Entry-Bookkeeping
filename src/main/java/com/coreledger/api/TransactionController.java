package com.coreledger.api;

import com.coreledger.api.dto.TransactionDetailsResponse;
import com.coreledger.api.dto.TransferRequest;
import com.coreledger.api.dto.TransferResponse;
import com.coreledger.domain.exception.AccountNotFoundException;
import com.coreledger.domain.model.TransactionEntity;
import com.coreledger.domain.repository.LedgerEntryRepository;
import com.coreledger.domain.repository.TransactionRepository;
import com.coreledger.domain.service.TransferOrchestrator;
import com.coreledger.infrastructure.idempotency.IdempotentEndpoint;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/transactions")
@Tag(name = "Transações")
public class TransactionController {

    private final TransferOrchestrator orchestrator;
    private final TransactionRepository transactionRepository;
    private final LedgerEntryRepository ledgerEntryRepository;

    public TransactionController(
            TransferOrchestrator orchestrator,
            TransactionRepository transactionRepository,
            LedgerEntryRepository ledgerEntryRepository) {
        this.orchestrator = orchestrator;
        this.transactionRepository = transactionRepository;
        this.ledgerEntryRepository = ledgerEntryRepository;
    }

    @PostMapping
    @IdempotentEndpoint
    @Operation(summary = "Transfere valores entre contas (partidas dobradas)",
            description = "Exige escopo payment:write e o cabeçalho Idempotency-Key.")
    @ApiResponses({
            @ApiResponse(responseCode = "201", description = "Transferência efetuada"),
            @ApiResponse(responseCode = "400", description = "Payload inválido ou Idempotency-Key ausente"),
            @ApiResponse(responseCode = "401", description = "Token ausente ou inválido"),
            @ApiResponse(responseCode = "403", description = "Escopo insuficiente"),
            @ApiResponse(responseCode = "409", description = "Requisição com a mesma chave em processamento"),
            @ApiResponse(responseCode = "422", description = "Saldo insuficiente ou regra de negócio violada"),
            @ApiResponse(responseCode = "503", description = "Adquirente indisponível")
    })
    public ResponseEntity<TransferResponse> transfer(
            @Parameter(description = "Chave única da operação", required = true)
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody TransferRequest request) {
        TransferOrchestrator.Type type = request.type() == null ? TransferOrchestrator.Type.INTERNAL : request.type();
        UUID id = orchestrator.transfer(idempotencyKey, request.sourceAccountId(), request.targetAccountId(),
                request.amountCents(), request.description(), type);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(new TransferResponse(id, "COMPLETED", request.amountCents()));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Consulta detalhes da transação e seus lançamentos contábeis. Exige escopo ledger:read.")
    public TransactionDetailsResponse get(@PathVariable UUID id) {
        TransactionEntity tx = transactionRepository.findById(id)
                .orElseThrow(() -> new AccountNotFoundException("Transação não encontrada"));
        return TransactionDetailsResponse.from(tx, ledgerEntryRepository.findByTransactionId(id));
    }
}
