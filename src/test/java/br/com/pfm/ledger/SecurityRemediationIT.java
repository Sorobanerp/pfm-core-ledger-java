package br.com.pfm.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import br.com.pfm.ledger.adapter.in.grpc.CoreLedgerGrpcServerAdapter;
import br.com.pfm.ledger.adapter.out.PostgresRlsLedgerRepositoryAdapter;
import br.com.pfm.ledger.adapter.out.postgres.OutboxRelayScheduler;
import br.com.pfm.ledger.application.port.out.AuditLogRepositoryPort;
import br.com.pfm.ledger.application.port.out.EnvelopeEncryptionKmsPort;
import br.com.pfm.ledger.application.service.AccessDeniedException;
import br.com.pfm.ledger.application.service.TenantAdminApplicationService;
import br.com.pfm.ledger.application.service.UserProfileApplicationService;
import br.com.pfm.ledger.domain.AccountHolderType;
import br.com.pfm.ledger.domain.AuditLogEntry;
import br.com.pfm.ledger.domain.IllegalStateTransitionException;
import br.com.pfm.ledger.domain.LedgerEntry;
import br.com.pfm.ledger.domain.Money;
import br.com.pfm.ledger.domain.ReceiptReconciliationEngine;
import br.com.pfm.ledger.domain.SubscriptionPlan;
import br.com.pfm.ledger.infrastructure.AuthenticatedActorContext;
import br.com.pfm.ledger.infrastructure.TenantContextHolder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * End-to-end AppSec & Core Banking Security Regression Suite (v2.0.0 Single-Owner PF/PJ)
 * backed by PostgreSQL 16 Testcontainers.
 */
@SpringBootTest
@Testcontainers
class SecurityRemediationIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("pfm_core_ledger")
            .withUsername("postgres")
            .withPassword("postgres");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "pfm_app_user");
        String ephemeralPw = "sec_" + UUID.randomUUID().toString().replace("-", "");
        registry.add("spring.datasource.password", () -> ephemeralPw);
        registry.add("spring.flyway.placeholders.db_app_password", () -> ephemeralPw);

        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", POSTGRES::getUsername);
        registry.add("spring.flyway.password", POSTGRES::getPassword);
    }

    @Autowired
    private UserProfileApplicationService userProfileService;

    @Autowired
    private TenantAdminApplicationService tenantAdminService;

    @Autowired
    private AuditLogRepositoryPort auditLogRepository;

    @Autowired
    private EnvelopeEncryptionKmsPort kmsPort;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private CoreLedgerGrpcServerAdapter coreLedgerGrpcServerAdapter;

    @Autowired
    private PostgresRlsLedgerRepositoryAdapter ledgerRepositoryAdapter;

    @Autowired
    private OutboxRelayScheduler outboxRelayScheduler;

    @Test
    @DisplayName("Crypto-shredding requires verified ownerUserId + MFA, destroys DEK, purges data, and logs real ownerUserId")
    void cryptoShreddingEnforcesOwnerAndMfaAndDestroysDek() throws Exception {
        UUID tenantId = UUID.randomUUID();
        UUID ownerUserId = UUID.randomUUID();
        seedTenantWithPlan(tenantId, SubscriptionPlan.BUSINESS_PJ, AccountHolderType.PJ);

        byte[] ciphertext = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(tenantId, tenantId, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                transactionTemplate.execute(status ->
                        kmsPort.encryptForTenant(tenantId, "CNPJ-SENSITIVE-DATA".getBytes(StandardCharsets.UTF_8))));

        // 1. Mismatched ownerUserId -> denied
        AuthenticatedActorContext wrongOwner =
                AuthenticatedActorContext.tenantOwner(tenantId, UUID.randomUUID(), AccountHolderType.PJ, true);
        TenantContextHolder.callWithActor(wrongOwner, () -> {
            assertThatThrownBy(() -> userProfileService.requestCryptoShredding(
                    tenantId, ownerUserId, "EXCLUIR_DEFINITIVAMENTE_MINHA_CONTA", "654321"))
                    .isInstanceOf(AccessDeniedException.class);
            return null;
        });

        // 2. Owner without server-verified MFA -> denied
        AuthenticatedActorContext ownerNoMfa =
                AuthenticatedActorContext.tenantOwner(tenantId, ownerUserId, AccountHolderType.PJ, false);
        TenantContextHolder.callWithActor(ownerNoMfa, () -> {
            assertThatThrownBy(() -> userProfileService.requestCryptoShredding(
                    tenantId, ownerUserId, "EXCLUIR_DEFINITIVAMENTE_MINHA_CONTA", "654321"))
                    .isInstanceOf(AccessDeniedException.class);
            return null;
        });

        // 3. Verified Owner + MFA -> succeeds, destroys DEK, sets CRYPTO_SHREDDED, logs real ownerUserId
        AuthenticatedActorContext ownerWithMfa =
                AuthenticatedActorContext.tenantOwner(tenantId, ownerUserId, AccountHolderType.PJ, true);
        TenantContextHolder.callWithActor(ownerWithMfa, () ->
                userProfileService.requestCryptoShredding(
                        tenantId, ownerUserId, "EXCLUIR_DEFINITIVAMENTE_MINHA_CONTA", "654321"));

        assertThatThrownBy(() -> kmsPort.decryptForTenant(tenantId, ciphertext))
                .isInstanceOf(IllegalStateException.class);

        String tenantStatus = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(tenantId, tenantId, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                transactionTemplate.execute(status -> jdbcTemplate.queryForObject(
                        "SELECT status FROM public.tenants WHERE tenant_id = ?", String.class, tenantId)));
        assertThat(tenantStatus).isEqualTo("CRYPTO_SHREDDED");

        // Shredded tenant cannot read ledger entries or publish outbox events
        TenantContextHolder.callWithActor(ownerWithMfa, () -> {
            assertThatThrownBy(() -> transactionTemplate.execute(status -> ledgerRepositoryAdapter.findAll()))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("CRYPTO_SHREDDED");
            return null;
        });
        assertThat(outboxRelayScheduler.relayPendingEventsForTenant(tenantId, 10)).isZero();

        // CoreLedgerGrpcServerAdapter rejects unauthenticated (401) and cross-tenant mismatch (403)
        assertThatThrownBy(() -> coreLedgerGrpcServerAdapter.getTenantFinancialSummary(tenantId, "2026-05", "BRL"))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("401");
        AuthenticatedActorContext otherTenantActor = AuthenticatedActorContext.tenantOwner(
                UUID.randomUUID(), UUID.randomUUID(), AccountHolderType.PF, true);
        TenantContextHolder.callWithActor(otherTenantActor, () -> {
            assertThatThrownBy(() -> coreLedgerGrpcServerAdapter.getTenantFinancialSummary(tenantId, "2026-05", "BRL"))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                    .hasMessageContaining("403");
            return null;
        });

        List<AuditLogEntry> logs = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(tenantId, tenantId, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                auditLogRepository.findByTenantId(tenantId));
        assertThat(logs).anySatisfy(entry -> {
            assertThat(entry.action()).isEqualTo("LGPD_CRYPTO_SHREDDING_EXECUTED");
            assertThat(entry.actorId()).isEqualTo(ownerUserId.toString());
        });
    }

    @Test
    @DisplayName("ReceiptReconciliationEngine rejects direct reconciliation of terminal FINALIZED/REVERSED/SHREDDED entries")
    void receiptReconciliationBlocksTerminalStateTransitions() {
        ReceiptReconciliationEngine engine = new ReceiptReconciliationEngine();
        UUID tenantId = UUID.randomUUID();
        UUID cardId = UUID.randomUUID();
        LocalDate today = LocalDate.of(2026, 5, 10);

        ReceiptReconciliationEngine.FiscalReceiptCandidate receipt =
                new ReceiptReconciliationEngine.FiscalReceiptCandidate(
                        UUID.randomUUID(), tenantId, cardId,
                        "35260512345678000199650010000001231000000123",
                        "Mercado", today, Money.brl("150.00"),
                        ReceiptReconciliationEngine.ReceiptLifecycleStatus.PENDING_RECONCILIATION,
                        List.of()
                );

        for (LedgerEntry.ReconciliationStatus terminal : List.of(
                LedgerEntry.ReconciliationStatus.FINALIZED,
                LedgerEntry.ReconciliationStatus.REVERSED,
                LedgerEntry.ReconciliationStatus.SHREDDED
        )) {
            LedgerEntry terminalEntry = new LedgerEntry(
                    UUID.randomUUID(), tenantId, UUID.randomUUID(), cardId,
                    "MORADIA", "ALUGUEL_CONDOMINIO",
                    LedgerEntry.EntryDirection.DEBIT, LedgerEntry.EntryType.STANDARD_EXPENSE,
                    Money.brl("150.00"), today, today, "Closed entry", "idem-" + terminal,
                    null, terminal, Instant.now()
            );
            assertThatThrownBy(() -> engine.reconcileAndDetectInflation(receipt, List.of(terminalEntry), Map.of()))
                    .isInstanceOf(IllegalStateTransitionException.class)
                    .hasMessageContaining(terminal.name());
        }
    }

    @Test
    @DisplayName("TenantAdminApplicationService records real operator ownerUserId & SECURITY DEFINER functions lock search_path")
    void adminAuditIdentityAndHardenedSecurityDefinerSearchPath() throws Exception {
        UUID tenantId = UUID.randomUUID();
        UUID adminOperatorId = UUID.randomUUID();
        AuthenticatedActorContext adminActor = AuthenticatedActorContext.platformAdmin(adminOperatorId);

        TenantContextHolder.callWithActor(adminActor, () -> {
            tenantAdminService.createTenant(tenantId, "Audit Check Tenant", "audit@pfm.local", SubscriptionPlan.BUSINESS_PJ);
            return null;
        });

        List<AuditLogEntry> logs = TenantContextHolder.callWithActor(br.com.pfm.ledger.infrastructure.AuthenticatedActorContext.tenantOwner(tenantId, tenantId, br.com.pfm.ledger.domain.AccountHolderType.PF, true), () ->
                auditLogRepository.findByTenantId(tenantId));
        assertThat(logs).anySatisfy(entry -> {
            assertThat(entry.action()).isEqualTo("TENANT_CREATED");
            assertThat(entry.actorId()).isEqualTo(adminOperatorId.toString());
        });

        List<String> configs = jdbcTemplate.queryForList(
                "SELECT array_to_string(proconfig, ',') FROM pg_proc "
                        + "WHERE proname IN ('current_app_tenant_id', 'is_platform_admin') "
                        + "AND pronamespace = 'public'::regnamespace",
                String.class
        );
        assertThat(configs).hasSize(2).allSatisfy(cfg -> assertThat(cfg).contains("search_path=pg_catalog, public"));
    }

    private void seedTenantWithPlan(UUID tenantId, SubscriptionPlan plan, AccountHolderType holderType) throws Exception {
        AuthenticatedActorContext admin = AuthenticatedActorContext.platformAdmin(UUID.randomUUID());
        TenantContextHolder.callWithActor(admin, () ->
                transactionTemplate.execute(status -> {
                    jdbcTemplate.update(
                            "INSERT INTO public.tenants (id, tenant_id, name, holder_type, plan, status) VALUES (?, ?, 'Sec Test Tenant', ?, ?, 'ACTIVE') ON CONFLICT (tenant_id) DO NOTHING",
                            tenantId, tenantId, holderType.name(), plan.name()
                    );
                    jdbcTemplate.update(
                            "INSERT INTO public.subscriptions (id, tenant_id, plan, status, max_members, max_cards, monthly_pdf_quota, used_pdf_quota) "
                                    + "VALUES (?, ?, ?, 'ACTIVE', 1, 20, 100, 0) ON CONFLICT (tenant_id) DO NOTHING",
                            UUID.randomUUID(), tenantId, plan.name()
                    );
                    return null;
                }));
    }
}
