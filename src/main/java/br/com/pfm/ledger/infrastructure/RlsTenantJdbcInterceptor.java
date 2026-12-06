package br.com.pfm.ledger.infrastructure;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.transaction.TransactionDefinition;

/**
 * JDBC & Transaction Interceptor that enforces PostgreSQL Row-Level Security (RLS) on every connection/transaction.
 * Executes {@code SET LOCAL app.current_tenant_id = '<uuid>'} (or resets to empty string when unbound)
 * before any SQL statement executes in the transaction.
 */
public final class RlsTenantJdbcInterceptor {

    private RlsTenantJdbcInterceptor() {
    }

    public static void applyTenantSessionContext(Connection connection) throws SQLException {
        Optional<UUID> tenantIdOpt = TenantContextHolder.getTenantId();
        boolean isPlatformAdmin = TenantContextHolder.isPlatformAdmin();
        String sanitizedTenant = tenantIdOpt
                .map(uuid -> UUID.fromString(uuid.toString()).toString())
                .orElse("");
        try (PreparedStatement tenantStmt = connection.prepareStatement("SELECT set_config('app.current_tenant_id', ?, true)")) {
            tenantStmt.setString(1, sanitizedTenant);
            tenantStmt.execute();
        }
        try (PreparedStatement adminStmt = connection.prepareStatement("SELECT set_config('app.is_platform_admin', ?, true)")) {
            adminStmt.setString(1, isPlatformAdmin ? "true" : "false");
            adminStmt.execute();
        }
    }

    /**
     * Wraps a {@link DataSource} so every acquired connection automatically
     * configures {@code app.current_tenant_id} from {@link TenantContextHolder}.
     */
    public static DataSource wrapDataSource(DataSource targetDataSource) {
        return new DelegatingDataSource(targetDataSource) {
            @Override
            public Connection getConnection() throws SQLException {
                Connection conn = obtainTargetDataSource().getConnection();
                applyTenantSessionContext(conn);
                return conn;
            }

            @Override
            public Connection getConnection(String username, String password) throws SQLException {
                Connection conn = obtainTargetDataSource().getConnection(username, password);
                applyTenantSessionContext(conn);
                return conn;
            }
        };
    }

    /**
     * Creates a {@link DataSourceTransactionManager} that executes {@code SET LOCAL app.current_tenant_id = '<uuid>'}
     * inside {@code prepareTransactionalConnection} at the beginning of every local database transaction.
     */
    public static DataSourceTransactionManager createRlsTransactionManager(DataSource dataSource) {
        return new DataSourceTransactionManager(dataSource) {
            @Override
            protected void prepareTransactionalConnection(Connection con, TransactionDefinition definition)
                    throws SQLException {
                super.prepareTransactionalConnection(con, definition);
                applyTenantSessionContext(con);
            }
        };
    }
}
