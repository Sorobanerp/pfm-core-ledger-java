package br.com.pfm.ledger.application.service;

import br.com.pfm.ledger.application.port.in.CommitCategorizedTransactionUseCase;
import br.com.pfm.ledger.application.port.in.CommitCategorizedTransactionUseCase.CategorizedTransactionCommand;
import br.com.pfm.ledger.application.port.in.CommitCategorizedTransactionUseCase.CommitTransactionResult;
import br.com.pfm.ledger.application.port.in.LedgerOperationsUseCase;
import br.com.pfm.ledger.application.port.out.LedgerEntryRepositoryPort;
import br.com.pfm.ledger.application.port.out.TransactionalOutboxPort;
import br.com.pfm.ledger.domain.CreditCard;
import br.com.pfm.ledger.domain.InstallmentSchedule;
import br.com.pfm.ledger.domain.LedgerEntry;
import br.com.pfm.ledger.domain.Money;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Application Service persisting BFF-driven operations into PostgreSQL (RLS) through the existing
 * double-entry domain: purchases / installments / refunds reuse {@link CommitCategorizedTransactionUseCase},
 * bill payments are recorded as neutral cash settlements (RN01 - never counted as expense).
 */
@Service
public class LedgerOperationsService implements LedgerOperationsUseCase {

    static final String FALLBACK_LEVEL1 = "OUTROS";
    static final String FALLBACK_LEVEL2 = "NAO_CATEGORIZADO";
    static final String BILL_LEVEL1 = "PATRIMONIO";
    static final String BILL_LEVEL2 = "PAGAMENTO_FATURA_CARTAO";
    private static final int DEFAULT_CLOSING_DAY = 10;
    private static final int DEFAULT_DUE_DAY = 17;

    private final LedgerEntryRepositoryPort repository;
    private final CommitCategorizedTransactionUseCase commitUseCase;
    private final TransactionalOutboxPort outboxPort;

    public LedgerOperationsService(
            LedgerEntryRepositoryPort repository,
            CommitCategorizedTransactionUseCase commitUseCase,
            TransactionalOutboxPort outboxPort
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.commitUseCase = Objects.requireNonNull(commitUseCase, "commitUseCase must not be null");
        this.outboxPort = Objects.requireNonNull(outboxPort, "outboxPort must not be null");
    }

    @Override
    @Transactional
    public void ensureTenant(UUID tenantId) {
        repository.ensureTenantAndDefaultAccount(tenantId);
    }

    @Override
    @Transactional
    public CardResult registerCard(UUID tenantId, RegisterCardCommand command) {
        UUID accountId = repository.ensureTenantAndDefaultAccount(tenantId);
        String last4 = command.last4() == null ? "" : command.last4().trim();
        if (!last4.matches("\\d{4}")) {
            throw new IllegalArgumentException("last4 must contain exactly 4 digits");
        }
        if (command.creditLimit() == null || command.creditLimit().signum() <= 0) {
            throw new IllegalArgumentException("creditLimit must be a strictly positive decimal");
        }
        Optional<CreditCard> existing = repository.findCreditCardByLastFour(last4);
        if (existing.isPresent()) {
            return new CardResult(false, existing.get());
        }
        int closing = command.closingDay() != null ? command.closingDay() : DEFAULT_CLOSING_DAY;
        int due = command.dueDay() != null ? command.dueDay() : DEFAULT_DUE_DAY;
        String issuer = command.issuer() == null || command.issuer().isBlank() ? "CARD" : command.issuer().trim().toUpperCase();
        Money limit = Money.of(command.creditLimit(), Money.DEFAULT_CURRENCY);
        CreditCard card = new CreditCard(
                UUID.randomUUID(), tenantId, accountId, issuer + " " + last4, last4, limit, limit, closing, due);
        repository.saveCreditCard(card);
        return new CardResult(true, card);
    }

    @Override
    @Transactional(readOnly = true)
    public List<CreditCard> listCards(UUID tenantId) {
        return repository.findAllCreditCards();
    }

    @Override
    @Transactional
    public TransactionResult recordTransaction(UUID tenantId, RecordTransactionCommand command) {
        UUID accountId = repository.ensureTenantAndDefaultAccount(tenantId);
        if (command.amount() == null || command.amount().signum() <= 0) {
            throw new IllegalArgumentException("amount must be a strictly positive decimal string (RN06)");
        }
        if (command.description() == null || command.description().isBlank()) {
            throw new IllegalArgumentException("description or merchant_name is required");
        }
        String currency = command.currency() == null || command.currency().isBlank()
                ? Money.DEFAULT_CURRENCY : command.currency();
        String key = normalizeKey(command.idempotencyKey(), "tx");
        LocalDate competence = command.competenceDate() != null ? command.competenceDate() : LocalDate.now();
        CreditCard card = command.cardId() == null ? null
                : repository.findCreditCardById(command.cardId())
                        .orElseThrow(() -> new NoSuchElementException("credit card not found in current tenant RLS scope"));

        Optional<LedgerEntry> replay = repository.findByIdempotencyKey(key);
        if (replay.isPresent()) {
            return replayResult(replay.get(), card);
        }

        String method = command.paymentMethod() == null ? "" : command.paymentMethod().trim().toUpperCase();
        if ("BILL_PAYMENT".equals(method)) {
            return recordBillPayment(tenantId, accountId, card, command, currency, key, competence);
        }

        String[] category = resolveCategory(command.categoryCode(), null);
        int total = command.installmentTotal() != null && command.installmentTotal() > 0 ? command.installmentTotal() : 1;
        int current = command.installmentCurrent() != null && command.installmentCurrent() > 0 ? command.installmentCurrent() : 1;
        CommitTransactionResult result = commitUseCase.commitCategorizedTransaction(new CategorizedTransactionCommand(
                tenantId,
                accountId,
                card != null ? card.id() : null,
                key,
                category[0],
                category[1],
                command.amount(),
                currency,
                competence,
                truncate(command.description()),
                current,
                total,
                card != null ? card.dueDay() : DEFAULT_DUE_DAY,
                null
        ));
        Money available = null;
        if (card != null && !result.idempotentReplay()) {
            available = adjustAvailableLimit(card, result.primaryEntry().amount().amount().negate());
        } else if (card != null) {
            available = card.availableLimit();
        }
        Money spend = currentCompetenceSpend(result.primaryEntry(), result.generatedSchedules());
        return new TransactionResult(
                result.primaryEntry(), result.generatedSchedules(), spend, available, result.idempotentReplay());
    }

    @Override
    @Transactional
    public TransactionResult refundTransaction(UUID tenantId, UUID transactionId, String idempotencyKey) {
        UUID accountId = repository.ensureTenantAndDefaultAccount(tenantId);
        LedgerEntry original = repository.findById(transactionId)
                .orElseThrow(() -> new NoSuchElementException("original transaction not found in current tenant RLS scope"));
        if (original.entryType() == LedgerEntry.EntryType.REFUND_CREDIT
                || original.entryType() == LedgerEntry.EntryType.INVOICE_CASH_SETTLEMENT) {
            throw new IllegalArgumentException("only purchase entries can be refunded");
        }
        String key = idempotencyKey == null || idempotencyKey.isBlank()
                ? ("refund-" + transactionId) : normalizeKey(idempotencyKey, "refund");
        CommitTransactionResult result = commitUseCase.commitCategorizedTransaction(new CategorizedTransactionCommand(
                tenantId,
                original.accountId() != null ? original.accountId() : accountId,
                original.creditCardId(),
                key,
                original.categoryCode(),
                original.subcategoryCode(),
                original.amount().amount().negate(),
                original.amount().currency(),
                LocalDate.now(),
                truncate("ESTORNO: " + original.description()),
                1,
                1,
                DEFAULT_DUE_DAY,
                original.id()
        ));
        Money available = null;
        if (original.creditCardId() != null) {
            Optional<CreditCard> card = repository.findCreditCardById(original.creditCardId());
            if (card.isPresent()) {
                available = result.idempotentReplay()
                        ? card.get().availableLimit()
                        : adjustAvailableLimit(card.get(), original.amount().amount());
            }
        }
        return new TransactionResult(
                result.primaryEntry(), List.of(), Money.zero(original.amount().currency()), available,
                result.idempotentReplay());
    }

    @Override
    @Transactional(readOnly = true)
    public List<LedgerEntry> listTransactions(UUID tenantId) {
        return repository.findAll();
    }

    @Override
    @Transactional
    public void setMonthlyNetIncome(UUID tenantId, BigDecimal monthlyNetIncome) {
        if (monthlyNetIncome == null || monthlyNetIncome.signum() < 0) {
            throw new IllegalArgumentException("monthlyNetIncome must be a non-negative decimal");
        }
        repository.ensureTenantAndDefaultAccount(tenantId);
        repository.updateTenantMonthlyNetIncome(tenantId, Money.of(monthlyNetIncome, Money.DEFAULT_CURRENCY));
    }

    @Override
    @Transactional
    public TransactionResult commitCategorizedEvent(UUID tenantId, CategorizedEventCommand command) {
        UUID accountId = repository.ensureTenantAndDefaultAccount(tenantId);
        Optional<CreditCard> card = command.cardLastFour() == null
                ? Optional.empty() : repository.findCreditCardByLastFour(command.cardLastFour());
        String[] category = resolveCategory(command.categoryCode(), command.subcategoryCode());
        CommitTransactionResult result = commitUseCase.commitCategorizedTransaction(new CategorizedTransactionCommand(
                tenantId,
                accountId,
                card.map(CreditCard::id).orElse(null),
                normalizeKey(command.idempotencyKey(), "evt"),
                category[0],
                category[1],
                command.amount(),
                Money.DEFAULT_CURRENCY,
                command.competenceDate() != null ? command.competenceDate() : LocalDate.now(),
                truncate(command.description()),
                Math.max(1, command.installmentCurrent()),
                Math.max(1, command.installmentTotal()),
                card.map(CreditCard::dueDay).orElse(DEFAULT_DUE_DAY),
                null
        ));
        return new TransactionResult(
                result.primaryEntry(), result.generatedSchedules(),
                currentCompetenceSpend(result.primaryEntry(), result.generatedSchedules()),
                card.map(CreditCard::availableLimit).orElse(null), result.idempotentReplay());
    }

    private TransactionResult recordBillPayment(
            UUID tenantId, UUID accountId, CreditCard card, RecordTransactionCommand command,
            String currency, String key, LocalDate competence) {
        Money amount = Money.of(command.amount(), currency);
        LedgerEntry entry = new LedgerEntry(
                UUID.randomUUID(), tenantId, accountId, card != null ? card.id() : null,
                BILL_LEVEL1, BILL_LEVEL2,
                LedgerEntry.EntryDirection.DEBIT, LedgerEntry.EntryType.INVOICE_CASH_SETTLEMENT,
                amount, competence, competence, truncate(command.description()), key, null,
                LedgerEntry.ReconciliationStatus.PENDING, Instant.now());
        repository.save(entry);
        outboxPort.appendOutboxEvent(
                tenantId, "LEDGER_ENTRY", entry.id(), "LedgerEntryCommittedEvent", amount, key,
                "{\"tenant_id\":\"%s\",\"idempotency_key\":\"%s\",\"journal_entry_id\":\"%s\",\"entry_type\":\"INVOICE_CASH_SETTLEMENT\",\"total_amount\":\"%s\"}"
                        .formatted(tenantId, key, entry.id(), amount.toCanonicalString()));
        Money available = card != null ? adjustAvailableLimit(card, amount.amount()) : null;
        return new TransactionResult(entry, List.of(), Money.zero(currency), available, false);
    }

    private TransactionResult replayResult(LedgerEntry entry, CreditCard card) {
        List<InstallmentSchedule> schedules = repository.findInstallmentSchedulesByParent(entry.id());
        Money available = card != null ? card.availableLimit() : null;
        return new TransactionResult(entry, schedules, currentCompetenceSpend(entry, schedules), available, true);
    }

    private Money adjustAvailableLimit(CreditCard card, BigDecimal delta) {
        BigDecimal updated = card.availableLimit().amount().add(delta);
        if (updated.signum() < 0) {
            updated = BigDecimal.ZERO;
        }
        if (updated.compareTo(card.creditLimit().amount()) > 0) {
            updated = card.creditLimit().amount();
        }
        Money newLimit = Money.of(updated, card.creditLimit().currency());
        repository.updateCreditCardAvailableLimit(card.id(), newLimit);
        return newLimit;
    }

    private static Money currentCompetenceSpend(LedgerEntry entry, List<InstallmentSchedule> schedules) {
        if (entry.entryType() == LedgerEntry.EntryType.INVOICE_CASH_SETTLEMENT) {
            return Money.zero(entry.amount().currency());
        }
        if (entry.entryType() == LedgerEntry.EntryType.REFUND_CREDIT) {
            return entry.amount().multiply(-1);
        }
        if (schedules != null && !schedules.isEmpty()) {
            return schedules.getFirst().amount();
        }
        return entry.amount();
    }

    /** Accepts {@code LEVEL1 :: LEVEL2}, a bare level-2 code or a bare level-1 code; falls back to OUTROS/NAO_CATEGORIZADO. */
    String[] resolveCategory(String code, String subcode) {
        for (String candidate : new String[] {subcode, code}) {
            if (candidate == null || candidate.isBlank()) {
                continue;
            }
            String[] parts = candidate.split("::");
            String level2 = parts[parts.length - 1].trim();
            Optional<String> level1 = repository.findLevel1ByLevel2(level2);
            if (level1.isPresent()) {
                return new String[] {level1.get(), level2};
            }
            String maybeLevel1 = parts[0].trim();
            Optional<String> firstLevel2 = repository.findFirstLevel2ByLevel1(maybeLevel1);
            if (firstLevel2.isPresent()) {
                return new String[] {maybeLevel1, firstLevel2.get()};
            }
        }
        return new String[] {FALLBACK_LEVEL1, FALLBACK_LEVEL2};
    }

    private static String normalizeKey(String raw, String prefix) {
        String key = raw == null || raw.isBlank() ? prefix + "-" + UUID.randomUUID() : raw.trim();
        if (key.length() > 64) {
            throw new IllegalArgumentException("idempotency key must have at most 64 characters");
        }
        return key;
    }

    private static String truncate(String text) {
        String t = text == null ? "" : text.trim();
        return t.length() > 500 ? t.substring(0, 500) : t;
    }
}
