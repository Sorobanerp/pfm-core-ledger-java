package br.com.pfm.ledger.infrastructure;

import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporterBuilder;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Configures the OpenTelemetry OTLP/HTTP Span Exporter to send traces directly over HTTPS to
 * Grafana Cloud Tempo using {@code OTEL_EXPORTER_OTLP_ENDPOINT} and {@code OTEL_EXPORTER_OTLP_HEADERS}
 * (decoding URL-encoded Basic Auth headers automatically).
 */
@Configuration
public class OtlpGrafanaTracingConfig {

    @Bean
    public OtlpHttpSpanExporter otlpHttpSpanExporter(
            @Value("${OTEL_EXPORTER_OTLP_ENDPOINT:http://127.0.0.1:4318}") String rawEndpoint,
            @Value("${OTEL_EXPORTER_OTLP_HEADERS:}") String rawHeaders
    ) {
        String ep = rawEndpoint == null ? "http://127.0.0.1:4318" : rawEndpoint.trim();
        while (ep.endsWith("/")) {
            ep = ep.substring(0, ep.length() - 1);
        }
        if (!ep.endsWith("/v1/traces")) {
            ep = ep + "/v1/traces";
        }

        OtlpHttpSpanExporterBuilder builder = OtlpHttpSpanExporter.builder().setEndpoint(ep);
        if (rawHeaders != null && !rawHeaders.isBlank()) {
            for (String part : rawHeaders.split(",")) {
                int idx = part.indexOf('=');
                if (idx <= 0) {
                    continue;
                }
                String key = part.substring(0, idx).trim();
                String val = URLDecoder.decode(part.substring(idx + 1).trim(), StandardCharsets.UTF_8);
                if (!key.isEmpty() && !val.isEmpty()) {
                    builder.addHeader(key, val);
                }
            }
        }
        return builder.build();
    }
}
