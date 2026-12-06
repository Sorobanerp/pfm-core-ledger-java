package br.com.pfm.ledger.infrastructure;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.slf4j.MDC;

/**
 * Zero-Trust Multitenancy Context Holder using Java 25 LTS {@link ScopedValue} (ADR-006 / RN05).
 * Enforces strict UUID validation, denies mid-request cross-tenant overwrites, and guarantees
 * deterministic MDC restoration in {@code finally} blocks across Virtual Threads.
 */
public final class TenantContextHolder {

    public static final ScopedValue<UUID> CURRENT_TENANT = ScopedValue.newInstance();
    public static final ScopedValue<Boolean> IS_PLATFORM_ADMIN = ScopedValue.newInstance();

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
    }

    public static boolean isPlatformAdmin() {
        return IS_PLATFORM_ADMIN.isBound() && Boolean.TRUE.equals(IS_PLATFORM_ADMIN.get());
    }

    public static Optional<UUID> getTenantId() {
        if (CURRENT_TENANT.isBound()) {
            return Optional.ofNullable(CURRENT_TENANT.get());
        }
        return Optional.empty();
    }

    public static UUID requireTenantId() {
        return getTenantId()
                .orElseThrow(() -> new IllegalStateException("No tenant_id bound to current Java 25 ScopedValue context"));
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
        ScopedValue.where(IS_PLATFORM_ADMIN, true).run(action);
    }

    public static <T> T callAsPlatformAdmin(Callable<T> callable) throws Exception {
        Objects.requireNonNull(callable, "callable must not be null");
        return ScopedValue.where(IS_PLATFORM_ADMIN, true).call(callable::call);
    }
}
