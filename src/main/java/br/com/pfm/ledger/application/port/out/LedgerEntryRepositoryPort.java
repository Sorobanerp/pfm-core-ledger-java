package br.com.pfm.ledger.application.port.out;

import br.com.pfm.ledger.domain.CreditCard;
import br.com.pfm.ledger.domain.InstallmentSchedule;
import br.com.pfm.ledger.domain.LedgerEntry;
import br.com.pfm.ledger.domain.Money;
import br.com.pfm.ledger.domain.ReceiptReconciliationEngine;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Outbound Port for persisting and querying LedgerEntry, InstallmentSchedule, CreditCard,
 * and ReceiptItem domain aggregates under PostgreSQL RLS.
 */
public interface LedgerEntryRepositoryPort {

    LedgerEntry save(LedgerEntry entry);

    Optional<LedgerEntry> findById(UUID id);

    default Optional<LedgerEntry> findByIdempotencyKey(String idempotencyKey) {
        return Optional.empty();
    }

    default LedgerEntry updateReconciliationStatus(UUID entryId, LedgerEntry.ReconciliationStatus status) {
        throw new UnsupportedOperationException("updateReconciliationStatus not implemented");
    }

    default void saveInstallmentSchedules(List<InstallmentSchedule> schedules) {
    }

    default List<InstallmentSchedule> findInstallmentSchedulesByMonth(String competenceMonth) {
        return List.of();
    }

    default List<InstallmentSchedule> findAllInstallmentSchedules() {
        return List.of();
    }

    default void saveReceiptItems(List<ReceiptReconciliationEngine.ReceiptItem> items) {
    }

    default Map<String, ReceiptReconciliationEngine.HistoricalEanPrice> findLatestPricesByEan(List<String> eans) {
        return Map.of();
    }

    default List<CreditCard> findAllCreditCards() {
        return List.of();
    }

    default Optional<CreditCard> findCreditCardById(UUID cardId) {
        return Optional.empty();
    }

    default Money findTenantMonthlyNetIncome(UUID tenantId) {
        return Money.zeroBrl();
    }

    /** Idempotently creates the tenant row (FK anchor) and a default checking account; returns the account id. */
    default UUID ensureTenantAndDefaultAccount(UUID tenantId) {
        throw new UnsupportedOperationException("ensureTenantAndDefaultAccount not implemented");
    }

    default CreditCard saveCreditCard(CreditCard card) {
        throw new UnsupportedOperationException("saveCreditCard not implemented");
    }

    default Optional<CreditCard> findCreditCardByLastFour(String lastFour) {
        return Optional.empty();
    }

    default void updateCreditCardAvailableLimit(UUID cardId, Money newAvailableLimit) {
        throw new UnsupportedOperationException("updateCreditCardAvailableLimit not implemented");
    }

    default void updateTenantMonthlyNetIncome(UUID tenantId, Money monthlyNetIncome) {
        throw new UnsupportedOperationException("updateTenantMonthlyNetIncome not implemented");
    }

    default boolean receiptExistsByAccessKey(String accessKey) {
        return false;
    }

    default List<InstallmentSchedule> findInstallmentSchedulesByParent(UUID parentLedgerEntryId) {
        return List.of();
    }

    /** Reference taxonomy lookup (global table): level-1 code owning the given level-2 code. */
    default Optional<String> findLevel1ByLevel2(String level2Code) {
        return Optional.empty();
    }

    /** Reference taxonomy lookup (global table): first level-2 code under the given level-1 code. */
    default Optional<String> findFirstLevel2ByLevel1(String level1Code) {
        return Optional.empty();
    }

    List<LedgerEntry> findAll();

    List<LedgerEntry> findByCompetenceDateBetween(LocalDate startInclusive, LocalDate endInclusive);

    /**
     * CQRS Read Path: Keyset / Seek pagination over {@code ledger_entries} ordered by
     * {@code (created_at DESC, id DESC)} without {@code OFFSET} degradation.
     */
    default List<LedgerEntry> findPageByKeyset(UUID tenantId, Instant cursorCreatedAt, UUID cursorId, int limit) {
        return List.of();
    }

    /**
     * CQRS Read Path: Single-query consolidated balance projection backed by covering index.
     */
    default ConsolidatedBalanceProjection findConsolidatedBalance(UUID tenantId) {
        return ConsolidatedBalanceProjection.ZERO;
    }

    /**
     * Lightweight immutable DTO projection for consolidated tenant balance reads.
     */
    record ConsolidatedBalanceProjection(BigDecimal totalCredits, BigDecimal totalDebits, long entryCount) {
        public static final ConsolidatedBalanceProjection ZERO =
                new ConsolidatedBalanceProjection(BigDecimal.ZERO.setScale(Money.SCALE), BigDecimal.ZERO.setScale(Money.SCALE), 0L);

        public BigDecimal netBalance() {
            return totalCredits.subtract(totalDebits);
        }
    }
}
