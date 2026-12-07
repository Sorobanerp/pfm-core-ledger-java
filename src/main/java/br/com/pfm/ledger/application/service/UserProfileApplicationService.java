package br.com.pfm.ledger.application.service;

import br.com.pfm.ledger.application.port.in.UserProfileUseCase;
import br.com.pfm.ledger.application.port.out.AuditLogRepositoryPort;
import br.com.pfm.ledger.application.port.out.EnvelopeEncryptionKmsPort;
import br.com.pfm.ledger.application.port.out.UserProfileRepositoryPort;
import br.com.pfm.ledger.domain.AccountHolderProfile;
import br.com.pfm.ledger.domain.AccountHolderType;
import br.com.pfm.ledger.domain.AuditLogEntry;
import br.com.pfm.ledger.domain.CategoryBudgetRule;
import br.com.pfm.ledger.domain.LgpdErasureRecord;
import br.com.pfm.ledger.domain.Money;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Application Service for Single-Owner (PF / PJ) Account Profile, Category Budgets & LGPD Governance
 * with immutable audit trail recording (ADR-010).
 */
@Service
public class UserProfileApplicationService implements UserProfileUseCase {

    private final UserProfileRepositoryPort profileRepository;
    private final EnvelopeEncryptionKmsPort kmsPort;
    private final AuditLogRepositoryPort auditLogRepository;
    private final TenantSecurityPolicy securityPolicy;

    public UserProfileApplicationService(
            UserProfileRepositoryPort profileRepository,
            EnvelopeEncryptionKmsPort kmsPort,
            AuditLogRepositoryPort auditLogRepository
    ) {
        this(profileRepository, kmsPort, auditLogRepository, new TenantSecurityPolicy());
    }

    @Autowired
    public UserProfileApplicationService(
            UserProfileRepositoryPort profileRepository,
            EnvelopeEncryptionKmsPort kmsPort,
            AuditLogRepositoryPort auditLogRepository,
            TenantSecurityPolicy securityPolicy
    ) {
        this.profileRepository = Objects.requireNonNull(profileRepository, "profileRepository must not be null");
        this.kmsPort = Objects.requireNonNull(kmsPort, "kmsPort must not be null");
        this.auditLogRepository = Objects.requireNonNull(auditLogRepository, "auditLogRepository must not be null");
        this.securityPolicy = Objects.requireNonNull(securityPolicy, "securityPolicy must not be null");
    }

    private static String resolveTraceId() {
        SpanContext ctx = Span.current().getSpanContext();
        return ctx.isValid() ? ctx.getTraceId() : UUID.randomUUID().toString().replace("-", "");
    }

    @Override
    @Transactional(readOnly = true)
    public AccountHolderProfile getUserProfile(UUID tenantId, String ownerSubject) {
        securityPolicy.enforceTenantAccess(tenantId);
        Objects.requireNonNull(ownerSubject, "ownerSubject must not be null");
        return profileRepository.findOwnerBySubject(tenantId, ownerSubject)
                .orElseGet(() -> new AccountHolderProfile(
                        UUID.randomUUID(),
                        tenantId,
                        parseUuidOrDeterministic(ownerSubject),
                        AccountHolderType.PF,
                        "",
                        ownerSubject + "@pfm.local",
                        "Titular " + ownerSubject,
                        "ACTIVE",
                        Instant.now(),
                        Instant.now()
                ));
    }

    @Override
    @Transactional
    public AccountHolderProfile updateUserProfile(
            UUID tenantId,
            String ownerSubject,
            String displayName,
            AccountHolderType holderType
    ) {
        AccountHolderProfile profile = getUserProfile(tenantId, ownerSubject);
        return profileRepository.saveOwnerProfile(profile.withUpdatedProfile(displayName, holderType));
    }

    @Override
    @Transactional(readOnly = true)
    public List<CategoryBudgetRule> getCategoryBudgets(UUID tenantId) {
        securityPolicy.enforceTenantAccess(tenantId);
        return profileRepository.listCategoryBudgetsByTenantId(tenantId);
    }

    @Override
    @Transactional
    public CategoryBudgetRule setCategoryBudget(
            UUID tenantId,
            String categoryId,
            String categoryName,
            Money monthlyCap,
            int thresholdPercentage
    ) {
        securityPolicy.enforceTenantAccess(tenantId);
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
                securityPolicy.resolveVerifiedOwnerId("OWNER"),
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
        securityPolicy.enforceTenantAccess(tenantId);
        Objects.requireNonNull(cardId, "cardId must not be null");
        Objects.requireNonNull(password, "password must not be null");

        byte[] encrypted = kmsPort.encryptForTenant(tenantId, password.getBytes(StandardCharsets.UTF_8));
        String keyId = "alias/pfm-tenant-master-key:" + tenantId;
        profileRepository.saveCardPdfPassword(tenantId, cardId, encrypted, keyId);
        return true;
    }

    @Override
    @Transactional(readOnly = true)
    public ExportDataResult exportUserData(UUID tenantId, UUID ownerUserId, String format) {
        securityPolicy.enforceTenantAccess(tenantId);
        String exportId = UUID.randomUUID().toString();
        Instant expiresAt = Instant.now().plusSeconds(24L * 3600);
        String downloadUrl = "https://s3.us-east-2.amazonaws.com/pfm-statements-encrypted-prod/exports/"
                + tenantId + "/" + exportId + "." + format.toLowerCase();

        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest((tenantId.toString() + exportId).getBytes(StandardCharsets.UTF_8));
            String checksum = HexFormat.of().formatHex(hash);
            return new ExportDataResult(tenantId, exportId, downloadUrl, expiresAt, checksum);
        } catch (Exception e) {
            return new ExportDataResult(tenantId, exportId, downloadUrl, expiresAt,
                    "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        }
    }

    @Override
    @Transactional
    public LgpdErasureRecord requestCryptoShredding(
            UUID tenantId,
            UUID ownerUserId,
            String confirmationPhrase,
            String mfaToken
    ) {
        UUID verifiedOwnerId = securityPolicy.enforceCryptoShreddingPolicy(tenantId, ownerUserId, mfaToken);

        LgpdErasureRecord record = LgpdErasureRecord.initiate(tenantId, verifiedOwnerId, confirmationPhrase);
        String destroyedKeyId = kmsPort.destroyTenantDek(tenantId);
        record.markShredded(destroyedKeyId);

        profileRepository.purgeTenantDataForCryptoShredding(tenantId);
        LgpdErasureRecord saved = profileRepository.saveLgpdErasureRecord(record);
        auditLogRepository.append(AuditLogEntry.of(
                tenantId,
                verifiedOwnerId.toString(),
                "OWNER",
                "LGPD_CRYPTO_SHREDDING_EXECUTED",
                "KMS_KEY",
                destroyedKeyId,
                resolveTraceId(),
                "{\"status\":\"CRYPTO_SHREDDED\"}"
        ));
        return saved;
    }

    private static UUID parseUuidOrDeterministic(String subject) {
        try {
            return UUID.fromString(subject.trim());
        } catch (IllegalArgumentException ex) {
            return UUID.nameUUIDFromBytes(subject.getBytes(StandardCharsets.UTF_8));
        }
    }
}
