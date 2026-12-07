package br.com.pfm.ledger.application.port.in;

import br.com.pfm.ledger.domain.AccountHolderProfile;
import br.com.pfm.ledger.domain.AccountHolderType;
import br.com.pfm.ledger.domain.CategoryBudgetRule;
import br.com.pfm.ledger.domain.LgpdErasureRecord;
import br.com.pfm.ledger.domain.Money;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Inbound Port for Single-Owner (PF / PJ) Account Holder Profile, Category Budgets & LGPD.
 */
public interface UserProfileUseCase {

    record ExportDataResult(
            UUID tenantId,
            String exportId,
            String downloadUrl,
            Instant expiresAt,
            String checksumSha256
    ) {}

    AccountHolderProfile getUserProfile(UUID tenantId, String ownerSubject);

    AccountHolderProfile updateUserProfile(UUID tenantId, String ownerSubject, String displayName, AccountHolderType holderType);

    List<CategoryBudgetRule> getCategoryBudgets(UUID tenantId);

    CategoryBudgetRule setCategoryBudget(UUID tenantId, String categoryId, String categoryName, Money monthlyCap, int thresholdPercentage);

    boolean setCardPdfPassword(UUID tenantId, UUID cardId, String password);

    ExportDataResult exportUserData(UUID tenantId, UUID ownerUserId, String format);

    LgpdErasureRecord requestCryptoShredding(UUID tenantId, UUID ownerUserId, String confirmationPhrase, String mfaToken);
}
