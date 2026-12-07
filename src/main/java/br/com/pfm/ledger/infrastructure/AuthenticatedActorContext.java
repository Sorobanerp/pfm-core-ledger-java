package br.com.pfm.ledger.infrastructure;

import br.com.pfm.ledger.domain.FamilyRole;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable authenticated actor context propagated via Java 25 {@link ScopedValue}.
 * Sourced exclusively from cryptographically verified tokens/metadata (never from request payloads).
 */
public record AuthenticatedActorContext(
        UUID tenantId,
        UUID actorUserId,
        FamilyRole familyRole,
        boolean platformAdmin,
        boolean mfaVerified
) {
    public AuthenticatedActorContext {
        if (!platformAdmin) {
            Objects.requireNonNull(tenantId, "tenantId must not be null for non-platform-admin actor");
        }
        Objects.requireNonNull(actorUserId, "actorUserId must not be null");
        if (!platformAdmin && familyRole == null) {
            throw new IllegalArgumentException("familyRole must not be null for tenant actor");
        }
    }

    public static AuthenticatedActorContext platformAdmin(UUID adminUserId) {
        return new AuthenticatedActorContext(null, Objects.requireNonNull(adminUserId, "adminUserId must not be null"), null, true, true);
    }

    public static AuthenticatedActorContext tenantUser(
            UUID tenantId, UUID actorUserId, FamilyRole familyRole, boolean mfaVerified) {
        return new AuthenticatedActorContext(tenantId, actorUserId, familyRole, false, mfaVerified);
    }
}
