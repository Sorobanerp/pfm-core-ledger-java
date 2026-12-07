package br.com.pfm.ledger.domain;

import java.util.Objects;
import java.util.UUID;

/**
 * Java 25 LTS Algebraic Data Types (ADTs) modeled via {@code sealed interface} + immutable
 * {@code record} variants with exhaustive pattern matching for core banking ledger decisions.
 */
public final class LedgerDomainOutcomes {

    private LedgerDomainOutcomes() {
    }

    /**
     * Exhaustive outcome of a double-entry ledger posting operation.
     */
    public sealed interface PostingOutcome
            permits PostingOutcome.Posted, PostingOutcome.IdempotentReplay, PostingOutcome.Rejected {

        record Posted(UUID entryId, Money amount) implements PostingOutcome {
            public Posted {
                Objects.requireNonNull(entryId, "entryId must not be null");
                Objects.requireNonNull(amount, "amount must not be null");
            }
        }

        record IdempotentReplay(UUID existingEntryId, String idempotencyKey) implements PostingOutcome {
            public IdempotentReplay {
                Objects.requireNonNull(existingEntryId, "existingEntryId must not be null");
                if (idempotencyKey == null || idempotencyKey.isBlank()) {
                    throw new IllegalArgumentException("idempotencyKey must not be blank");
                }
            }
        }

        record Rejected(String reasonCode, String detail) implements PostingOutcome {
            public Rejected {
                if (reasonCode == null || reasonCode.isBlank()) {
                    throw new IllegalArgumentException("reasonCode must not be blank");
                }
                detail = detail != null ? detail : "";
            }
        }
    }

    /**
     * Exhaustive decision returned by idempotency deduplication checks.
     */
    public sealed interface IdempotencyDecision
            permits IdempotencyDecision.NewEntry,
                    IdempotencyDecision.ReplayExisting,
                    IdempotencyDecision.PayloadConflict {

        record NewEntry(String idempotencyKey) implements IdempotencyDecision {
            public NewEntry {
                if (idempotencyKey == null || idempotencyKey.isBlank()) {
                    throw new IllegalArgumentException("idempotencyKey must not be blank");
                }
            }
        }

        record ReplayExisting(LedgerEntry existingEntry) implements IdempotencyDecision {
            public ReplayExisting {
                Objects.requireNonNull(existingEntry, "existingEntry must not be null");
            }
        }

        record PayloadConflict(String idempotencyKey, String reason) implements IdempotencyDecision {
            public PayloadConflict {
                if (idempotencyKey == null || idempotencyKey.isBlank()) {
                    throw new IllegalArgumentException("idempotencyKey must not be blank");
                }
                reason = reason != null ? reason : "payload mismatch";
            }
        }
    }

    /**
     * Exhaustive authorization verdict for multi-tenant & role-based access control.
     */
    public sealed interface AuthorizationDecision
            permits AuthorizationDecision.Allowed, AuthorizationDecision.Denied {

        record Allowed(UUID tenantId, String actorRole) implements AuthorizationDecision {
            public Allowed {
                Objects.requireNonNull(tenantId, "tenantId must not be null");
                if (actorRole == null || actorRole.isBlank()) {
                    throw new IllegalArgumentException("actorRole must not be blank");
                }
            }
        }

        record Denied(String policyCode, String reason) implements AuthorizationDecision {
            public Denied {
                if (policyCode == null || policyCode.isBlank()) {
                    throw new IllegalArgumentException("policyCode must not be blank");
                }
                reason = reason != null ? reason : "access denied";
            }
        }
    }

    /** Exhaustive Java 25 switch with record deconstruction over {@link PostingOutcome}. */
    public static String describePosting(PostingOutcome outcome) {
        Objects.requireNonNull(outcome, "outcome must not be null");
        return switch (outcome) {
            case PostingOutcome.Posted(var entryId, var amount) ->
                    "POSTED:" + entryId + ":" + amount.toCanonicalString();
            case PostingOutcome.IdempotentReplay(var existingEntryId, var key) ->
                    "REPLAY:" + existingEntryId + ":" + key;
            case PostingOutcome.Rejected(var reasonCode, var detail) ->
                    "REJECTED:" + reasonCode + ":" + detail;
        };
    }

    /** Exhaustive Java 25 switch over {@link IdempotencyDecision}. */
    public static boolean shouldPersist(IdempotencyDecision decision) {
        Objects.requireNonNull(decision, "decision must not be null");
        return switch (decision) {
            case IdempotencyDecision.NewEntry ignored -> true;
            case IdempotencyDecision.ReplayExisting ignored -> false;
            case IdempotencyDecision.PayloadConflict(var key, var reason) ->
                    throw new IllegalStateException("Idempotency conflict for key " + key + ": " + reason);
        };
    }

    /** Exhaustive Java 25 switch over {@link AuthorizationDecision}. */
    public static boolean isPermitted(AuthorizationDecision decision) {
        Objects.requireNonNull(decision, "decision must not be null");
        return switch (decision) {
            case AuthorizationDecision.Allowed ignored -> true;
            case AuthorizationDecision.Denied ignored -> false;
        };
    }
}
