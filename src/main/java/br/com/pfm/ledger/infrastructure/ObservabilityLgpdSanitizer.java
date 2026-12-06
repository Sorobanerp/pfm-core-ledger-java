package br.com.pfm.ledger.infrastructure;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * OpenTelemetry W3C Trace Context propagation, Datadog Unified Service Tagging,
 * and LGPD PII sanitizer (CPF, Card PAN, PDF passwords) for structured JSON logs.
 */
public final class ObservabilityLgpdSanitizer {

    public static final String DEFAULT_OTLP_ENDPOINT =
            "https://otel-collector.pfm.internal:4318/v1/traces";
    public static final String SERVICE_NAME = "pfm-core-ledger-java";

    private static final Pattern CPF_PATTERN =
            Pattern.compile("\\b\\d{3}\\.?\\d{3}\\.?\\d{3}-\\d{2}\\b|\\b\\d{11}\\b");
    private static final Pattern CPF_KV_PATTERN =
            Pattern.compile("(?i)(\"?cpf\"?\\s*[:=]\\s*\"?)([^\"\\s,}]+)(\"?)");
    private static final Pattern PAN_PATTERN =
            Pattern.compile("\\b(?:\\d[ -]*?){13,16}\\b");
    private static final Pattern CARD_KV_PATTERN =
            Pattern.compile("(?i)(\"?(?:card_?number|pan)\"?\\s*[:=]\\s*\"?)([^\"\\s,}]+)(\"?)");
    private static final Pattern SECRET_KV_PATTERN =
            Pattern.compile("(?i)(\"?(?:pdf_?password|password|token|access_?token|refresh_?token|secret|api_?key|authorization)\"?\\s*[:=]\\s*\"?)([^\"\\s,}]+)(\"?)");
    private static final Pattern W3C_TRACEPARENT_PATTERN =
            Pattern.compile("^00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}$");

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private ObservabilityLgpdSanitizer() {
    }

    public static String resolveOtlpEndpoint(String configuredEndpoint) {
        if (configuredEndpoint == null || configuredEndpoint.isBlank() || "noop".equalsIgnoreCase(configuredEndpoint.trim())) {
            return "noop";
        }
        String trimmed = configuredEndpoint.trim();
        if (trimmed.endsWith("/v1/traces")) {
            return trimmed;
        }
        int end = trimmed.length();
        while (end > 0 && trimmed.charAt(end - 1) == '/') {
            end--;
        }
        return trimmed.substring(0, end) + "/v1/traces";
    }

    public static String ensureTraceparent(String incoming) {
        if (incoming != null && W3C_TRACEPARENT_PATTERN.matcher(incoming.trim()).matches()) {
            return incoming.trim();
        }
        byte[] traceBytes = new byte[16];
        byte[] spanBytes = new byte[8];
        SECURE_RANDOM.nextBytes(traceBytes);
        SECURE_RANDOM.nextBytes(spanBytes);
        HexFormat hex = HexFormat.of();
        return "00-" + hex.formatHex(traceBytes) + "-" + hex.formatHex(spanBytes) + "-01";
    }

    public static String maskSensitivePii(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String masked = SECRET_KV_PATTERN.matcher(raw).replaceAll("$1[REDACTED]$3");
        masked = CARD_KV_PATTERN.matcher(masked).replaceAll("$1[PAN_MASKED]$3");
        masked = CPF_KV_PATTERN.matcher(masked).replaceAll("$1[CPF_MASKED]$3");
        masked = PAN_PATTERN.matcher(masked).replaceAll("[PAN_MASKED]");
        masked = CPF_PATTERN.matcher(masked).replaceAll("[CPF_MASKED]");
        return masked;
    }

    public static String formatStructuredJsonLog(String level, String message, String traceparent) {
        return formatStructuredJsonLog(level, message, traceparent, null);
    }

    public static String formatStructuredJsonLog(
            String level, String message, String traceparent, String tenantId) {
        String validTraceparent = ensureTraceparent(traceparent);
        String[] parts = validTraceparent.split("-");
        String traceId = parts[1];
        String spanId = parts[2];
        String safeLevel = (level == null || level.isBlank()) ? "INFO" : level.trim().toUpperCase();
        String service = firstNonBlank(System.getenv("DD_SERVICE"), SERVICE_NAME);
        String env = firstNonBlank(System.getenv("DD_ENV"), System.getenv("APP_ENV"), "production");
        String version = firstNonBlank(System.getenv("DD_VERSION"), "0.1.0");
        String resolvedTenant = firstNonBlank(
                tenantId,
                org.slf4j.MDC.get(TraceContext.MDC_TENANT_ID),
                TenantContextHolder.getTenantId().map(java.util.UUID::toString).orElse(""));
        String sanitizedMessage = maskSensitivePii(message)
                .replace("\\", "\\\\")
                .replace("\"", "\\\"");

        return String.format(
                "{\"level\":\"%s\",\"service\":\"%s\",\"env\":\"%s\",\"version\":\"%s\","
                        + "\"tenant_id\":\"%s\",\"trace_id\":\"%s\",\"span_id\":\"%s\","
                        + "\"dd.service\":\"%s\",\"dd.env\":\"%s\",\"dd.version\":\"%s\","
                        + "\"dd.trace_id\":\"%s\",\"dd.span_id\":\"%s\",\"traceparent\":\"%s\",\"message\":\"%s\"}",
                safeLevel, service, env, version,
                resolvedTenant, traceId, spanId,
                service, env, version,
                traceId, spanId, validTraceparent, sanitizedMessage);
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return "";
    }
}
