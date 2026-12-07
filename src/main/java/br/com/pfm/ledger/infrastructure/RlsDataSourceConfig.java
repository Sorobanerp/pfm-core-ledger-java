package br.com.pfm.ledger.infrastructure;

import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Infrastructure configuration wiring PostgreSQL RLS JDBC Interceptor, lazy HikariCP pool
 * binding ({@code spring.datasource.hikari.*} so Flyway executes before first connection),
 * Micrometer pool telemetry, and TransactionManager.
 */
@Configuration
public class RlsDataSourceConfig {

    @Bean
    @Primary
    public DataSource dataSource(
            DataSourceProperties properties,
            Environment environment,
            ObjectProvider<MeterRegistry> meterRegistryProvider
    ) {
        HikariDataSource hikariDataSource = properties
                .initializeDataSourceBuilder()
                .type(HikariDataSource.class)
                .build();
        Binder.get(environment).bind("spring.datasource.hikari", Bindable.ofInstance(hikariDataSource));
        if (hikariDataSource.getPoolName() == null) {
            hikariDataSource.setPoolName("pfm-ledger-hikari");
        }
        MeterRegistry registry = meterRegistryProvider.getIfAvailable();
        if (registry != null && hikariDataSource.getMetricRegistry() == null) {
            hikariDataSource.setMetricRegistry(registry);
        }
        return RlsTenantJdbcInterceptor.wrapDataSource(hikariDataSource);
    }

    @Bean
    @Primary
    public PlatformTransactionManager transactionManager(DataSource dataSource) {
        return RlsTenantJdbcInterceptor.createRlsTransactionManager(dataSource);
    }
}
