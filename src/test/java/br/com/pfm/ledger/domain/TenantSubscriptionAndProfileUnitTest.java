package br.com.pfm.ledger.domain;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Single-Owner PF/PJ Domain Models Comprehensive Unit Tests")
class TenantSubscriptionAndProfileUnitTest {

    @Test
    @DisplayName("TenantSubscription: Default trial creation and plan upgrade changes quotas")
    void testTenantSubscriptionPlanAndQuotas() {
        UUID tenantId = UUID.randomUUID();
        TenantSubscription sub = TenantSubscription.createDefaultTrial(tenantId);

        assertEquals(SubscriptionPlan.FREE, sub.getPlan());
        assertEquals(SubscriptionStatus.TRIAL, sub.getStatus());
        assertEquals(1, sub.getMaxCards());
        assertEquals(3, sub.getMonthlyPdfQuota());
        assertEquals(0, sub.getUsedPdfQuota());

        sub.consumePdfQuota();
        assertEquals(1, sub.getUsedPdfQuota());
        sub.consumePdfQuota();
        sub.consumePdfQuota();
        assertEquals(3, sub.getUsedPdfQuota());
        assertThrows(IllegalStateException.class, sub::consumePdfQuota);

        sub.changePlan(SubscriptionPlan.BUSINESS_PJ);
        assertEquals(SubscriptionPlan.BUSINESS_PJ, sub.getPlan());
        assertEquals(20, sub.getMaxCards());
        assertEquals(100, sub.getMonthlyPdfQuota());
        assertTrue(sub.canAddCard(10));

        sub.consumePdfQuota();
        assertEquals(4, sub.getUsedPdfQuota());

        sub.updateStatus(SubscriptionStatus.SUSPENDED);
        assertThrows(IllegalStateException.class, sub::consumePdfQuota);
    }

    @Test
    @DisplayName("CategoryBudgetRule: 80% threshold calculation and over budget checks")
    void testCategoryBudgetThresholdAlerts() {
        UUID tenantId = UUID.randomUUID();
        CategoryBudgetRule rule = new CategoryBudgetRule(
                UUID.randomUUID(),
                tenantId,
                "ALIMENTACAO",
                "Supermercado & Alimentação",
                Money.brl("1000.0000"),
                80,
                Instant.now(),
                Instant.now()
        );

        assertFalse(rule.isAlertTriggered(Money.brl("799.0000")));
        assertFalse(rule.isOverBudget(Money.brl("799.0000")));
        assertTrue(rule.isAlertTriggered(Money.brl("800.0000")));
        assertFalse(rule.isOverBudget(Money.brl("800.0000")));
        assertTrue(rule.isAlertTriggered(Money.brl("1000.0100")));
        assertTrue(rule.isOverBudget(Money.brl("1000.0100")));
    }

    @Test
    @DisplayName("AccountHolderProfile: Single-Owner PF/PJ profile creation and updates")
    void testAccountHolderProfile() {
        UUID tenantId = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        AccountHolderProfile profile = new AccountHolderProfile(
                UUID.randomUUID(),
                tenantId,
                ownerId,
                AccountHolderType.PF,
                "sha256-doc",
                "titular@pfm.com",
                "Nome Inicial",
                "ACTIVE",
                Instant.now(),
                Instant.now()
        );

        assertEquals("Nome Inicial", profile.displayName());
        assertEquals(AccountHolderType.PF, profile.holderType());

        AccountHolderProfile updated = profile.withUpdatedProfile("Empresa LTDA", AccountHolderType.PJ);
        assertEquals("Empresa LTDA", updated.displayName());
        assertEquals(AccountHolderType.PJ, updated.holderType());
        assertEquals(AccountHolderType.PF, AccountHolderType.fromStringOrDefault(null));
        assertEquals(AccountHolderType.PJ, AccountHolderType.fromStringOrDefault("pj"));
    }

    @Test
    @DisplayName("LgpdErasureRecord: Confirmation phrase validation and Crypto-Shredding")
    void testLgpdCryptoShredding() {
        UUID tenantId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        assertThrows(IllegalArgumentException.class, () ->
                LgpdErasureRecord.initiate(tenantId, userId, "FRASE_ERRADA"));

        LgpdErasureRecord record = LgpdErasureRecord.initiate(
                tenantId, userId, "EXCLUIR_DEFINITIVAMENTE_MINHA_CONTA");
        assertEquals("PENDING", record.getStatus());

        record.markShredded("arn:aws:kms:us-east-2:366476833548:key/destroyed-key-01");
        assertEquals("CRYPTO_SHREDDED", record.getStatus());
        assertNotNull(record.getShreddedAt());
    }
}
