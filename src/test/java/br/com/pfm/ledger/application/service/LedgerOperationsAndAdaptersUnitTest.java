package br.com.pfm.ledger.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import br.com.pfm.ledger.adapter.in.grpc.AuthenticatedActorGrpcInterceptor;
import br.com.pfm.ledger.adapter.in.grpc.LedgerOperationsRestController;
import br.com.pfm.ledger.adapter.in.grpc.LedgerRestExceptionHandler;
import br.com.pfm.ledger.adapter.in.grpc.TenantAdminGrpcServerAdapter;
import br.com.pfm.ledger.adapter.in.grpc.TraceContextServerInterceptor;
import br.com.pfm.ledger.adapter.in.grpc.LedgerOperationsRestController.CreateCardRequest;
import br.com.pfm.ledger.adapter.in.grpc.LedgerOperationsRestController.IncomeRequest;
import br.com.pfm.ledger.adapter.in.grpc.LedgerOperationsRestController.IngestReceiptRequest;
import br.com.pfm.ledger.adapter.in.grpc.LedgerOperationsRestController.ReceiptItemRequest;
import br.com.pfm.ledger.adapter.in.grpc.LedgerOperationsRestController.RecordTransactionRequest;
import br.com.pfm.ledger.adapter.in.grpc.LedgerOperationsRestController.RefundRequest;
import br.com.pfm.ledger.adapter.in.kafka.RedpandaCategorizedConsumerLoop;
import br.com.pfm.ledger.application.port.in.CommitCategorizedTransactionUseCase;
import br.com.pfm.ledger.application.port.in.CommitCategorizedTransactionUseCase.CommitTransactionResult;
import br.com.pfm.ledger.application.port.in.LedgerOperationsUseCase;
import br.com.pfm.ledger.application.port.in.LedgerOperationsUseCase.CardResult;
import br.com.pfm.ledger.application.port.in.LedgerOperationsUseCase.CategorizedEventCommand;
import br.com.pfm.ledger.application.port.in.LedgerOperationsUseCase.RecordTransactionCommand;
import br.com.pfm.ledger.application.port.in.LedgerOperationsUseCase.RegisterCardCommand;
import br.com.pfm.ledger.application.port.in.LedgerOperationsUseCase.TransactionResult;
import br.com.pfm.ledger.application.port.in.ProcessReceiptUseCase;
import br.com.pfm.ledger.application.port.in.ProcessReceiptUseCase.ProcessReceiptOutput;
import br.com.pfm.ledger.application.port.out.LedgerEntryRepositoryPort;
import br.com.pfm.ledger.application.port.out.TransactionalOutboxPort;
import br.com.pfm.ledger.domain.AccountHolderType;
import br.com.pfm.ledger.domain.CreditCard;
import br.com.pfm.ledger.domain.InstallmentSchedule;
import br.com.pfm.ledger.domain.LedgerEntry;
import br.com.pfm.ledger.domain.Money;
import br.com.pfm.ledger.domain.ReceiptReconciliationEngine;
import br.com.pfm.ledger.infrastructure.AuthenticatedActorContext;
import br.com.pfm.ledger.infrastructure.TenantContextHolder;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class LedgerOperationsAndAdaptersUnitTest {

    @Test
    void ledgerOperationsServiceCoversCardsTransactionsBillPaymentRefundIncomeAndEvents() {
        LedgerEntryRepositoryPort repo = mock(LedgerEntryRepositoryPort.class);
        CommitCategorizedTransactionUseCase commitUseCase = mock(CommitCategorizedTransactionUseCase.class);
        TransactionalOutboxPort outbox = mock(TransactionalOutboxPort.class);
        LedgerOperationsService svc = new LedgerOperationsService(repo, commitUseCase, outbox);

        UUID tenantId = UUID.randomUUID();
        UUID accountId = UUID.randomUUID();
        UUID cardId = UUID.randomUUID();
        when(repo.ensureTenantAndDefaultAccount(tenantId)).thenReturn(accountId);

        svc.ensureTenant(tenantId);

        // Register card validation + create + idempotent existing
        assertThatThrownBy(() -> svc.registerCard(tenantId, new RegisterCardCommand("ITAU", "12", BigDecimal.TEN, 10, 20)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> svc.registerCard(tenantId, new RegisterCardCommand("ITAU", "1234", BigDecimal.ZERO, 10, 20)))
                .isInstanceOf(IllegalArgumentException.class);

        when(repo.findCreditCardByLastFour("1234")).thenReturn(Optional.empty());
        CardResult created = svc.registerCard(tenantId, new RegisterCardCommand("itau", "1234", new BigDecimal("5000.00"), null, null));
        assertThat(created.created()).isTrue();
        CreditCard card = created.card();

        when(repo.findCreditCardByLastFour("1234")).thenReturn(Optional.of(card));
        assertThat(svc.registerCard(tenantId, new RegisterCardCommand("itau", "1234", new BigDecimal("5000.00"), 5, 15)).created()).isFalse();
        when(repo.findAllCreditCards()).thenReturn(List.of(card));
        assertThat(svc.listCards(tenantId)).hasSize(1);

        // Record transaction validations
        assertThatThrownBy(() -> svc.recordTransaction(tenantId, new RecordTransactionCommand(
                null, "desc", BigDecimal.ZERO, "BRL", "MORADIA", "CARD", null, 1, 1, "k1")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> svc.recordTransaction(tenantId, new RecordTransactionCommand(
                null, " ", BigDecimal.TEN, "BRL", "MORADIA", "CARD", null, 1, 1, "k1")))
                .isInstanceOf(IllegalArgumentException.class);

        // Normal purchase + installment schedule
        LedgerEntry entry = new LedgerEntry(
                UUID.randomUUID(), tenantId, accountId, card.id(), "MORADIA", "ALUGUEL_CONDOMINIO",
                LedgerEntry.EntryDirection.DEBIT, LedgerEntry.EntryType.STANDARD_EXPENSE,
                Money.brl("300.00"), LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 1),
                "Compra", "tx-k1", null, LedgerEntry.ReconciliationStatus.PENDING, Instant.now());
        InstallmentSchedule sched = new InstallmentSchedule(
                UUID.randomUUID(), tenantId, card.id(), entry.id(), 1, 3, "2026-05",
                LocalDate.of(2026, 5, 17), Money.brl("100.00"), InstallmentSchedule.InstallmentStatus.SCHEDULED);
        when(repo.findCreditCardById(card.id())).thenReturn(Optional.of(card));
        when(repo.findByIdempotencyKey("tx-k1")).thenReturn(Optional.empty());
        when(repo.findLevel1ByLevel2("ALUGUEL_CONDOMINIO")).thenReturn(Optional.of("MORADIA"));
        when(commitUseCase.commitCategorizedTransaction(any()))
                .thenReturn(new CommitTransactionResult(entry, List.of(sched), false, Money.brl("300.00")));

        TransactionResult txRes = svc.recordTransaction(tenantId, new RecordTransactionCommand(
                card.id(), "Compra", new BigDecimal("300.00"), "BRL", "ALUGUEL_CONDOMINIO", "CARD",
                LocalDate.of(2026, 5, 1), 3, 1, "tx-k1"));
        assertThat(txRes.idempotentReplay()).isFalse();
        assertThat(txRes.currentCompetenceSpend().amount()).isEqualByComparingTo("100.0000");

        // Idempotent replay
        when(repo.findByIdempotencyKey("tx-k1")).thenReturn(Optional.of(entry));
        when(repo.findInstallmentSchedulesByParent(entry.id())).thenReturn(List.of(sched));
        assertThat(svc.recordTransaction(tenantId, new RecordTransactionCommand(
                card.id(), "Compra", new BigDecimal("300.00"), "BRL", "ALUGUEL_CONDOMINIO", "CARD",
                LocalDate.of(2026, 5, 1), 3, 1, "tx-k1")).idempotentReplay()).isTrue();

        // Bill payment (neutral cash settlement)
        when(repo.findByIdempotencyKey("bill-k2")).thenReturn(Optional.empty());
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        TransactionResult billRes = svc.recordTransaction(tenantId, new RecordTransactionCommand(
                card.id(), "Fatura Maio", new BigDecimal("500.00"), "BRL", null, "BILL_PAYMENT",
                LocalDate.of(2026, 5, 10), 1, 1, "bill-k2"));
        assertThat(billRes.entry().entryType()).isEqualTo(LedgerEntry.EntryType.INVOICE_CASH_SETTLEMENT);

        // Refund (not found, invalid type, valid)
        UUID missingId = UUID.randomUUID();
        when(repo.findById(missingId)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> svc.refundTransaction(tenantId, missingId, "ref-1"))
                .isInstanceOf(NoSuchElementException.class);

        when(repo.findById(billRes.entry().id())).thenReturn(Optional.of(billRes.entry()));
        assertThatThrownBy(() -> svc.refundTransaction(tenantId, billRes.entry().id(), "ref-2"))
                .isInstanceOf(IllegalArgumentException.class);

        LedgerEntry refundEntry = new LedgerEntry(
                UUID.randomUUID(), tenantId, accountId, card.id(), "MORADIA", "ALUGUEL_CONDOMINIO",
                LedgerEntry.EntryDirection.CREDIT, LedgerEntry.EntryType.REFUND_CREDIT,
                Money.brl("300.00"), LocalDate.of(2026, 5, 2), LocalDate.of(2026, 5, 2),
                "ESTORNO: Compra", "ref-3", entry.id(), LedgerEntry.ReconciliationStatus.PENDING, Instant.now());
        when(repo.findById(entry.id())).thenReturn(Optional.of(entry));
        when(commitUseCase.commitCategorizedTransaction(any()))
                .thenReturn(new CommitTransactionResult(refundEntry, List.of(), false, Money.brl("300.00")));
        TransactionResult refRes = svc.refundTransaction(tenantId, entry.id(), "ref-3");
        assertThat(refRes.entry().entryType()).isEqualTo(LedgerEntry.EntryType.REFUND_CREDIT);

        // List transactions + monthly net income + commitCategorizedEvent
        when(repo.findAll()).thenReturn(List.of(entry));
        assertThat(svc.listTransactions(tenantId)).hasSize(1);
        assertThatThrownBy(() -> svc.setMonthlyNetIncome(tenantId, new BigDecimal("-1")))
                .isInstanceOf(IllegalArgumentException.class);
        svc.setMonthlyNetIncome(tenantId, new BigDecimal("15000.00"));
        verify(repo).updateTenantMonthlyNetIncome(tenantId, Money.brl("15000.00"));

        when(repo.findFirstLevel2ByLevel1("MORADIA")).thenReturn(Optional.of("ALUGUEL_CONDOMINIO"));
        TransactionResult evtRes = svc.commitCategorizedEvent(tenantId, new CategorizedEventCommand(
                "evt-1", "1234", "Supermercado", new BigDecimal("85.50"),
                LocalDate.of(2026, 5, 5), "MORADIA", null, 1, 1));
        assertThat(evtRes.entry()).isNotNull();
    }

    @Test
    void ledgerOperationsRestControllerCoversAllEndpointsUnderVerifiedActor() throws Exception {
        LedgerOperationsUseCase ops = mock(LedgerOperationsUseCase.class);
        ProcessReceiptUseCase receiptUseCase = mock(ProcessReceiptUseCase.class);
        LedgerOperationsRestController ctrl = new LedgerOperationsRestController(ops, receiptUseCase);

        UUID tenantId = UUID.randomUUID();
        UUID accountId = UUID.randomUUID();
        UUID cardId = UUID.randomUUID();
        CreditCard card = new CreditCard(cardId, tenantId, accountId, "ITAU 4321", "4321",
                Money.brl("8000.00"), Money.brl("7000.00"), 10, 20);
        LedgerEntry entry = new LedgerEntry(
                UUID.randomUUID(), tenantId, accountId, cardId, "MORADIA", "ALUGUEL_CONDOMINIO",
                LedgerEntry.EntryDirection.DEBIT, LedgerEntry.EntryType.STANDARD_EXPENSE,
                Money.brl("200.00"), LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 1),
                "Mercado", "k-rest-1", null, LedgerEntry.ReconciliationStatus.PENDING, Instant.now());
        InstallmentSchedule sched = new InstallmentSchedule(
                UUID.randomUUID(), tenantId, cardId, entry.id(), 1, 2, "2026-05",
                LocalDate.of(2026, 5, 20), Money.brl("100.00"), InstallmentSchedule.InstallmentStatus.SCHEDULED);
        TransactionResult txRes = new TransactionResult(entry, List.of(sched), Money.brl("100.00"), Money.brl("6800.00"), false);

        when(ops.registerCard(any(), any())).thenReturn(new CardResult(true, card));
        when(ops.listCards(tenantId)).thenReturn(List.of(card));
        when(ops.recordTransaction(any(), any())).thenReturn(txRes);
        when(ops.refundTransaction(any(), any(), any())).thenReturn(txRes);
        when(ops.listTransactions(tenantId)).thenReturn(List.of(entry));
        ReceiptReconciliationEngine.PriceInflationAlert alert = new ReceiptReconciliationEngine.PriceInflationAlert(
                "7891000100103", "Cafe", Money.brl("20.00"), Money.brl("25.00"),
                new BigDecimal("25.0000"), LocalDate.of(2026, 4, 1), "Mercado");
        when(receiptUseCase.processReceipt(any())).thenReturn(new ProcessReceiptOutput(
                UUID.randomUUID(), "MATCHED_STATEMENT_LINE", entry.id(), tenantId, "EXACT", true, List.of(alert)));

        // Unauthenticated call -> 401
        assertThatThrownBy(() -> ctrl.listCreditCards(tenantId))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("401");

        AuthenticatedActorContext actor = AuthenticatedActorContext.tenantOwner(tenantId, tenantId, AccountHolderType.PF, true);
        TenantContextHolder.callWithActor(actor, () -> {
            assertThat(ctrl.createCreditCard(tenantId, new CreateCardRequest("itau", "4321", "8000.00", 10, 20)).getStatusCode())
                    .isEqualTo(HttpStatus.CREATED);
            assertThat(ctrl.listCreditCards(tenantId).get("count")).isEqualTo(1);
            assertThat(ctrl.recordTransaction(tenantId, new RecordTransactionRequest(
                    cardId.toString(), "Mercado", "200.00", "BRL", "MORADIA", "CARD", "2026-05-01", 2, 1, "k-rest-1"))
                    .getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(ctrl.refundTransaction(tenantId, new RefundRequest(entry.id().toString(), "ref-rest-1"))
                    .getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(ctrl.listTransactions(tenantId).get("count")).isEqualTo(1);
            assertThat(ctrl.setMonthlyNetIncome(tenantId, new IncomeRequest("12000.00")).get("tenantId"))
                    .isEqualTo(tenantId.toString());
            var recBody = ctrl.ingestReceipt(tenantId, new IngestReceiptRequest(
                    "35260512345678000199650010000001231000000123", "12345678000199", "Mercado",
                    "2026-05-01T12:00:00Z", "25.00", "BRL", cardId.toString(), "rec-1",
                    List.of(new ReceiptItemRequest("7891000100103", "Cafe", "1", "UN", "25.00", "25.00"))));
            assertThat(recBody.get("hasInflationAlerts")).isEqualTo(true);

            // Invalid decimal / UUID / date
            assertThatThrownBy(() -> ctrl.setMonthlyNetIncome(tenantId, new IncomeRequest("bad")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ctrl.refundTransaction(tenantId, new RefundRequest("not-uuid", "r")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ctrl.recordTransaction(tenantId, new RecordTransactionRequest(
                    null, "x", "10.00", "BRL", "MORADIA", "CARD", "not-date", 1, 1, "k")))
                    .isInstanceOf(IllegalArgumentException.class);
            return null;
        });
    }

    @Test
    void redpandaConsumerLoopAndGrpcInterceptorErrorPathsAreCovered() {
        LedgerOperationsUseCase ops = mock(LedgerOperationsUseCase.class);
        UUID tenantId = UUID.randomUUID();
        LedgerEntry entry = new LedgerEntry(
                UUID.randomUUID(), tenantId, UUID.randomUUID(), null, "OUTROS", "NAO_CATEGORIZADO",
                LedgerEntry.EntryDirection.DEBIT, LedgerEntry.EntryType.STANDARD_EXPENSE,
                Money.brl("42.00"), LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 1),
                "Padaria", "evt-k1", null, LedgerEntry.ReconciliationStatus.PENDING, Instant.now());
        when(ops.commitCategorizedEvent(any(), any()))
                .thenReturn(new TransactionResult(entry, List.of(), Money.brl("42.00"), null, false));

        RedpandaCategorizedConsumerLoop loop = new RedpandaCategorizedConsumerLoop(
                ops, new ObjectMapper(), "localhost:19092", "", "", "SCRAM-SHA-256", "SASL_SSL", "grp-1", false);
        loop.start();
        loop.stop();

        String payload = "{\"tenant_id\":\"" + tenantId + "\",\"idempotency_key\":\"evt-k1\","
                + "\"raw_description\":\"Padaria\",\"amount\":\"42.00\",\"transaction_date\":\"2026-05-01\"}";
        ConsumerRecord<String, String> rec = new ConsumerRecord<>("tx.categorized", 0, 0L, tenantId.toString(), payload);
        rec.headers().add("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01".getBytes(StandardCharsets.UTF_8));
        loop.processRecord(rec);
        verify(ops).commitCategorizedEvent(any(), any());

        // Malformed payload is caught & sanitized without crashing loop
        loop.processRecord(new ConsumerRecord<>("tx.categorized", 0, 1L, "bad", "{invalid-json"));

        // gRPC ServerInterceptor closes call with UNAUTHENTICATED when headers missing
        AuthenticatedActorGrpcInterceptor interceptor = new AuthenticatedActorGrpcInterceptor();
        @SuppressWarnings("unchecked")
        ServerCall<Object, Object> call = mock(ServerCall.class);
        @SuppressWarnings("unchecked")
        ServerCallHandler<Object, Object> next = mock(ServerCallHandler.class);
        interceptor.interceptCall(call, new Metadata(), next);
        verify(call).close(any(Status.class), any(Metadata.class));

        // HTTP verifyHttpRequestActor rejects missing token & non-admin on admin endpoint
        assertThatThrownBy(() -> AuthenticatedActorGrpcInterceptor.verifyHttpRequestActor(new MockHttpServletRequest(), true))
                .isInstanceOf(ResponseStatusException.class);
        AuthenticatedActorContext owner = AuthenticatedActorContext.tenantOwner(tenantId, tenantId, AccountHolderType.PF, true);
        TenantContextHolder.runWithActor(owner, () -> {
            assertThat(AuthenticatedActorGrpcInterceptor.verifyHttpRequestActor(new MockHttpServletRequest(), false)).isEqualTo(owner);
            assertThatThrownBy(() -> AuthenticatedActorGrpcInterceptor.verifyHttpRequestActor(new MockHttpServletRequest(), true))
                    .isInstanceOf(ResponseStatusException.class)
                    .hasMessageContaining("403");
        });

        // TraceContextServerInterceptor full listener lifecycle
        TraceContextServerInterceptor traceInterceptor = new TraceContextServerInterceptor();
        @SuppressWarnings("unchecked")
        ServerCall.Listener<Object> delegateListener = mock(ServerCall.Listener.class);
        when(next.startCall(any(), any())).thenReturn(delegateListener);
        Metadata traceMeta = new Metadata();
        traceMeta.put(Metadata.Key.of("traceparent", Metadata.ASCII_STRING_MARSHALLER),
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        ServerCall.Listener<Object> wrapped = traceInterceptor.interceptCall(call, traceMeta, next);
        wrapped.onMessage("msg");
        wrapped.onHalfClose();
        wrapped.onCancel();
        wrapped.onComplete();
        wrapped.onReady();
        verify(delegateListener).onComplete();

        // LedgerRestExceptionHandler & TenantAdminGrpcServerAdapter.createTenant
        LedgerRestExceptionHandler exHandler = new LedgerRestExceptionHandler();
        assertThat(exHandler.badRequest(new IllegalArgumentException("bad")).getStatusCode().value()).isEqualTo(400);
        assertThat(exHandler.notFound(new NoSuchElementException("missing")).getStatusCode().value()).isEqualTo(404);

        var adminUseCase = mock(br.com.pfm.ledger.application.port.in.TenantAdminUseCase.class);
        var summary = new br.com.pfm.ledger.application.port.in.TenantAdminUseCase.TenantSummaryDTO(
                tenantId, "Conta PJ", AccountHolderType.PJ, br.com.pfm.ledger.domain.SubscriptionPlan.BUSINESS_PJ,
                br.com.pfm.ledger.domain.SubscriptionStatus.ACTIVE, 20, 100, 0, Instant.now(), Instant.now());
        when(adminUseCase.createTenant(any(), any(), any(), any())).thenReturn(summary);
        TenantAdminGrpcServerAdapter adminAdapter = new TenantAdminGrpcServerAdapter(adminUseCase);
        AuthenticatedActorContext adminActor = AuthenticatedActorContext.platformAdmin(UUID.randomUUID());
        try {
            TenantContextHolder.callWithActor(adminActor, () -> {
                assertThat(adminAdapter.createTenant(new TenantAdminGrpcServerAdapter.CreateTenantCommand(
                        tenantId, "Conta PJ", "pj@pfm.local", "BUSINESS_PJ")).tenantId()).isEqualTo(tenantId);
                assertThat(adminAdapter.createTenant(new TenantAdminGrpcServerAdapter.CreateTenantCommand(
                        null, null, null, null)).tenantId()).isEqualTo(tenantId);
                return null;
            });
        } catch (Exception e) {
            throw new AssertionError(e);
        }

        // LedgerEntryRepositoryPort default methods
        LedgerEntryRepositoryPort minimalPort = new LedgerEntryRepositoryPort() {
            @Override public LedgerEntry save(LedgerEntry e) { return e; }
            @Override public Optional<LedgerEntry> findById(UUID id) { return Optional.empty(); }
            @Override public List<LedgerEntry> findAll() { return List.of(); }
            @Override public List<LedgerEntry> findByCompetenceDateBetween(LocalDate s, LocalDate e) { return List.of(); }
        };
        assertThat(minimalPort.findPageByKeyset(tenantId, null, null, 10)).isEmpty();
        assertThat(minimalPort.findConsolidatedBalance(tenantId).entryCount()).isZero();
        assertThat(minimalPort.findCreditCardByLastFour("1234")).isEmpty();
        assertThat(minimalPort.receiptExistsByAccessKey("key")).isFalse();
        assertThat(minimalPort.findInstallmentSchedulesByParent(tenantId)).isEmpty();
        assertThat(minimalPort.findLevel1ByLevel2("X")).isEmpty();
        assertThat(minimalPort.findFirstLevel2ByLevel1("X")).isEmpty();
        assertThatThrownBy(() -> minimalPort.ensureTenantAndDefaultAccount(tenantId))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> minimalPort.saveCreditCard(null))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> minimalPort.updateCreditCardAvailableLimit(tenantId, Money.zeroBrl()))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> minimalPort.updateTenantMonthlyNetIncome(tenantId, Money.zeroBrl()))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
