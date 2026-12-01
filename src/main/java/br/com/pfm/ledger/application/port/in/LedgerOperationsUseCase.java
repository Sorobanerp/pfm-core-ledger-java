package br.com.pfm.ledger.application.port.in;

import br.com.pfm.ledger.domain.CreditCard;
import br.com.pfm.ledger.domain.InstallmentSchedule;
import br.com.pfm.ledger.domain.LedgerEntry;
import br.com.pfm.ledger.domain.Money;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Inbound Use Case Port exposing the persistent ledger operations consumed by the Ingestion BFF
 * (cards, transactions, refunds, tenant income) and by the {@code tx.categorized} Kafka consumer.
 * Every operation runs under the PostgreSQL RLS tenant bound by {@code TenantContextHolder}.
 */
public interface LedgerOperationsUseCase {

    record RegisterCardCommand(String issuer, String last4, BigDecimal creditLimit, Integer closingDay, Integer dueDay) {
    }

    record CardResult(boolean created, CreditCard card) {
    }

    record RecordTransactionCommand(
            UUID cardId,
            String description,
            BigDecimal amount,
            String currency,
            String categoryCode,
            String paymentMethod,
            LocalDate competenceDate,
            Integer installmentTotal,
            Integer installmentCurrent,
            String idempotencyKey
    ) {
    }

    record TransactionResult(
            LedgerEntry entry,
            List<InstallmentSchedule> schedules,
            Money currentCompetenceSpend,
            Money cardAvailableLimit,
            boolean idempotentReplay
    ) {
    }

    record CategorizedEventCommand(
            String idempotencyKey,
            String cardLastFour,
            String description,
            BigDecimal amount,
            LocalDate competenceDate,
            String categoryCode,
            String subcategoryCode,
            int installmentCurrent,
            int installmentTotal
    ) {
    }

    void ensureTenant(UUID tenantId);

    CardResult registerCard(UUID tenantId, RegisterCardCommand command);

    List<CreditCard> listCards(UUID tenantId);

    TransactionResult recordTransaction(UUID tenantId, RecordTransactionCommand command);

    TransactionResult refundTransaction(UUID tenantId, UUID transactionId, String idempotencyKey);

    List<LedgerEntry> listTransactions(UUID tenantId);

    void setMonthlyNetIncome(UUID tenantId, BigDecimal monthlyNetIncome);

    TransactionResult commitCategorizedEvent(UUID tenantId, CategorizedEventCommand command);
}
