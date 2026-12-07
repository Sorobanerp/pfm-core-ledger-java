package br.com.pfm.ledger.application.port.out;

import br.com.pfm.ledger.domain.AccountHolderProfile;
import br.com.pfm.ledger.domain.CategoryBudgetRule;
import br.com.pfm.ledger.domain.LgpdErasureRecord;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Outbound Port for Single-Owner (PF / PJ) Profile, Budgets & LGPD Records.
 */
public interface UserProfileRepositoryPort {

    Optional<AccountHolderProfile> findOwnerBySubject(UUID tenantId, String ownerSubject);

    AccountHolderProfile saveOwnerProfile(AccountHolderProfile profile);

    List<CategoryBudgetRule> listCategoryBudgetsByTenantId(UUID tenantId);

    CategoryBudgetRule saveCategoryBudget(CategoryBudgetRule budget);

    void saveCardPdfPassword(UUID tenantId, UUID cardId, byte[] encryptedPassword, String keyId);

    LgpdErasureRecord saveLgpdErasureRecord(LgpdErasureRecord record);

    void purgeTenantDataForCryptoShredding(UUID tenantId);
}
