package br.com.pfm.ledger.infrastructure;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * JDBC & Transaction Interceptor that enforces PostgreSQL Row-Level Security (RLS) with zero
 * redundant round-trips inside active transactions.
 *
 * <p>Combines {@code app.current_tenant_id} and {@code app.is_platform_admin} into a single
 * transaction-local {@code SELECT set_config(...)} round-trip and binds a marker in
 * {@link TransactionSynchronizationManager} so subsequent repository calls in the same transaction
 * skip duplicate {@code set_config} execution.</p>
 */
public final class RlsTenantJdbcInterceptor {

    private static final String COMBINED_SET_CONFIG_SQL =
            "SELECT set_config('app.current_tenant_id', ?, true), set_config('app.is_platform_admin', ?, true)";

    private static final Object RLS_TX_CONTEXT_KEY = new Object();
    private static final Object RLS_TX_BEGINNING_KEY = new Object();

    private RlsTenantJdbcInterceptor() {
    }

    public static void applyTenantSessionContext(Connection connection) throws SQLException {
        String sanitizedTenant = currentSanitizedTenant();
        String isAdmin = TenantContextHolder.isPlatformAdmin() ? "true" : "false";
        applySessionContext(connection, sanitizedTenant, isAdmin, false);
    }

    /**
     * Ensures the current PostgreSQL transaction has RLS session GUCs configured once.
     * When an active Spring transaction already has the exact same {@code (tenantId, isPlatformAdmin)}
     * applied, this method is a zero-SQL no-op.
     */
    public static void ensureTransactionRlsContext(JdbcTemplate jdbcTemplate) {
        ensureTransactionRlsContext(jdbcTemplate, currentSanitizedTenant(), TenantContextHolder.isPlatformAdmin());
    }

    /**
     * Ensures RLS session GUCs for an explicit tenant/admin pair (e.g., audit log or tenant bootstrap).
     */
    public static void ensureTransactionRlsContext(
            JdbcTemplate jdbcTemplate,
            UUID explicitTenantId,
            boolean isPlatformAdmin
    ) {
        String sanitizedTenant = explicitTenantId != null
                ? UUID.fromString(explicitTenantId.toString()).toString()
                : "";
        ensureTransactionRlsContext(jdbcTemplate, sanitizedTenant, isPlatformAdmin);
    }

    private static void ensureTransactionRlsContext(
            JdbcTemplate jdbcTemplate,
            String sanitizedTenant,
            boolean isPlatformAdmin
    ) {
        String isAdmin = isPlatformAdmin ? "true" : "false";
        String token = sanitizedTenant + ":" + isAdmin;
        boolean txActive = TransactionSynchronizationManager.isActualTransactionActive();
        if (txActive && token.equals(TransactionSynchronizationManager.getResource(RLS_TX_CONTEXT_KEY))) {
            return;
        }
        jdbcTemplate.query(
                COMBINED_SET_CONFIG_SQL,
                rs -> null,
                sanitizedTenant,
                isAdmin
        );
        if (txActive) {
            bindTxContextMarker(token);
        }
    }

    private static void applySessionContext(
            Connection connection,
            String sanitizedTenant,
            String isAdmin,
            boolean bindMarker
    ) throws SQLException {
        try (PreparedStatement stmt = connection.prepareStatement(COMBINED_SET_CONFIG_SQL)) {
            stmt.setString(1, sanitizedTenant);
            stmt.setString(2, isAdmin);
            stmt.execute();
        }
        if (bindMarker || TransactionSynchronizationManager.isActualTransactionActive()) {
            bindTxContextMarker(sanitizedTenant + ":" + isAdmin);
        }
    }

    private static String currentSanitizedTenant() {
        Optional<UUID> tenantIdOpt = TenantContextHolder.getTenantId();
        return tenantIdOpt
                .map(uuid -> UUID.fromString(uuid.toString()).toString())
                .orElse("");
    }

    private static void bindTxContextMarker(String token) {
        if (TransactionSynchronizationManager.hasResource(RLS_TX_CONTEXT_KEY)) {
            TransactionSynchronizationManager.unbindResource(RLS_TX_CONTEXT_KEY);
        }
        TransactionSynchronizationManager.bindResource(RLS_TX_CONTEXT_KEY, token);
    }

    private static void clearTxContextMarker() {
        if (TransactionSynchronizationManager.hasResource(RLS_TX_CONTEXT_KEY)) {
            TransactionSynchronizationManager.unbindResource(RLS_TX_CONTEXT_KEY);
        }
    }

    /**
     * Wraps a {@link DataSource} so acquired connections automatically configure
     * {@code app.current_tenant_id} and {@code app.is_platform_admin} from {@link TenantContextHolder},
     * skipping redundant execution when a Spring-managed transaction is beginning or already has
     * the exact same context applied.
     */
    public static DataSource wrapDataSource(DataSource targetDataSource) {
        return new DelegatingDataSource(targetDataSource) {
            @Override
            public Connection getConnection() throws SQLException {
                Connection conn = obtainTargetDataSource().getConnection();
                if (!shouldSkipConnectionSetup()) {
                    applyTenantSessionContext(conn);
                }
                return conn;
            }

            @Override
            public Connection getConnection(String username, String password) throws SQLException {
                Connection conn = obtainTargetDataSource().getConnection(username, password);
                if (!shouldSkipConnectionSetup()) {
                    applyTenantSessionContext(conn);
                }
                return conn;
            }
        };
    }

    private static boolean shouldSkipConnectionSetup() {
        if (TransactionSynchronizationManager.hasResource(RLS_TX_BEGINNING_KEY)) {
            return true;
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            return false;
        }
        String expected = currentSanitizedTenant() + ":" + (TenantContextHolder.isPlatformAdmin() ? "true" : "false");
        return expected.equals(TransactionSynchronizationManager.getResource(RLS_TX_CONTEXT_KEY));
    }

    /**
     * Creates a {@link DataSourceTransactionManager} that executes the combined
     * {@code set_config} once inside {@code prepareTransactionalConnection} at the start of every
     * local database transaction and clears the synchronization marker on completion.
     */
    public static DataSourceTransactionManager createRlsTransactionManager(DataSource dataSource) {
        return new DataSourceTransactionManager(dataSource) {
            @Override
            protected void doBegin(Object transaction, TransactionDefinition definition) {
                boolean boundHere = false;
                if (!TransactionSynchronizationManager.hasResource(RLS_TX_BEGINNING_KEY)) {
                    TransactionSynchronizationManager.bindResource(RLS_TX_BEGINNING_KEY, Boolean.TRUE);
                    boundHere = true;
                }
                try {
                    super.doBegin(transaction, definition);
                } finally {
                    if (boundHere && TransactionSynchronizationManager.hasResource(RLS_TX_BEGINNING_KEY)) {
                        TransactionSynchronizationManager.unbindResource(RLS_TX_BEGINNING_KEY);
                    }
                }
            }

            @Override
            protected void prepareTransactionalConnection(Connection con, TransactionDefinition definition)
                    throws SQLException {
                super.prepareTransactionalConnection(con, definition);
                String sanitizedTenant = currentSanitizedTenant();
                String isAdmin = TenantContextHolder.isPlatformAdmin() ? "true" : "false";
                applySessionContext(con, sanitizedTenant, isAdmin, true);
            }

            @Override
            protected void doCleanupAfterCompletion(Object transaction) {
                try {
                    super.doCleanupAfterCompletion(transaction);
                } finally {
                    clearTxContextMarker();
                }
            }
        };
    }
}
