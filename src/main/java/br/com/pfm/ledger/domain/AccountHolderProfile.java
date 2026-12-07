package br.com.pfm.ledger.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Pure immutable Java 25 Domain Record representing the Single-Owner (PF or PJ) account profile.
 */
public record AccountHolderProfile(
        UUID id,
        UUID tenantId,
        UUID ownerUserId,
        AccountHolderType holderType,
        String documentHash,
        String email,
        String displayName,
        String status,
        Instant createdAt,
        Instant updatedAt
) {
    public AccountHolderProfile {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(ownerUserId, "ownerUserId must not be null");
        holderType = holderType != null ? holderType : AccountHolderType.PF;
        documentHash = documentHash != null ? documentHash.trim() : "";
        Objects.requireNonNull(email, "email must not be null");
        displayName = (displayName != null && !displayName.isBlank()) ? displayName.trim() : email;
        status = (status != null && !status.isBlank()) ? status.trim().toUpperCase() : "ACTIVE";
        createdAt = createdAt != null ? createdAt : Instant.now();
        updatedAt = updatedAt != null ? updatedAt : createdAt;
    }

    public AccountHolderProfile withUpdatedProfile(String newDisplayName, AccountHolderType newHolderType) {
        String effectiveName = (newDisplayName != null && !newDisplayName.isBlank())
                ? newDisplayName.trim()
                : this.displayName;
        AccountHolderType effectiveType = newHolderType != null ? newHolderType : this.holderType;
        return new AccountHolderProfile(
                id, tenantId, ownerUserId, effectiveType, documentHash,
                email, effectiveName, status, createdAt, Instant.now()
        );
    }
}
