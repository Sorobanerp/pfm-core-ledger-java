package br.com.pfm.ledger.application.service;

import br.com.pfm.ledger.application.port.in.UserProfileUseCase;
import br.com.pfm.ledger.application.port.out.AuditLogRepositoryPort;
import br.com.pfm.ledger.application.port.out.EnvelopeEncryptionKmsPort;
import br.com.pfm.ledger.application.port.out.TenantSubscriptionRepositoryPort;
import br.com.pfm.ledger.application.port.out.UserProfileRepositoryPort;
import br.com.pfm.ledger.domain.AuditLogEntry;
import br.com.pfm.ledger.domain.CategoryBudgetRule;
import br.com.pfm.ledger.domain.FamilyMemberProfile;
import br.com.pfm.ledger.domain.FamilyRole;
import br.com.pfm.ledger.domain.LgpdErasureRecord;
import br.com.pfm.ledger.domain.Money;
import br.com.pfm.ledger.domain.TenantSubscription;
import br.com.pfm.ledger.infrastructure.TenantContextHolder;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Application Service for User Profile, Family RBAC, Category Budgets and LGPD Governance (US-13)
 * with immutable audit trail recording (ADR-010).
 */
@Service
public class UserProfileApplicationService implements UserProfileUseCase {

    private final UserProfileRepositoryPort profileRepository;
    private final TenantSubscriptionRepositoryPort subscriptionRepository;
    private final EnvelopeEncryptionKmsPort kmsPort;
    private final AuditLogRepositoryPort auditLogRepository;
    private final TenantSecurityPolicy securityPolicy;

    public UserProfileApplicationService(
            UserProfileRepositoryPort profileRepository,
            TenantSubscriptionRepositoryPort subscriptionRepository,
            EnvelopeEncryptionKmsPort kmsPort,
            AuditLogRepositoryPort auditLogRepository
    ) {
        this(profileRepository, subscriptionRepository, kmsPort, auditLogRepository, new TenantSecurityPolicy());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public UserProfileApplicationService(
            UserProfileRepositoryPort profileRepository,
            TenantSubscriptionRepositoryPort subscriptionRepository,
            EnvelopeEncryptionKmsPort kmsPort,
            AuditLogRepositoryPort auditLogRepository,
            TenantSecurityPolicy securityPolicy
    ) {
        this.profileRepository = Objects.requireNonNull(profileRepository, "profileRepository must not be null");
        this.subscriptionRepository = Objects.requireNonNull(subscriptionRepository, "subscriptionRepository must not be null");
        this.kmsPort = Objects.requireNonNull(kmsPort, "kmsPort must not be null");
        this.auditLogRepository = Objects.requireNonNull(auditLogRepository, "auditLogRepository must not be null");
        this.securityPolicy = Objects.requireNonNull(securityPolicy, "securityPolicy must not be null");
    }

    private static String resolveTraceId() {
        SpanContext ctx = Span.current().getSpanContext();
        return ctx.isValid() ? ctx.getTraceId() : UUID.randomUUID().toString().replace("-", "");
    }

    private void enforceTenantAccess(UUID targetTenantId) {
        securityPolicy.enforceTenantAccess(targetTenantId);
    }

    @Override
    @Transactional(readOnly = true)
    public FamilyMemberProfile getUserProfile(UUID tenantId, String userSubject) {
        enforceTenantAccess(tenantId);
        Objects.requireNonNull(userSubject, "userSubject must not be null");
        return profileRepository.findMemberBySubject(tenantId, userSubject)
                .orElseGet(() -> new FamilyMemberProfile(
                        UUID.randomUUID(),
                        tenantId,
                        userSubject,
                        userSubject + "@pfm.local",
                        "User " + userSubject,
                        FamilyRole.OWNER,
                        Money.of("0.0000", "BRL"),
                        "ACTIVE",
                        null,
                        null,
                        Instant.now(),
                        Instant.now()
                ));
    }

    @Override
    @Transactional
    public FamilyMemberProfile updateUserProfile(UUID tenantId, String userSubject, String fullName) {
        FamilyMemberProfile profile = getUserProfile(tenantId, userSubject);
        profile.updateProfile(fullName);
        return profileRepository.saveMember(profile);
    }

    @Override
    @Transactional(readOnly = true)
    public List<FamilyMemberProfile> listFamilyMembers(UUID tenantId) {
        enforceTenantAccess(tenantId);
        return profileRepository.listMembersByTenantId(tenantId);
    }

    @Override
    @Transactional
    public FamilyMemberProfile inviteFamilyMember(UUID tenantId, String email, String fullName, FamilyRole role, Money allowance) {
        securityPolicy.enforceInviteFamilyMemberPolicy(tenantId, role);
        Objects.requireNonNull(email, "email must not be null");

        // Pessimistic row-level lock prevents concurrent invitations from bypassing subscription quota
        profileRepository.lockTenantForQuotaCheck(tenantId);

        // Verify quota under lock
        List<FamilyMemberProfile> currentMembers = profileRepository.listMembersByTenantId(tenantId);
        TenantSubscription subscription = subscriptionRepository.findByTenantId(tenantId)
                .orElseGet(() -> TenantSubscription.createDefaultTrial(tenantId));

        if (!subscription.canAddMember(currentMembers.size())) {
            throw new IllegalStateException("Max family members limit of " + subscription.getMaxMembers() + " reached for plan " + subscription.getPlan());
        }

        String rawInvitationToken = UUID.randomUUID().toString();
        String hashedInvitationToken = sha256Hex(rawInvitationToken);
        Instant now = Instant.now();
        Instant expiresAt = now.plusSeconds(48L * 3600);
        UUID memberId = UUID.randomUUID();

        // Persist ONLY the SHA-256 hash of the invitation token in the database
        FamilyMemberProfile persistedMember = new FamilyMemberProfile(
                memberId,
                tenantId,
                email,
                email,
                fullName,
                role,
                allowance,
                "INVITED",
                hashedInvitationToken,
                expiresAt,
                now,
                now
        );

        FamilyMemberProfile saved = profileRepository.saveMember(persistedMember);
        auditLogRepository.append(AuditLogEntry.of(
                tenantId,
                securityPolicy.resolveVerifiedActorId("OWNER"),
                "OWNER",
                "FAMILY_MEMBER_INVITED",
                "TENANT_MEMBER",
                saved.getId().toString(),
                resolveTraceId(),
                "{\"role\":\"" + role.name() + "\"}"
        ));
        // Return the one-time raw invitation token solely in the invite response object
        return new FamilyMemberProfile(
                saved.getId(),
                saved.getTenantId(),
                saved.getUserSubject(),
                saved.getEmail(),
                saved.getFullName(),
                saved.getRole(),
                saved.getSpendingAllowance(),
                saved.getStatus(),
                rawInvitationToken,
                saved.getInvitationExpiresAt(),
                saved.getCreatedAt(),
                saved.getUpdatedAt()
        );
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 hashing failed", ex);
        }
    }

    @Override
    @Transactional
    public boolean removeFamilyMember(UUID tenantId, UUID memberId) {
        enforceTenantAccess(tenantId);
        Objects.requireNonNull(memberId, "memberId must not be null");
        return profileRepository.removeMember(tenantId, memberId);
    }

    @Override
    @Transactional(readOnly = true)
    public List<CategoryBudgetRule> getCategoryBudgets(UUID tenantId) {
        enforceTenantAccess(tenantId);
        return profileRepository.listCategoryBudgetsByTenantId(tenantId);
    }

    @Override
    @Transactional
    public CategoryBudgetRule setCategoryBudget(UUID tenantId, String categoryId, String categoryName, Money monthlyCap, int thresholdPercentage) {
        enforceTenantAccess(tenantId);
        Objects.requireNonNull(categoryId, "categoryId must not be null");
        Objects.requireNonNull(categoryName, "categoryName must not be null");

        CategoryBudgetRule budget = new CategoryBudgetRule(
                UUID.randomUUID(),
                tenantId,
                categoryId,
                categoryName,
                monthlyCap,
                thresholdPercentage,
                Instant.now(),
                Instant.now()
        );

        CategoryBudgetRule saved = profileRepository.saveCategoryBudget(budget);
        auditLogRepository.append(AuditLogEntry.of(
                tenantId,
                securityPolicy.resolveVerifiedActorId("OWNER"),
                "OWNER",
                "CATEGORY_BUDGET_SET",
                "CATEGORY_BUDGET",
                categoryId,
                resolveTraceId(),
                "{\"thresholdPercentage\":" + thresholdPercentage + "}"
        ));
        return saved;
    }

    @Override
    @Transactional
    public boolean setCardPdfPassword(UUID tenantId, UUID cardId, String password) {
        enforceTenantAccess(tenantId);
        Objects.requireNonNull(cardId, "cardId must not be null");
        Objects.requireNonNull(password, "password must not be null");

        byte[] encrypted = kmsPort.encryptForTenant(tenantId, password.getBytes(StandardCharsets.UTF_8));
        String keyId = "alias/pfm-tenant-master-key:" + tenantId;
        profileRepository.saveCardPdfPassword(tenantId, cardId, encrypted, keyId);
        return true;
    }

    @Override
    @Transactional(readOnly = true)
    public ExportDataResult exportUserData(UUID tenantId, UUID userId, String format) {
        enforceTenantAccess(tenantId);
        String exportId = UUID.randomUUID().toString();
        Instant expiresAt = Instant.now().plusSeconds(24L * 3600);
        String downloadUrl = "https://s3.us-east-2.amazonaws.com/pfm-statements-encrypted-prod/exports/" + tenantId + "/" + exportId + "." + format.toLowerCase();

        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest((tenantId.toString() + exportId).getBytes(StandardCharsets.UTF_8));
            String checksum = HexFormat.of().formatHex(hash);
            return new ExportDataResult(tenantId, exportId, downloadUrl, expiresAt, checksum);
        } catch (Exception e) {
            return new ExportDataResult(tenantId, exportId, downloadUrl, expiresAt, "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        }
    }

    @Override
    @Transactional
    public LgpdErasureRecord requestCryptoShredding(UUID tenantId, UUID userId, String confirmationPhrase, String mfaToken) {
        UUID verifiedActorUserId = securityPolicy.enforceCryptoShreddingPolicy(tenantId, userId, mfaToken);

        LgpdErasureRecord record = LgpdErasureRecord.initiate(tenantId, verifiedActorUserId, confirmationPhrase);
        String destroyedKeyId = kmsPort.destroyTenantDek(tenantId);
        record.markShredded(destroyedKeyId);

        // Purge tenant's sensitive data and DEK in database
        profileRepository.purgeTenantDataForCryptoShredding(tenantId);
        LgpdErasureRecord saved = profileRepository.saveLgpdErasureRecord(record);
        auditLogRepository.append(AuditLogEntry.of(
                tenantId,
                verifiedActorUserId.toString(),
                "OWNER",
                "LGPD_CRYPTO_SHREDDING_EXECUTED",
                "KMS_KEY",
                destroyedKeyId,
                resolveTraceId(),
                "{\"status\":\"SHREDDED\"}"
        ));
        return saved;
    }
}
