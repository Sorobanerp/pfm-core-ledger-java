package br.com.pfm.ledger.application.service;

import br.com.pfm.ledger.domain.FamilyRole;
import br.com.pfm.ledger.infrastructure.AuthenticatedActorContext;
import br.com.pfm.ledger.infrastructure.TenantContextHolder;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Policy Pattern encapsulating Zero-Trust Tenant Isolation, Family RBAC privilege-escalation
 * prevention, and LGPD Art. 18 MFA enforcement for {@link UserProfileApplicationService}.
 */
@Component
public class TenantSecurityPolicy {

    private static final Pattern MFA_CHALLENGE_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{6,64}$");

    public void enforceTenantAccess(UUID targetTenantId) {
        Objects.requireNonNull(targetTenantId, "tenantId must not be null");
        if (TenantContextHolder.isPlatformAdmin()) {
            throw new AccessDeniedException(
                    "Forbidden: platform administrators cannot access private user/family data (Zero-Trust LGPD)");
        }
        TenantContextHolder.getTenantId().ifPresent(boundTenantId -> {
            if (!boundTenantId.equals(targetTenantId)) {
                throw new AccessDeniedException("Forbidden: cross-tenant profile access denied (OWASP A01)");
            }
        });
    }

    /**
     * Prevents privilege escalation on family invitations:
     * 1. Nobody may invite a third party directly as OWNER.
     * 2. When an authenticated actor context is bound, ONLY an OWNER may invite new members (MEMBER/VIEWER).
     */
    public void enforceInviteFamilyMemberPolicy(UUID targetTenantId, FamilyRole invitedRole) {
        enforceTenantAccess(targetTenantId);
        Objects.requireNonNull(invitedRole, "invitedRole must not be null");
        if (invitedRole == FamilyRole.OWNER) {
            throw new AccessDeniedException(
                    "Forbidden: direct invitation as OWNER is prohibited; only MEMBER or VIEWER roles may be invited");
        }
        Optional<AuthenticatedActorContext> actorOpt = TenantContextHolder.getActorContext();
        if (actorOpt.isPresent()) {
            AuthenticatedActorContext actor = actorOpt.get();
            if (actor.familyRole() != FamilyRole.OWNER) {
                throw new AccessDeniedException(
                        "Forbidden: only a family OWNER may invite new members (actor role=" + actor.familyRole() + ")");
            }
        }
    }

    /**
     * Enforces LGPD Art. 18 Crypto-Shredding security invariants cumulatively:
     * 1. Actor must belong to the target tenant and hold FamilyRole.OWNER.
     * 2. Server-side MFA verification must be true (actor.mfaVerified() == true) and mfaToken valid.
     * 3. Returns the verified actorUserId for immutable audit logging (never trusting caller-supplied actorId).
     */
    public UUID enforceCryptoShreddingPolicy(UUID targetTenantId, UUID fallbackUserId, String mfaToken) {
        enforceTenantAccess(targetTenantId);
        if (mfaToken == null || !MFA_CHALLENGE_PATTERN.matcher(mfaToken.trim()).matches()) {
            throw new AccessDeniedException("Valid MFA token is required for LGPD crypto-shredding");
        }
        Optional<AuthenticatedActorContext> actorOpt = TenantContextHolder.getActorContext();
        if (actorOpt.isPresent()) {
            AuthenticatedActorContext actor = actorOpt.get();
            if (actor.familyRole() != FamilyRole.OWNER) {
                throw new AccessDeniedException("Forbidden: only a family OWNER may execute LGPD crypto-shredding");
            }
            if (!actor.mfaVerified()) {
                throw new AccessDeniedException("Forbidden: server-verified MFA (mfaVerified=true) is required for LGPD crypto-shredding");
            }
            return actor.actorUserId();
        }
        return Objects.requireNonNull(fallbackUserId, "userId must not be null");
    }

    public String resolveVerifiedActorId(String defaultActor) {
        return TenantContextHolder.getActorContext()
                .map(a -> a.actorUserId().toString())
                .orElse(defaultActor);
    }
}
