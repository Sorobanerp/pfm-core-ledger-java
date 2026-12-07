package br.com.pfm.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import br.com.pfm.ledger.application.port.out.LedgerEntryRepositoryPort.ConsolidatedBalanceProjection;
import br.com.pfm.ledger.domain.LedgerDomainOutcomes.AuthorizationDecision;
import br.com.pfm.ledger.domain.LedgerDomainOutcomes.IdempotencyDecision;
import br.com.pfm.ledger.domain.LedgerDomainOutcomes.PostingOutcome;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class LedgerDomainOutcomesAndMoneyTest {

    @Test
    @DisplayName("Money.divide uses MathContext.DECIMAL128 and HALF_EVEN Banker's Rounding")
    void moneyDivideBankersRounding() {
        Money halfEvenDown = Money.brl("0.0005").divide(new BigDecimal("2"));
        assertThat(halfEvenDown.toCanonicalString()).isEqualTo("0.0002");

        Money halfEvenUp = Money.brl("0.0007").divide(new BigDecimal("2"));
        assertThat(halfEvenUp.toCanonicalString()).isEqualTo("0.0004");

        Money exact = Money.brl("100.0000").divide(new BigDecimal("4"));
        assertThat(exact.toCanonicalString()).isEqualTo("25.0000");

        assertThatThrownBy(() -> Money.brl("10.00").divide(BigDecimal.ZERO))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    @DisplayName("Money.assertDoubleEntryBalanced enforces SUM(debits) == SUM(credits)")
    void doubleEntryInvariantBalancedAndUnbalanced() {
        Money.assertDoubleEntryBalanced(
                List.of(Money.brl("60.00"), Money.brl("40.00")),
                List.of(Money.brl("100.00"))
        );

        assertThatThrownBy(() -> Money.assertDoubleEntryBalanced(
                List.of(Money.brl("60.00")),
                List.of(Money.brl("59.99"))
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Double-entry invariant violated");

        assertThatThrownBy(() -> Money.assertDoubleEntryBalanced(List.of(), List.of(Money.brl("10.00"))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Java 25 sealed interfaces & exhaustive switch pattern matching cover all variants")
    void sealedInterfacesExhaustivePatternMatching() {
        UUID entryId = UUID.randomUUID();
        UUID tenantId = UUID.randomUUID();

        assertThat(LedgerDomainOutcomes.describePosting(new PostingOutcome.Posted(entryId, Money.brl("123.45"))))
                .isEqualTo("POSTED:" + entryId + ":123.4500");
        assertThat(LedgerDomainOutcomes.describePosting(new PostingOutcome.IdempotentReplay(entryId, "idem-1")))
                .isEqualTo("REPLAY:" + entryId + ":idem-1");
        assertThat(LedgerDomainOutcomes.describePosting(new PostingOutcome.Rejected("LIMIT", "over limit")))
                .isEqualTo("REJECTED:LIMIT:over limit");

        LedgerEntry sample = new LedgerEntry(
                entryId, tenantId, UUID.randomUUID(), null, "FOOD", "GROCERY",
                LedgerEntry.EntryDirection.DEBIT, LedgerEntry.EntryType.STANDARD_EXPENSE,
                Money.brl("50.00"), LocalDate.now(), LocalDate.now(),
                "Market", "idem-1", null, LedgerEntry.ReconciliationStatus.CONCILED, Instant.now()
        );

        assertThat(LedgerDomainOutcomes.shouldPersist(new IdempotencyDecision.NewEntry("idem-2"))).isTrue();
        assertThat(LedgerDomainOutcomes.shouldPersist(new IdempotencyDecision.ReplayExisting(sample))).isFalse();
        assertThatThrownBy(() -> LedgerDomainOutcomes.shouldPersist(
                new IdempotencyDecision.PayloadConflict("idem-1", "amount differs")
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Idempotency conflict");

        assertThat(LedgerDomainOutcomes.isPermitted(new AuthorizationDecision.Allowed(tenantId, "OWNER"))).isTrue();
        assertThat(LedgerDomainOutcomes.isPermitted(new AuthorizationDecision.Denied("CROSS_TENANT", "denied"))).isFalse();
    }

    @Test
    @DisplayName("ConsolidatedBalanceProjection computes netBalance accurately")
    void consolidatedBalanceProjectionNetBalance() {
        ConsolidatedBalanceProjection projection = new ConsolidatedBalanceProjection(
                new BigDecimal("1500.5000"),
                new BigDecimal("499.2500"),
                12L
        );
        assertThat(projection.netBalance()).isEqualByComparingTo("1001.2500");
        assertThat(ConsolidatedBalanceProjection.ZERO.netBalance()).isEqualByComparingTo("0.0000");
    }
}
