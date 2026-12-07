package br.com.pfm.ledger.application.port.in;

import br.com.pfm.ledger.domain.AccountHolderType;
import br.com.pfm.ledger.domain.SubscriptionPlan;
import br.com.pfm.ledger.domain.SubscriptionStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Inbound Port for SaaS Platform Administration (Single-Owner PF / PJ).
 */
public interface TenantAdminUseCase {

    record TenantSummaryDTO(
            UUID tenantId,
            String displayName,
            AccountHolderType holderType,
            SubscriptionPlan plan,
            SubscriptionStatus status,
            int maxCards,
            int monthlyPdfQuota,
            int usedPdfQuota,
            Instant createdAt,
            Instant updatedAt
    ) {}

    record PlatformMetricsDTO(
            int totalTenants,
            int activeTenants,
            int trialTenants,
            int pastDueTenants,
            int suspendedTenants,
            long totalTransactionsProcessed,
            long totalAiTokensConsumed,
            long totalPdfStatementsImported,
            Instant generatedAt
    ) {}

    List<TenantSummaryDTO> listTenants(int pageSize, String pageToken, String statusFilter, String planFilter);

    TenantSummaryDTO changeTenantPlan(UUID tenantId, SubscriptionPlan newPlan);

    TenantSummaryDTO updateSubscriptionStatus(UUID tenantId, SubscriptionStatus newStatus, String reason);

    PlatformMetricsDTO getPlatformMetrics(String period);

    default TenantSummaryDTO createTenant(UUID tenantId, String tenantName, String ownerEmail, SubscriptionPlan plan) {
        return changeTenantPlan(tenantId, plan);
    }
}
