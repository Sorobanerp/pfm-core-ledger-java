package br.com.pfm.ledger.adapter.in.grpc;

import br.com.pfm.ledger.application.port.in.GetTenantFinancialSummaryUseCase;
import br.com.pfm.ledger.application.port.in.GetTenantFinancialSummaryUseCase.TenantFinancialSummaryOutput;
import br.com.pfm.ledger.application.port.in.ProcessReceiptUseCase;
import br.com.pfm.ledger.application.port.in.ProcessReceiptUseCase.ProcessReceiptCommand;
import br.com.pfm.ledger.application.port.in.ProcessReceiptUseCase.ProcessReceiptOutput;
import br.com.pfm.ledger.infrastructure.AuthenticatedActorContext;
import br.com.pfm.ledger.infrastructure.TenantContextHolder;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

/**
 * Inbound gRPC / HTTP Server Adapter exposing {@code ProcessReceipt} and {@code GetTenantFinancialSummary}.
 * Requires a cryptographically verified {@link AuthenticatedActorContext} and enforces
 * {@code actor.tenantId().equals(requestTenantId)} (401 if unauthenticated, 403 on cross-tenant mismatch).
 */
@Component
@RestController
@RequestMapping("/pfm.v1.CoreLedgerService")
public class CoreLedgerGrpcServerAdapter {

    private final ProcessReceiptUseCase processReceiptUseCase;
    private final GetTenantFinancialSummaryUseCase financialSummaryUseCase;
    private final ExecutorService grpcVirtualExecutor;

    public CoreLedgerGrpcServerAdapter(
            ProcessReceiptUseCase processReceiptUseCase,
            GetTenantFinancialSummaryUseCase financialSummaryUseCase
    ) {
        this.processReceiptUseCase = Objects.requireNonNull(processReceiptUseCase, "processReceiptUseCase must not be null");
        this.financialSummaryUseCase = Objects.requireNonNull(financialSummaryUseCase, "financialSummaryUseCase must not be null");
        this.grpcVirtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
    }

    private AuthenticatedActorContext resolveAndVerifyTenantActor(UUID requestedTenantId) {
        Objects.requireNonNull(requestedTenantId, "tenantId must not be null");
        AuthenticatedActorContext actor;
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes servletAttrs) {
            actor = AuthenticatedActorGrpcInterceptor.verifyHttpRequestActor(servletAttrs.getRequest(), false);
        } else {
            actor = TenantContextHolder.currentActor()
                    .orElseThrow(() -> new ResponseStatusException(
                            HttpStatus.UNAUTHORIZED, "Missing cryptographic authentication token"));
        }
        if (actor.tenantId() == null || !actor.tenantId().equals(requestedTenantId)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Authenticated actor tenant does not match requested tenantId");
        }
        return actor;
    }

    @PostMapping("/ProcessReceipt")
    public ProcessReceiptOutput processReceipt(@RequestBody ProcessReceiptCommand request) throws Exception {
        Objects.requireNonNull(request, "request must not be null");
        AuthenticatedActorContext actor = resolveAndVerifyTenantActor(request.tenantId());
        Future<ProcessReceiptOutput> future = grpcVirtualExecutor.submit(() ->
                TenantContextHolder.callWithActor(actor, () -> processReceiptUseCase.processReceipt(request))
        );
        return future.get();
    }

    @GetMapping("/GetTenantFinancialSummary")
    public TenantFinancialSummaryOutput getTenantFinancialSummary(
            @RequestHeader("X-Tenant-ID") UUID tenantId,
            @RequestParam("referenceMonth") String referenceMonth,
            @RequestParam(value = "currency", defaultValue = "BRL") String currency
    ) throws Exception {
        AuthenticatedActorContext actor = resolveAndVerifyTenantActor(tenantId);
        Future<TenantFinancialSummaryOutput> future = grpcVirtualExecutor.submit(() ->
                TenantContextHolder.callWithActor(
                        actor,
                        () -> financialSummaryUseCase.getTenantFinancialSummary(tenantId, referenceMonth, currency)
                )
        );
        return future.get();
    }
}
