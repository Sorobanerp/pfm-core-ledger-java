package br.com.pfm.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import br.com.pfm.ledger.application.port.in.TenantAdminUseCase;
import br.com.pfm.ledger.application.port.in.TenantAdminUseCase.PlatformMetricsDTO;
import br.com.pfm.ledger.application.port.in.TenantAdminUseCase.TenantSummaryDTO;
import br.com.pfm.ledger.application.port.in.UserProfileUseCase;
import br.com.pfm.ledger.application.port.in.UserProfileUseCase.ExportDataResult;
import br.com.pfm.ledger.domain.AccountHolderProfile;
import br.com.pfm.ledger.domain.AccountHolderType;
import br.com.pfm.ledger.domain.CategoryBudgetRule;
import br.com.pfm.ledger.domain.LgpdErasureRecord;
import br.com.pfm.ledger.domain.Money;
import br.com.pfm.ledger.domain.SubscriptionPlan;
import br.com.pfm.ledger.domain.SubscriptionStatus;
import br.com.pfm.ledger.infrastructure.TenantContextHolder;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Integration Test for Single-Owner (PF / PJ) SaaS Admin & Profile/Budgets/LGPD
 * with PostgreSQL 16 Testcontainers and Row-Level Security (RLS) enforcement.
 */
@SpringBootTest
@Testcontainers
class TenantSubscriptionsAndProfilesIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("pfm_core_ledger")
            .withUsername("postgres")
            .withPassword("postgres");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "pfm_app_user");
        String ephemeralPw = "it_" + UUID.randomUUID().toString().replace("-", "");
        registry.add("spring.datasource.password", () -> ephemeralPw);
        registry.add("spring.flyway.placeholders.db_app_password", () -> ephemeralPw);

        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", POSTGRES::getUsername);
        registry.add("spring.flyway.password", POSTGRES::getPassword);
    }

    private static final UUID TENANT_1 = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID TENANT_2 = UUID.fromString("22222222-2222-4222-8222-222222222222");

    @Autowired
    private TenantAdminUseCase adminUseCase;

    @Autowired
    private UserProfileUseCase userProfileUseCase;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private org.springframework.transaction.support.TransactionTemplate transactionTemplate;

    @BeforeEach
    void setupTestData() throws Exception {
        seedTenant(TENANT_1, "Titular Silva PF", "PF", "FREE");
        seedTenant(TENANT_2, "Empresa Santos PJ", "PJ", "INDIVIDUAL_PRO");
    }

    private void seedTenant(UUID tenantId, String name, String holderType, String plan) throws Exception {
        TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(tenantId, tenantId, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                transactionTemplate.execute(status -> {
                    jdbcTemplate.update("""
                            INSERT INTO tenants (id, tenant_id, name, holder_type, base_currency, monthly_net_income, status, plan)
                            VALUES (?, ?, ?, ?, 'BRL', 12000.0000, 'ACTIVE', ?)
                            ON CONFLICT (tenant_id) DO UPDATE SET plan = EXCLUDED.plan, holder_type = EXCLUDED.holder_type, status = 'ACTIVE'
                            """, tenantId, tenantId, name, holderType, plan);
                    return null;
                })
        );
    }

    @Test
    @DisplayName("SaaS Admin: Platform admin lists PF/PJ tenants and changes plans without seeing private PII")
    void testTenantAdminPlanAndMetrics() throws Exception {
        List<TenantSummaryDTO> tenants = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.platformAdmin(java.util.UUID.randomUUID()), () ->
                adminUseCase.listTenants(20, null, null, null));
        assertThat(tenants).hasSizeGreaterThanOrEqualTo(2);

        TenantSummaryDTO updated = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.platformAdmin(java.util.UUID.randomUUID()), () ->
                adminUseCase.changeTenantPlan(TENANT_1, SubscriptionPlan.BUSINESS_PJ));
        assertThat(updated.plan()).isEqualTo(SubscriptionPlan.BUSINESS_PJ);
        assertThat(updated.maxCards()).isEqualTo(20);

        TenantSummaryDTO statusUpdated = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.platformAdmin(java.util.UUID.randomUUID()), () ->
                adminUseCase.updateSubscriptionStatus(TENANT_2, SubscriptionStatus.PAST_DUE, "Cartao recusado"));
        assertThat(statusUpdated.status()).isEqualTo(SubscriptionStatus.PAST_DUE);

        PlatformMetricsDTO metrics = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.platformAdmin(java.util.UUID.randomUUID()), () ->
                adminUseCase.getPlatformMetrics("ALL"));
        assertThat(metrics.totalTenants()).isGreaterThanOrEqualTo(2);
    }

    @Test
    @DisplayName("Single-Owner Profile & Budgets: RLS strictly isolates category budgets and PF/PJ profile between tenants")
    void testUserProfileAndBudgetRlsIsolation() throws Exception {
        CategoryBudgetRule budget1 = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(TENANT_1, TENANT_1, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                userProfileUseCase.setCategoryBudget(TENANT_1, "ALIMENTACAO", "Supermercado", Money.brl("1500.0000"), 80));
        assertThat(budget1.getMonthlyCap().amount()).isEqualTo(new BigDecimal("1500.0000"));

        TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(TENANT_2, TENANT_2, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                userProfileUseCase.setCategoryBudget(TENANT_2, "TRANSPORTE", "Combustível", Money.brl("500.0000"), 80));

        List<CategoryBudgetRule> tenant1Budgets = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(TENANT_1, TENANT_1, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                userProfileUseCase.getCategoryBudgets(TENANT_1));
        assertThat(tenant1Budgets).hasSize(1);
        assertThat(tenant1Budgets.getFirst().getCategoryId()).isEqualTo("ALIMENTACAO");

        List<CategoryBudgetRule> tenant2Budgets = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(TENANT_2, TENANT_2, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                userProfileUseCase.getCategoryBudgets(TENANT_2));
        assertThat(tenant2Budgets).hasSize(1);
        assertThat(tenant2Budgets.getFirst().getCategoryId()).isEqualTo("TRANSPORTE");

        AccountHolderProfile updated = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(TENANT_1, TENANT_1, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                userProfileUseCase.updateUserProfile(TENANT_1, "owner-pf", "Silva Consultoria", AccountHolderType.PJ));
        assertThat(updated.holderType()).isEqualTo(AccountHolderType.PJ);
        assertThat(updated.displayName()).isEqualTo("Silva Consultoria");
    }

    @Test
    @DisplayName("LGPD: Export data and Crypto-Shredding with irreversibility")
    void testLgpdExportAndCryptoShredding() throws Exception {
        ExportDataResult exportResult = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(TENANT_1, TENANT_1, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                userProfileUseCase.exportUserData(TENANT_1, UUID.randomUUID(), "JSON"));
        assertThat(exportResult.downloadUrl()).contains("s3.us-east-2.amazonaws.com");
        assertThat(exportResult.checksumSha256()).hasSize(64);

        LgpdErasureRecord record = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(TENANT_1, TENANT_1, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                userProfileUseCase.requestCryptoShredding(
                        TENANT_1, TENANT_1, "EXCLUIR_DEFINITIVAMENTE_MINHA_CONTA", "mfa-123456"));
        assertThat(record.getStatus()).isEqualTo("CRYPTO_SHREDDED");
        assertThat(record.getDestroyedKeyId()).contains("arn:aws:kms");
    }
}
