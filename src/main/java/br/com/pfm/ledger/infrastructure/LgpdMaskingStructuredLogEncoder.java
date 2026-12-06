package br.com.pfm.ledger.infrastructure;

import ch.qos.logback.classic.spi.ILoggingEvent;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.boot.logging.logback.StructuredLogEncoder;

/**
 * Custom Logback JSON encoder extending Spring Boot's {@link StructuredLogEncoder}
 * to emit Datadog Unified Service Tagging fields ({@code service}, {@code env}, {@code version},
 * {@code tenant_id}, {@code trace_id}, {@code span_id}) and automatically mask LGPD PII and
 * sensitive fields (password, pdf_password, token, authorization, cpf, card_number, secret)
 * before writing to stdout.
 */
public class LgpdMaskingStructuredLogEncoder extends StructuredLogEncoder {

    @Override
    public byte[] encode(ILoggingEvent event) {
        byte[] rawBytes = super.encode(event);
        if (rawBytes == null || rawBytes.length == 0) {
            return rawBytes;
        }
        String rawJson = new String(rawBytes, StandardCharsets.UTF_8);
        String enriched = enrichUnifiedServiceTags(rawJson, event);
        String sanitized = ObservabilityLgpdSanitizer.maskSensitivePii(enriched);
        return sanitized.getBytes(StandardCharsets.UTF_8);
    }

    private static String enrichUnifiedServiceTags(String rawJson, ILoggingEvent event) {
        String trimmed = rawJson.trim();
        if (!trimmed.endsWith("}")) {
            return rawJson;
        }
        Map<String, String> mdc = event != null && event.getMDCPropertyMap() != null
                ? event.getMDCPropertyMap()
                : Map.of();
        String service = firstNonBlank(System.getenv("DD_SERVICE"), ObservabilityLgpdSanitizer.SERVICE_NAME);
        String env = firstNonBlank(System.getenv("DD_ENV"), System.getenv("APP_ENV"), "local");
        String version = firstNonBlank(System.getenv("DD_VERSION"), "0.1.0");
        String tenantId = firstNonBlank(mdc.get(TraceContext.MDC_TENANT_ID), "");
        String traceparent = ObservabilityLgpdSanitizer.ensureTraceparent(mdc.get(TraceContext.MDC_TRACEPARENT));
        String[] parts = traceparent.split("-");
        String traceId = firstNonBlank(mdc.get(TraceContext.MDC_TRACE_ID), parts[1]);
        String spanId = firstNonBlank(mdc.get(TraceContext.MDC_SPAN_ID), parts[2]);

        StringBuilder extra = new StringBuilder();
        if (!trimmed.contains("\"env\":")) {
            extra.append(",\"env\":\"").append(escapeJson(env)).append("\"");
        }
        if (!trimmed.contains("\"version\":")) {
            extra.append(",\"version\":\"").append(escapeJson(version)).append("\"");
        }
        if (!trimmed.contains("\"dd.service\":")) {
            extra.append(",\"dd.service\":\"").append(escapeJson(service)).append("\"");
        }
        if (!trimmed.contains("\"dd.env\":")) {
            extra.append(",\"dd.env\":\"").append(escapeJson(env)).append("\"");
        }
        if (!trimmed.contains("\"dd.version\":")) {
            extra.append(",\"dd.version\":\"").append(escapeJson(version)).append("\"");
        }
        if (!trimmed.contains("\"tenant_id\":")) {
            extra.append(",\"tenant_id\":\"").append(escapeJson(tenantId)).append("\"");
        }
        if (!trimmed.contains("\"trace_id\":")) {
            extra.append(",\"trace_id\":\"").append(escapeJson(traceId)).append("\"");
        }
        if (!trimmed.contains("\"span_id\":")) {
            extra.append(",\"span_id\":\"").append(escapeJson(spanId)).append("\"");
        }
        if (!trimmed.contains("\"dd.trace_id\":")) {
            extra.append(",\"dd.trace_id\":\"").append(escapeJson(traceId)).append("\"");
        }
        if (!trimmed.contains("\"dd.span_id\":")) {
            extra.append(",\"dd.span_id\":\"").append(escapeJson(spanId)).append("\"");
        }
        if (!trimmed.contains("\"traceparent\":")) {
            extra.append(",\"traceparent\":\"").append(escapeJson(traceparent)).append("\"");
        }
        return trimmed.substring(0, trimmed.length() - 1) + extra + "}\n";
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return "";
    }

    private static String escapeJson(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
