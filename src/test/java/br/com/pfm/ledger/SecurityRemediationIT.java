package br.com.pfm.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import br.com.pfm.ledger.application.port.out.AuditLogRepositoryPort;
import br.com.pfm.ledger.application.port.out.EnvelopeEncryptionKmsPort;
import br.com.pfm.ledger.application.service.AccessDeniedException;
import br.com.pfm.ledger.application.service.TenantAdminApplicationService;
import br.com.pfm.ledger.application.service.UserProfileApplicationService;
import br.com.pfm.ledger.domain.AuditLogEntry;
import br.com.pfm.ledger.domain.FamilyMemberProfile;
import br.com.pfm.ledger.domain.FamilyRole;
import br.com.pfm.ledger.domain.IllegalStateTransitionException;
import br.com.pfm.ledger.domain.LedgerEntry;
import br.com.pfm.ledger.domain.Money;
import br.com.pfm.ledger.domain.ReceiptReconciliationEngine;
import br.com.pfm.ledger.domain.SubscriptionPlan;
import br.com.pfm.ledger.infrastructure.AuthenticatedActorContext;
import br.com.pfm.ledger.infrastructure.TenantContextHolder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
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
 * End-to-end AppSec & Core Banking Security Regression Suite (v1.0.4) backed by PostgreSQL 16.
 * Validates RBAC privilege-escalation guards, pessimistic FOR UPDATE quota locking,
 * SHA-256 invitation token hashing, MFA-enforced crypto-shredding, terminal FSM transitions,
 * real operator audit identity, and hardened SECURITY DEFINER search_path.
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

    @Test
    @DisplayName("RBAC: MEMBER cannot invite users and OWNER cannot invite as OWNER")
    void rbacInvitePrivilegeEscalationDenied() throws Exception {
        UUID tenantId = UUID.randomUUID();
        seedTenantWithPlan(tenantId, SubscriptionPlan.FAMILY_PLUS, 5);

        AuthenticatedActorContext memberActor =
                AuthenticatedActorContext.tenantUser(tenantId, UUID.randomUUID(), FamilyRole.MEMBER, true);
        TenantContextHolder.callWithActor(memberActor, () -> {
            assertThatThrownBy(() -> userProfileService.inviteFamilyMember(
                    tenantId, "victim@pfm.local", "Victim", FamilyRole.MEMBER, Money.brl("100.00")))
                    .isInstanceOf(AccessDeniedException.class);
            return null;
        });

        AuthenticatedActorContext ownerActor =
                AuthenticatedActorContext.tenantUser(tenantId, UUID.randomUUID(), FamilyRole.OWNER, true);
        TenantContextHolder.callWithActor(ownerActor, () -> {
            assertThatThrownBy(() -> userProfileService.inviteFamilyMember(
                    tenantId, "escalate@pfm.local", "Escalate", FamilyRole.OWNER, Money.brl("100.00")))
                    .isInstanceOf(AccessDeniedException.class);
            return null;
        });
    }

    @Test
    @DisplayName("Concurrent invitations serialize via FOR UPDATE, enforce exact quota, and store SHA-256 token hash")
    void concurrentInvitationsEnforceExactQuotaAndHashToken() throws Exception {
        UUID tenantId = UUID.randomUUID();
        UUID ownerUserId = UUID.randomUUID();
        seedTenantWithPlan(tenantId, SubscriptionPlan.FREE, 1);

        int threads = 8;
        CountDownLatch startGate = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        List<FamilyMemberProfile> created = new ArrayList<>();

        try (ExecutorService vt = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>(threads);
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(vt.submit(() -> {
                    startGate.await();
                    AuthenticatedActorContext ownerActor =
                            AuthenticatedActorContext.tenantUser(tenantId, ownerUserId, FamilyRole.OWNER, true);
                    try {
                        FamilyMemberProfile invited = TenantContextHolder.callWithActor(ownerActor, () ->
                                userProfileService.inviteFamilyMember(
                                        tenantId,
                                        "member" + idx + "@pfm.local",
                                        "Member " + idx,
                                        FamilyRole.MEMBER,
                                        Money.brl("500.00")
                                ));
                        synchronized (created) {
                            created.add(invited);
                        }
                        succeeded.incrementAndGet();
                    } catch (IllegalStateException quotaEx) {
                        rejected.incrementAndGet();
                    }
                    return null;
                }));
            }
            startGate.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        }

        assertThat(succeeded.get()).as("Exactly 1 invite must succeed for max_members=1").isEqualTo(1);
        assertThat(rejected.get()).as("Remaining 7 concurrent invites must be rejected").isEqualTo(threads - 1);

        // Verify DB stores ONLY SHA-256 hash of invitation_token (never raw UUID)
        FamilyMemberProfile winner = created.getFirst();
        String expectedHash = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256")
                        .digest(winner.getInvitationToken().getBytes(StandardCharsets.UTF_8)));

        String storedToken = TenantContextHolder.callWithTenant(tenantId, () ->
                transactionTemplate.execute(status -> jdbcTemplate.queryForObject(
                        "SELECT invitation_token FROM public.tenant_members WHERE id = ?",
                        String.class,
                        winner.getId()
                )));
        assertThat(storedToken).isEqualTo(expectedHash);
        assertThat(storedToken).isNotEqualTo(winner.getInvitationToken());
    }

    @Test
    @DisplayName("Crypto-shredding requires OWNER + MFA, destroys DEK, anonymizes PII, and logs real actorUserId")
    void cryptoShreddingEnforcesOwnerAndMfaAndDestroysDek() throws Exception {
        UUID tenantId = UUID.randomUUID();
        UUID ownerUserId = UUID.randomUUID();
        seedTenantWithPlan(tenantId, SubscriptionPlan.FAMILY_PLUS, 5);

        byte[] ciphertext = TenantContextHolder.callWithTenant(tenantId, () ->
                transactionTemplate.execute(status ->
                        kmsPort.encryptForTenant(tenantId, "CPF-SENSITIVE-DATA".getBytes(StandardCharsets.UTF_8))));

        // 1. MEMBER with MFA -> denied
        AuthenticatedActorContext memberWithMfa =
                AuthenticatedActorContext.tenantUser(tenantId, UUID.randomUUID(), FamilyRole.MEMBER, true);
        TenantContextHolder.callWithActor(memberWithMfa, () -> {
            assertThatThrownBy(() -> userProfileService.requestCryptoShredding(
                    tenantId, memberWithMfa.actorUserId(), "EXCLUIR_DEFINITIVAMENTE_MINHA_CONTA", "654321"))
                    .isInstanceOf(AccessDeniedException.class);
            return null;
        });

        // 2. OWNER without server-verified MFA -> denied
        AuthenticatedActorContext ownerNoMfa =
                AuthenticatedActorContext.tenantUser(tenantId, ownerUserId, FamilyRole.OWNER, false);
        TenantContextHolder.callWithActor(ownerNoMfa, () -> {
            assertThatThrownBy(() -> userProfileService.requestCryptoShredding(
                    tenantId, ownerUserId, "EXCLUIR_DEFINITIVAMENTE_MINHA_CONTA", "654321"))
                    .isInstanceOf(AccessDeniedException.class);
            return null;
        });

        // 3. OWNER with verified MFA -> succeeds, destroys DEK, anonymizes PII, logs real actorUserId
        AuthenticatedActorContext ownerWithMfa =
                AuthenticatedActorContext.tenantUser(tenantId, ownerUserId, FamilyRole.OWNER, true);
        TenantContextHolder.callWithActor(ownerWithMfa, () ->
                userProfileService.requestCryptoShredding(
                        tenantId, UUID.randomUUID(), "EXCLUIR_DEFINITIVAMENTE_MINHA_CONTA", "654321"));

        assertThatThrownBy(() -> kmsPort.decryptForTenant(tenantId, ciphertext))
                .isInstanceOf(IllegalStateException.class);

        String tenantStatus = TenantContextHolder.callWithTenant(tenantId, () ->
                transactionTemplate.execute(status -> jdbcTemplate.queryForObject(
                        "SELECT status FROM public.tenants WHERE tenant_id = ?", String.class, tenantId)));
        assertThat(tenantStatus).isEqualTo("SHREDDED");

        List<AuditLogEntry> logs = TenantContextHolder.callWithTenant(tenantId, () ->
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
    @DisplayName("TenantAdminApplicationService records real operator actorUserId & SECURITY DEFINER functions lock search_path")
    void adminAuditIdentityAndHardenedSecurityDefinerSearchPath() throws Exception {
        UUID tenantId = UUID.randomUUID();
        UUID adminOperatorId = UUID.randomUUID();
        AuthenticatedActorContext adminActor = AuthenticatedActorContext.platformAdmin(adminOperatorId);

        TenantContextHolder.callWithActor(adminActor, () -> {
            tenantAdminService.createTenant(tenantId, "Audit Check Tenant", "audit@pfm.local", SubscriptionPlan.FAMILY_PLUS);
            return null;
        });

        List<AuditLogEntry> logs = TenantContextHolder.callWithTenant(tenantId, () ->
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

    private void seedTenantWithPlan(UUID tenantId, SubscriptionPlan plan, int maxMembers) throws Exception {
        AuthenticatedActorContext admin = AuthenticatedActorContext.platformAdmin(UUID.randomUUID());
        TenantContextHolder.callWithActor(admin, () ->
                transactionTemplate.execute(status -> {
                    jdbcTemplate.update(
                            "INSERT INTO public.tenants (id, tenant_id, name, plan, status) VALUES (?, ?, 'Sec Test Tenant', ?, 'ACTIVE') ON CONFLICT (tenant_id) DO NOTHING",
                            tenantId, tenantId, plan.name()
                    );
                    jdbcTemplate.update(
                            "INSERT INTO public.subscriptions (id, tenant_id, plan, status, max_members, max_cards, monthly_pdf_quota, used_pdf_quota) "
                                    + "VALUES (?, ?, ?, 'ACTIVE', ?, 2, 10, 0) ON CONFLICT (tenant_id) DO UPDATE SET max_members = EXCLUDED.max_members",
                            UUID.randomUUID(), tenantId, plan.name(), maxMembers
                    );
                    return null;
                }));
    }
}
