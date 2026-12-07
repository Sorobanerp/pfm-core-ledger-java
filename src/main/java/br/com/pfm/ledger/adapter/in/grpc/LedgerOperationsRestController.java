package br.com.pfm.ledger.adapter.in.grpc;

import br.com.pfm.ledger.application.port.in.LedgerOperationsUseCase;
import br.com.pfm.ledger.application.port.in.LedgerOperationsUseCase.RecordTransactionCommand;
import br.com.pfm.ledger.application.port.in.LedgerOperationsUseCase.RegisterCardCommand;
import br.com.pfm.ledger.application.port.in.LedgerOperationsUseCase.TransactionResult;
import br.com.pfm.ledger.application.port.in.ProcessReceiptUseCase;
import br.com.pfm.ledger.application.port.in.ProcessReceiptUseCase.ProcessReceiptCommand;
import br.com.pfm.ledger.application.port.in.ProcessReceiptUseCase.ProcessReceiptOutput;
import br.com.pfm.ledger.domain.CreditCard;
import br.com.pfm.ledger.domain.InstallmentSchedule;
import br.com.pfm.ledger.domain.LedgerEntry;
import br.com.pfm.ledger.domain.Money;
import br.com.pfm.ledger.domain.ReceiptReconciliationEngine;
import br.com.pfm.ledger.infrastructure.AuthenticatedActorContext;
import br.com.pfm.ledger.infrastructure.TenantContextHolder;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

/**
 * Internal (east-west, Cloud Map {@code pfm-<env>.internal:18200}) JSON/HTTP adapter used by the
 * Ingestion BFF to persist cards, transactions, refunds and NFC-e receipts in PostgreSQL under RLS.
 * Every call requires the {@code X-Tenant-ID} header, bound to the Java 25 {@code ScopedValue}.
 */
@RestController
@RequestMapping("/pfm.v1.CoreLedgerService")
public class LedgerOperationsRestController {

    public record CreateCardRequest(String issuer, String last4, String creditLimit, Integer closingDay, Integer dueDay) {
    }

    public record RecordTransactionRequest(
            String cardId, String description, String amount, String currency, String categoryCode,
            String paymentMethod, String competenceDate, Integer installmentTotal, Integer installmentCurrent,
            String idempotencyKey) {
    }

    public record RefundRequest(String transactionId, String idempotencyKey) {
    }

    public record IncomeRequest(String monthlyNetIncome) {
    }

    public record ReceiptItemRequest(String ean, String description, String quantity, String unitOfMeasure,
                                     String unitPrice, String totalPrice) {
    }

    public record IngestReceiptRequest(String accessKey, String merchantTaxId, String merchantName, String issuedAt,
                                       String totalAmount, String currency, String cardId, String idempotencyKey,
                                       List<ReceiptItemRequest> items) {
    }

    private final LedgerOperationsUseCase operations;
    private final ProcessReceiptUseCase processReceiptUseCase;

    public LedgerOperationsRestController(LedgerOperationsUseCase operations, ProcessReceiptUseCase processReceiptUseCase) {
        this.operations = operations;
        this.processReceiptUseCase = processReceiptUseCase;
    }

    private AuthenticatedActorContext resolveAndVerifyTenantActor(UUID requestedTenantId) {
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

    @PostMapping("/CreateCreditCard")
    public ResponseEntity<Map<String, Object>> createCreditCard(
            @RequestHeader("X-Tenant-ID") UUID tenantId, @RequestBody CreateCardRequest request) throws Exception {
        AuthenticatedActorContext actor = resolveAndVerifyTenantActor(tenantId);
        LedgerOperationsUseCase.CardResult result = TenantContextHolder.callWithActor(actor, () ->
                operations.registerCard(tenantId, new RegisterCardCommand(
                        request.issuer(), request.last4(), decimal(request.creditLimit(), "creditLimit"),
                        request.closingDay(), request.dueDay())));
        Map<String, Object> body = cardJson(result.card());
        body.put("issuer", request.issuer() == null ? null : request.issuer().trim().toUpperCase());
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(body);
    }

    @GetMapping("/ListCreditCards")
    public Map<String, Object> listCreditCards(@RequestHeader("X-Tenant-ID") UUID tenantId) throws Exception {
        AuthenticatedActorContext actor = resolveAndVerifyTenantActor(tenantId);
        List<CreditCard> cards = TenantContextHolder.callWithActor(actor, () -> operations.listCards(tenantId));
        List<Map<String, Object>> items = new ArrayList<>();
        cards.forEach(c -> items.add(cardJson(c)));
        return Map.of("items", items, "count", items.size());
    }

    @PostMapping("/RecordTransaction")
    public ResponseEntity<Map<String, Object>> recordTransaction(
            @RequestHeader("X-Tenant-ID") UUID tenantId, @RequestBody RecordTransactionRequest request) throws Exception {
        AuthenticatedActorContext actor = resolveAndVerifyTenantActor(tenantId);
        TransactionResult result = TenantContextHolder.callWithActor(actor, () ->
                operations.recordTransaction(tenantId, new RecordTransactionCommand(
                        request.cardId() == null || request.cardId().isBlank() ? null : uuid(request.cardId(), "cardId"),
                        request.description(), decimal(request.amount(), "amount"), request.currency(),
                        request.categoryCode(), request.paymentMethod(),
                        request.competenceDate() == null || request.competenceDate().isBlank()
                                ? null : date(request.competenceDate()),
                        request.installmentTotal(), request.installmentCurrent(), request.idempotencyKey())));
        return ResponseEntity.status(result.idempotentReplay() ? HttpStatus.OK : HttpStatus.CREATED)
                .body(transactionJson(result));
    }

    @PostMapping("/RefundTransaction")
    public ResponseEntity<Map<String, Object>> refundTransaction(
            @RequestHeader("X-Tenant-ID") UUID tenantId, @RequestBody RefundRequest request) throws Exception {
        AuthenticatedActorContext actor = resolveAndVerifyTenantActor(tenantId);
        TransactionResult result = TenantContextHolder.callWithActor(actor, () ->
                operations.refundTransaction(tenantId, uuid(request.transactionId(), "transactionId"), request.idempotencyKey()));
        Map<String, Object> body = transactionJson(result);
        body.put("refundId", result.entry().id().toString());
        body.put("originalTransactionId", result.entry().originalTransactionId() == null
                ? null : result.entry().originalTransactionId().toString());
        return ResponseEntity.status(result.idempotentReplay() ? HttpStatus.OK : HttpStatus.CREATED).body(body);
    }

    @GetMapping("/ListTransactions")
    public Map<String, Object> listTransactions(@RequestHeader("X-Tenant-ID") UUID tenantId) throws Exception {
        AuthenticatedActorContext actor = resolveAndVerifyTenantActor(tenantId);
        List<LedgerEntry> entries = TenantContextHolder.callWithActor(actor, () -> operations.listTransactions(tenantId));
        List<Map<String, Object>> items = new ArrayList<>();
        entries.forEach(e -> items.add(entryJson(e)));
        return Map.of("items", items, "count", items.size());
    }

    @PostMapping("/SetMonthlyNetIncome")
    public Map<String, Object> setMonthlyNetIncome(
            @RequestHeader("X-Tenant-ID") UUID tenantId, @RequestBody IncomeRequest request) throws Exception {
        AuthenticatedActorContext actor = resolveAndVerifyTenantActor(tenantId);
        TenantContextHolder.callWithActor(actor, () -> {
            operations.setMonthlyNetIncome(tenantId, decimal(request.monthlyNetIncome(), "monthlyNetIncome"));
            return Boolean.TRUE;
        });
        return Map.of("tenantId", tenantId.toString(), "monthlyNetIncome", request.monthlyNetIncome());
    }

    @PostMapping("/IngestReceipt")
    public Map<String, Object> ingestReceipt(
            @RequestHeader("X-Tenant-ID") UUID tenantId, @RequestBody IngestReceiptRequest request) throws Exception {
        AuthenticatedActorContext actor = resolveAndVerifyTenantActor(tenantId);
        List<ProcessReceiptUseCase.ReceiptLineItemDto> items = new ArrayList<>();
        int seq = 1;
        for (ReceiptItemRequest it : request.items() == null ? List.<ReceiptItemRequest>of() : request.items()) {
            BigDecimal qty = decimal(it.quantity() == null ? "1" : it.quantity(), "quantity");
            BigDecimal unit = decimal(it.unitPrice(), "unitPrice");
            String total = it.totalPrice() != null && !it.totalPrice().isBlank()
                    ? it.totalPrice() : unit.multiply(qty).toPlainString();
            items.add(new ProcessReceiptUseCase.ReceiptLineItemDto(
                    seq++, it.ean(), it.description() == null ? "ITEM" : it.description(), qty.toPlainString(),
                    it.unitOfMeasure() == null ? "UN" : it.unitOfMeasure(), unit.toPlainString(), total));
        }
        java.time.Instant issuedAt = request.issuedAt() == null || request.issuedAt().isBlank()
                ? java.time.Instant.now() : java.time.Instant.parse(request.issuedAt());
        ProcessReceiptCommand command = new ProcessReceiptCommand(
                tenantId, request.idempotencyKey(), request.accessKey(), request.merchantTaxId(),
                request.merchantName() == null ? "MERCHANT" : request.merchantName(), issuedAt,
                decimal(request.totalAmount(), "totalAmount").toPlainString(), request.currency(),
                request.cardId() == null || request.cardId().isBlank() ? null : uuid(request.cardId(), "cardId"),
                null, items);
        ProcessReceiptOutput out = TenantContextHolder.callWithActor(actor, () -> {
            operations.ensureTenant(tenantId);
            return processReceiptUseCase.processReceipt(command);
        });
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("receiptId", out.receiptId().toString());
        body.put("reconciliationStatus", out.reconciliationStatus());
        body.put("matchedTransactionId", out.matchedTransactionId() == null ? null : out.matchedTransactionId().toString());
        body.put("matchConfidence", out.matchConfidence());
        body.put("itemsIngested", items.size());
        body.put("hasInflationAlerts", out.hasInflationAlerts());
        List<Map<String, Object>> alerts = new ArrayList<>();
        for (ReceiptReconciliationEngine.PriceInflationAlert a : out.inflationAlerts()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ean", a.ean());
            m.put("description", a.description());
            m.put("previousUnitPrice", a.previousUnitPrice().toCanonicalString());
            m.put("currentUnitPrice", a.currentUnitPrice().toCanonicalString());
            m.put("inflationPercentage", a.inflationPercentage().toPlainString());
            m.put("previousPurchaseDate", a.previousPurchaseDate() == null ? null : a.previousPurchaseDate().toString());
            m.put("alert", "PERSONAL_INFLATION_DETECTED");
            alerts.add(m);
        }
        body.put("inflationAlerts", alerts);
        return body;
    }

    private static Map<String, Object> cardJson(CreditCard c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("cardId", c.id().toString());
        m.put("tenantId", c.tenantId().toString());
        m.put("cardName", c.cardName());
        m.put("last4", c.cardLastFour());
        m.put("creditLimit", c.creditLimit().toCanonicalString());
        m.put("availableLimit", c.availableLimit().toCanonicalString());
        m.put("closingDay", c.closingDay());
        m.put("dueDay", c.dueDay());
        m.put("currency", c.creditLimit().currency());
        m.put("status", "ACTIVE");
        return m;
    }

    private static Map<String, Object> entryJson(LedgerEntry e) {
        Money signed = e.entryType() == LedgerEntry.EntryType.REFUND_CREDIT ? e.amount().multiply(-1) : e.amount();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("transactionId", e.id().toString());
        m.put("cardId", e.creditCardId() == null ? null : e.creditCardId().toString());
        m.put("entryType", e.entryType().name());
        m.put("direction", e.direction().name());
        m.put("amount", signed.toCanonicalString());
        m.put("currency", e.amount().currency());
        m.put("categoryCode", e.categoryCode());
        m.put("subcategoryCode", e.subcategoryCode());
        m.put("competenceDate", e.competenceDate().toString());
        m.put("description", e.description());
        m.put("originalTransactionId", e.originalTransactionId() == null ? null : e.originalTransactionId().toString());
        m.put("reconciliationStatus", e.reconciliationStatus().name());
        m.put("createdAt", e.createdAt().toString());
        return m;
    }

    private static Map<String, Object> transactionJson(TransactionResult r) {
        Map<String, Object> m = entryJson(r.entry());
        m.put("currentCompetenceSpend", r.currentCompetenceSpend().toCanonicalString());
        m.put("cardAvailableLimit", r.cardAvailableLimit() == null ? null : r.cardAvailableLimit().toCanonicalString());
        m.put("idempotentReplay", r.idempotentReplay());
        List<Map<String, Object>> schedule = new ArrayList<>();
        for (InstallmentSchedule s : r.schedules()) {
            Map<String, Object> sm = new LinkedHashMap<>();
            sm.put("installmentNumber", s.installmentNumber());
            sm.put("totalInstallments", s.totalInstallments());
            sm.put("competenceMonth", s.competenceMonth());
            sm.put("dueDate", s.dueDate().toString());
            sm.put("amount", s.amount().toCanonicalString());
            sm.put("status", s.status().name());
            schedule.add(sm);
        }
        m.put("installmentTotal", schedule.isEmpty() ? 1 : schedule.size());
        m.put("installmentSchedule", schedule);
        return m;
    }

    private static BigDecimal decimal(String raw, String field) {
        try {
            return new BigDecimal(raw == null ? "" : raw.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(field + " must be a valid decimal string");
        }
    }

    private static UUID uuid(String raw, String field) {
        try {
            return UUID.fromString(raw == null ? "" : raw.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(field + " must be a valid UUID");
        }
    }

    private static LocalDate date(String raw) {
        try {
            return LocalDate.parse(raw.trim());
        } catch (java.time.format.DateTimeParseException ex) {
            throw new IllegalArgumentException("competenceDate must be YYYY-MM-DD");
        }
    }
}
