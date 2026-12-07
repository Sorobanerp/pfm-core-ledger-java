package br.com.pfm.ledger.infrastructure;

import br.com.pfm.ledger.domain.AccountHolderType;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable Single-Owner (PF / PJ) authenticated actor context propagated via Java 25 {@link ScopedValue}.
 * Sourced exclusively from cryptographically verified tokens/metadata (never from request payloads).
 */
public record AuthenticatedActorContext(
        UUID tenantId,
        UUID ownerUserId,
        AccountHolderType holderType,
        boolean platformAdmin,
        boolean mfaVerified
) {
    public AuthenticatedActorContext {
        if (!platformAdmin) {
            Objects.requireNonNull(tenantId, "tenantId must not be null for non-platform-admin actor");
        }
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        if (!platformAdmin && holderType == null) {
            holderType = AccountHolderType.PF;
        }
    }

    public static AuthenticatedActorContext platformAdmin(UUID adminUserId) {
        return new AuthenticatedActorContext(
                null,
                Objects.requireNonNull(adminUserId, "adminUserId must not be null"),
                null,
                true,
                true
        );
    }

    public static AuthenticatedActorContext tenantOwner(
            UUID tenantId,
            UUID ownerUserId,
            AccountHolderType holderType,
            boolean mfaVerified
    ) {
        return new AuthenticatedActorContext(tenantId, ownerUserId, holderType, false, mfaVerified);
    }
}
