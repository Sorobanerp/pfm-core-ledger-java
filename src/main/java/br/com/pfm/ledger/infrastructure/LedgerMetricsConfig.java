package br.com.pfm.ledger.infrastructure;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers domain-level Micrometer / OpenTelemetry latency meters exported over OTLP
 * (Zero CloudWatch Logs, Zero PII tags — LGPD compliant).
 */
@Configuration
public class LedgerMetricsConfig {

    @Bean
    public Timer ledgerPostingTimer(MeterRegistry meterRegistry) {
        return Timer.builder("pfm.ledger.posting.duration")
                .description("Latency of double-entry ledger postings under PostgreSQL RLS")
                .publishPercentiles(0.50, 0.95, 0.99)
                .register(meterRegistry);
    }

    @Bean
    public Timer ledgerKeysetQueryTimer(MeterRegistry meterRegistry) {
        return Timer.builder("pfm.ledger.query.keyset.duration")
                .description("Latency of CQRS keyset-paginated ledger statement queries")
                .publishPercentiles(0.50, 0.95, 0.99)
                .register(meterRegistry);
    }
}
