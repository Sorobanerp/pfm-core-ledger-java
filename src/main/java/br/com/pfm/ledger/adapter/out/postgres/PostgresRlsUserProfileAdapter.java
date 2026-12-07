package br.com.pfm.ledger.adapter.out.postgres;

import br.com.pfm.ledger.application.port.out.UserProfileRepositoryPort;
import br.com.pfm.ledger.domain.AccountHolderProfile;
import br.com.pfm.ledger.domain.AccountHolderType;
import br.com.pfm.ledger.domain.CategoryBudgetRule;
import br.com.pfm.ledger.domain.LgpdErasureRecord;
import br.com.pfm.ledger.domain.Money;
import br.com.pfm.ledger.infrastructure.RlsTenantJdbcInterceptor;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Outbound Adapter implementing PostgreSQL RLS-aware persistence for Single-Owner (PF / PJ)
 * Profile, Category Budgets & LGPD Crypto-Shredding.
 */
@Repository
public class PostgresRlsUserProfileAdapter implements UserProfileRepositoryPort {

    private final JdbcTemplate jdbcTemplate;

    public PostgresRlsUserProfileAdapter(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    private void enforceSessionContext() {
        RlsTenantJdbcInterceptor.ensureTransactionRlsContext(jdbcTemplate);
    }

    @Override
    public Optional<AccountHolderProfile> findOwnerBySubject(UUID tenantId, String ownerSubject) {
        enforceSessionContext();
        final String sql = """
                SELECT m.id, m.tenant_id, m.user_subject, m.email, m.full_name, m.status,
                       m.created_at, m.updated_at,
                       COALESCE(t.holder_type, 'PF') AS holder_type,
                       COALESCE(t.document_hash, '') AS document_hash
                FROM public.tenant_members m
                JOIN public.tenants t ON t.tenant_id = m.tenant_id
                WHERE m.tenant_id = ? AND (m.user_subject = ? OR m.email = ?)
                LIMIT 1
                """;
        return jdbcTemplate.query(sql, (rs, rowNum) -> mapOwner(rs), tenantId, ownerSubject, ownerSubject)
                .stream()
                .findFirst();
    }

    @Override
    public AccountHolderProfile saveOwnerProfile(AccountHolderProfile profile) {
        enforceSessionContext();
        jdbcTemplate.update(
                "UPDATE public.tenants SET holder_type = ?, document_hash = ?, name = ?, updated_at = NOW() WHERE tenant_id = ?",
                profile.holderType().name(),
                profile.documentHash(),
                profile.displayName(),
                profile.tenantId()
        );
        final String sql = """
                INSERT INTO public.tenant_members (
                    id, tenant_id, user_subject, email, full_name, role, status, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, 'OWNER', ?, ?, ?)
                ON CONFLICT (tenant_id, user_subject) DO UPDATE SET
                    email = EXCLUDED.email,
                    full_name = EXCLUDED.full_name,
                    status = EXCLUDED.status,
                    updated_at = EXCLUDED.updated_at
                """;
        jdbcTemplate.update(
                sql,
                profile.id(),
                profile.tenantId(),
                profile.ownerUserId().toString(),
                profile.email(),
                profile.displayName(),
                profile.status(),
                Timestamp.from(profile.createdAt()),
                Timestamp.from(profile.updatedAt())
        );
        return profile;
    }

    @Override
    public List<CategoryBudgetRule> listCategoryBudgetsByTenantId(UUID tenantId) {
        enforceSessionContext();
        final String sql = """
                SELECT id, tenant_id, category_id, category_name, monthly_cap,
                       alert_threshold_percentage, created_at, updated_at
                FROM public.category_budgets
                WHERE tenant_id = ?
                ORDER BY category_name ASC
                """;
        return jdbcTemplate.query(sql, (rs, rowNum) -> mapBudget(rs), tenantId);
    }

    @Override
    public CategoryBudgetRule saveCategoryBudget(CategoryBudgetRule budget) {
        enforceSessionContext();
        final String sql = """
                INSERT INTO public.category_budgets (
                    id, tenant_id, category_id, category_name, monthly_cap,
                    alert_threshold_percentage, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, category_id) DO UPDATE SET
                    category_name = EXCLUDED.category_name,
                    monthly_cap = EXCLUDED.monthly_cap,
                    alert_threshold_percentage = EXCLUDED.alert_threshold_percentage,
                    updated_at = EXCLUDED.updated_at
                """;
        jdbcTemplate.update(
                sql,
                budget.getId(),
                budget.getTenantId(),
                budget.getCategoryId(),
                budget.getCategoryName(),
                budget.getMonthlyCap().amount(),
                budget.getAlertThresholdPercentage(),
                Timestamp.from(budget.getCreatedAt()),
                Timestamp.from(budget.getUpdatedAt())
        );
        return budget;
    }

    @Override
    public void saveCardPdfPassword(UUID tenantId, UUID cardId, byte[] encryptedPassword, String keyId) {
        enforceSessionContext();
        final String sql = """
                INSERT INTO public.card_pdf_passwords (
                    id, tenant_id, card_id, encrypted_password, key_id, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, NOW(), NOW())
                ON CONFLICT (tenant_id, card_id) DO UPDATE SET
                    encrypted_password = EXCLUDED.encrypted_password,
                    key_id = EXCLUDED.key_id,
                    updated_at = NOW()
                """;
        jdbcTemplate.update(sql, UUID.randomUUID(), tenantId, cardId, encryptedPassword, keyId);
    }

    @Override
    public LgpdErasureRecord saveLgpdErasureRecord(LgpdErasureRecord record) {
        enforceSessionContext();
        final String sql = """
                INSERT INTO public.lgpd_erasure_requests (
                    id, tenant_id, user_id, confirmation_phrase, status,
                    destroyed_key_id, shredded_at, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        jdbcTemplate.update(
                sql,
                record.getId(),
                record.getTenantId(),
                record.getUserId(),
                record.getConfirmationPhrase(),
                record.getStatus(),
                record.getDestroyedKeyId(),
                record.getShreddedAt() != null ? Timestamp.from(record.getShreddedAt()) : null,
                Timestamp.from(record.getCreatedAt()),
                Timestamp.from(record.getUpdatedAt())
        );
        return record;
    }

    @Override
    public void purgeTenantDataForCryptoShredding(UUID tenantId) {
        enforceSessionContext();
        jdbcTemplate.update("DELETE FROM public.tenant_encryption_keys WHERE tenant_id = ?", tenantId);
        jdbcTemplate.update("DELETE FROM public.card_pdf_passwords WHERE tenant_id = ?", tenantId);
        jdbcTemplate.update("DELETE FROM public.receipt_items WHERE tenant_id = ?", tenantId);
        jdbcTemplate.update("DELETE FROM public.installment_schedules WHERE tenant_id = ?", tenantId);
        jdbcTemplate.update("DELETE FROM public.outbox_events WHERE tenant_id = ?", tenantId);
        jdbcTemplate.update("DELETE FROM public.ledger_entries WHERE tenant_id = ?", tenantId);
        jdbcTemplate.update("DELETE FROM public.financial_contracts WHERE tenant_id = ?", tenantId);
        jdbcTemplate.update("DELETE FROM public.credit_cards WHERE tenant_id = ?", tenantId);
        jdbcTemplate.update("DELETE FROM public.financial_accounts WHERE tenant_id = ?", tenantId);
        jdbcTemplate.update("UPDATE public.subscriptions SET status = 'CRYPTO_SHREDDED', updated_at = NOW() WHERE tenant_id = ?", tenantId);
        jdbcTemplate.update("UPDATE public.tenants SET status = 'CRYPTO_SHREDDED', tax_id_encrypted = NULL, document_hash = '', name = 'ANONYMIZED_TENANT', updated_at = NOW() WHERE tenant_id = ?", tenantId);
        jdbcTemplate.update("UPDATE public.tenant_members SET email = 'shredded@pfm.local', full_name = 'ANONYMIZED', status = 'CRYPTO_SHREDDED', updated_at = NOW() WHERE tenant_id = ?", tenantId);
    }

    private AccountHolderProfile mapOwner(ResultSet rs) throws SQLException {
        Timestamp createdAtTs = rs.getTimestamp("created_at");
        Timestamp updatedAtTs = rs.getTimestamp("updated_at");
        String subject = rs.getString("user_subject");
        UUID ownerId;
        try {
            ownerId = UUID.fromString(subject);
        } catch (Exception ex) {
            ownerId = UUID.nameUUIDFromBytes(subject.getBytes(StandardCharsets.UTF_8));
        }
        return new AccountHolderProfile(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                ownerId,
                AccountHolderType.fromStringOrDefault(rs.getString("holder_type")),
                rs.getString("document_hash"),
                rs.getString("email"),
                rs.getString("full_name"),
                rs.getString("status"),
                createdAtTs != null ? createdAtTs.toInstant() : Instant.now(),
                updatedAtTs != null ? updatedAtTs.toInstant() : Instant.now()
        );
    }

    private CategoryBudgetRule mapBudget(ResultSet rs) throws SQLException {
        Timestamp createdAtTs = rs.getTimestamp("created_at");
        Timestamp updatedAtTs = rs.getTimestamp("updated_at");
        BigDecimal cap = rs.getBigDecimal("monthly_cap");

        return new CategoryBudgetRule(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("category_id"),
                rs.getString("category_name"),
                Money.of(cap != null ? cap : BigDecimal.ZERO, "BRL"),
                rs.getInt("alert_threshold_percentage"),
                createdAtTs != null ? createdAtTs.toInstant() : Instant.now(),
                updatedAtTs != null ? updatedAtTs.toInstant() : Instant.now()
        );
    }
}
