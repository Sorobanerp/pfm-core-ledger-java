package br.com.pfm.ledger.infrastructure;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.slf4j.MDC;

/**
 * Zero-Trust Multitenancy & Actor Context Holder using Java 25 LTS {@link ScopedValue} (ADR-006 / RN05).
 * Enforces strict UUID validation, denies mid-scope cross-tenant overwrites and platform-admin privilege
 * escalation, and guarantees deterministic MDC restoration in {@code finally} blocks across Virtual Threads.
 */
public final class TenantContextHolder {

    public static final ScopedValue<UUID> CURRENT_TENANT = ScopedValue.newInstance();
    public static final ScopedValue<Boolean> IS_PLATFORM_ADMIN = ScopedValue.newInstance();
    public static final ScopedValue<AuthenticatedActorContext> CURRENT_ACTOR = ScopedValue.newInstance();

    private TenantContextHolder() {
    }

    public static UUID parseValidTenantUuid(String rawTenantId) {
        if (rawTenantId == null || rawTenantId.isBlank()) {
            throw new IllegalArgumentException("tenant_id must not be null or blank");
        }
        return UUID.fromString(rawTenantId.trim());
    }

    private static void guardNoCrossTenantOverwrite(UUID tenantId) {
        if (CURRENT_TENANT.isBound()) {
            UUID bound = CURRENT_TENANT.get();
            if (bound != null && !bound.equals(tenantId)) {
                throw new IllegalStateException(
                        "Cross-tenant context overwrite denied: bound tenant differs from requested tenant"
                );
            }
        }
        if (CURRENT_ACTOR.isBound()) {
            AuthenticatedActorContext boundActor = CURRENT_ACTOR.get();
            if (boundActor != null && boundActor.tenantId() != null && !boundActor.tenantId().equals(tenantId)) {
                throw new IllegalStateException(
                        "Cross-tenant actor context overwrite denied: bound actor tenant differs from requested tenant"
                );
            }
        }
    }

    private static void guardNoPrivilegeEscalation(boolean requestedPlatformAdmin) {
        if (requestedPlatformAdmin && CURRENT_ACTOR.isBound()) {
            AuthenticatedActorContext bound = CURRENT_ACTOR.get();
            if (bound != null && !bound.platformAdmin()) {
                throw new IllegalStateException("Privilege escalation to platformAdmin denied within non-admin scope");
            }
        }
        if (requestedPlatformAdmin && CURRENT_TENANT.isBound() && !isPlatformAdmin()) {
            throw new IllegalStateException("Privilege escalation to platformAdmin denied within tenant-bound scope");
        }
    }

    public static Optional<AuthenticatedActorContext> getActorContext() {
        if (CURRENT_ACTOR.isBound()) {
            return Optional.ofNullable(CURRENT_ACTOR.get());
        }
        return Optional.empty();
    }

    /** Alias for {@link #getActorContext()} returning the immutable verified actor in the active ScopedValue scope. */
    public static Optional<AuthenticatedActorContext> currentActor() {
        return getActorContext();
    }

    public static AuthenticatedActorContext requireActorContext() {
        return getActorContext()
                .orElseThrow(() -> new IllegalStateException("No AuthenticatedActorContext bound to current Java 25 ScopedValue scope"));
    }

    public static boolean isPlatformAdmin() {
        if (CURRENT_ACTOR.isBound() && CURRENT_ACTOR.get() != null) {
            return CURRENT_ACTOR.get().platformAdmin();
        }
        return IS_PLATFORM_ADMIN.isBound() && Boolean.TRUE.equals(IS_PLATFORM_ADMIN.get());
    }

    public static Optional<UUID> getTenantId() {
        if (CURRENT_TENANT.isBound() && CURRENT_TENANT.get() != null) {
            return Optional.of(CURRENT_TENANT.get());
        }
        if (CURRENT_ACTOR.isBound() && CURRENT_ACTOR.get() != null) {
            return Optional.ofNullable(CURRENT_ACTOR.get().tenantId());
        }
        return Optional.empty();
    }

    public static UUID requireTenantId() {
        return getTenantId()
                .orElseThrow(() -> new IllegalStateException("No tenant_id bound to current Java 25 ScopedValue context"));
    }

    public static void runWithActor(AuthenticatedActorContext actor, Runnable action) {
        Objects.requireNonNull(actor, "actor must not be null");
        Objects.requireNonNull(action, "action must not be null");
        guardNoPrivilegeEscalation(actor.platformAdmin());
        if (actor.tenantId() != null) {
            guardNoCrossTenantOverwrite(actor.tenantId());
        }
        String previous = MDC.get(TraceContext.MDC_TENANT_ID);
        if (actor.tenantId() != null) {
            MDC.put(TraceContext.MDC_TENANT_ID, actor.tenantId().toString());
        }
        try {
            ScopedValue.Carrier carrier = ScopedValue.where(CURRENT_ACTOR, actor)
                    .where(IS_PLATFORM_ADMIN, actor.platformAdmin());
            if (actor.tenantId() != null) {
                carrier = carrier.where(CURRENT_TENANT, actor.tenantId());
            }
            carrier.run(action);
        } finally {
            TraceContext.restore(TraceContext.MDC_TENANT_ID, previous);
        }
    }

    public static <T> T callWithActor(AuthenticatedActorContext actor, Callable<T> callable) throws Exception {
        Objects.requireNonNull(actor, "actor must not be null");
        Objects.requireNonNull(callable, "callable must not be null");
        guardNoPrivilegeEscalation(actor.platformAdmin());
        if (actor.tenantId() != null) {
            guardNoCrossTenantOverwrite(actor.tenantId());
        }
        String previous = MDC.get(TraceContext.MDC_TENANT_ID);
        if (actor.tenantId() != null) {
            MDC.put(TraceContext.MDC_TENANT_ID, actor.tenantId().toString());
        }
        try {
            ScopedValue.Carrier carrier = ScopedValue.where(CURRENT_ACTOR, actor)
                    .where(IS_PLATFORM_ADMIN, actor.platformAdmin());
            if (actor.tenantId() != null) {
                carrier = carrier.where(CURRENT_TENANT, actor.tenantId());
            }
            return carrier.call(callable::call);
        } finally {
            TraceContext.restore(TraceContext.MDC_TENANT_ID, previous);
        }
    }

    public static void runWithTenant(UUID tenantId, Runnable action) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(action, "action must not be null");
        guardNoCrossTenantOverwrite(tenantId);
        String previous = MDC.get(TraceContext.MDC_TENANT_ID);
        MDC.put(TraceContext.MDC_TENANT_ID, tenantId.toString());
        try {
            ScopedValue.where(CURRENT_TENANT, tenantId).run(action);
        } finally {
            TraceContext.restore(TraceContext.MDC_TENANT_ID, previous);
        }
    }

    public static <T> T callWithTenant(UUID tenantId, Callable<T> callable) throws Exception {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(callable, "callable must not be null");
        guardNoCrossTenantOverwrite(tenantId);
        String previous = MDC.get(TraceContext.MDC_TENANT_ID);
        MDC.put(TraceContext.MDC_TENANT_ID, tenantId.toString());
        try {
            return ScopedValue.where(CURRENT_TENANT, tenantId).call(callable::call);
        } finally {
            TraceContext.restore(TraceContext.MDC_TENANT_ID, previous);
        }
    }

    public static void runAsPlatformAdmin(Runnable action) {
        Objects.requireNonNull(action, "action must not be null");
        guardNoPrivilegeEscalation(true);
        ScopedValue.where(IS_PLATFORM_ADMIN, true).run(action);
    }

    public static <T> T callAsPlatformAdmin(Callable<T> callable) throws Exception {
        Objects.requireNonNull(callable, "callable must not be null");
        guardNoPrivilegeEscalation(true);
        return ScopedValue.where(IS_PLATFORM_ADMIN, true).call(callable::call);
    }
}
