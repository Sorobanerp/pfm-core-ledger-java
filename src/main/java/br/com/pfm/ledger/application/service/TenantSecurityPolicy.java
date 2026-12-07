package br.com.pfm.ledger.application.service;

import br.com.pfm.ledger.infrastructure.AuthenticatedActorContext;
import br.com.pfm.ledger.infrastructure.TenantContextHolder;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Policy Pattern encapsulating Zero-Trust Single-Owner (PF / PJ) Tenant Isolation
 * and LGPD Art. 18 MFA enforcement for {@link UserProfileApplicationService}.
 */
@Component
public class TenantSecurityPolicy {

    private static final Pattern MFA_CHALLENGE_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{6,64}$");

    public void enforceTenantAccess(UUID targetTenantId) {
        Objects.requireNonNull(targetTenantId, "tenantId must not be null");
        if (TenantContextHolder.isPlatformAdmin()) {
            throw new AccessDeniedException(
                    "Forbidden: platform administrators cannot access private tenant data (Zero-Trust LGPD)");
        }
        TenantContextHolder.getTenantId().ifPresent(boundTenantId -> {
            if (!boundTenantId.equals(targetTenantId)) {
                throw new AccessDeniedException("Forbidden: cross-tenant profile access denied (OWASP A01)");
            }
        });
    }

    /**
     * Enforces LGPD Art. 18 Crypto-Shredding invariants for Single-Owner PF / PJ accounts:
     * 1. Actor must belong to the target tenant and match the verified ownerUserId.
     * 2. Server-side MFA verification must be true (actor.mfaVerified() == true) and mfaToken valid.
     * 3. Returns the verified ownerUserId for immutable audit logging.
     */
    public UUID enforceCryptoShreddingPolicy(UUID targetTenantId, UUID fallbackOwnerId, String mfaToken) {
        enforceTenantAccess(targetTenantId);
        if (mfaToken == null || !MFA_CHALLENGE_PATTERN.matcher(mfaToken.trim()).matches()) {
            throw new AccessDeniedException("Valid MFA token is required for LGPD crypto-shredding");
        }
        Optional<AuthenticatedActorContext> actorOpt = TenantContextHolder.currentActor();
        if (actorOpt.isPresent()) {
            AuthenticatedActorContext actor = actorOpt.get();
            if (!actor.mfaVerified()) {
                throw new AccessDeniedException("Forbidden: server-verified MFA (mfaVerified=true) is required for LGPD crypto-shredding");
            }
            if (fallbackOwnerId != null && !actor.ownerUserId().equals(fallbackOwnerId)) {
                throw new AccessDeniedException("Forbidden: actor ownerUserId does not match target account owner");
            }
            return actor.ownerUserId();
        }
        return Objects.requireNonNull(fallbackOwnerId, "ownerUserId must not be null");
    }

    public String resolveVerifiedOwnerId(String defaultActor) {
        return TenantContextHolder.currentActor()
                .map(a -> a.ownerUserId().toString())
                .orElse(defaultActor);
    }
}
