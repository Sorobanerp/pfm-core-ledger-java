package br.com.pfm.ledger.infrastructure;

import java.util.Objects;
import org.slf4j.MDC;

/**
 * W3C Trace Context bound to SLF4J MDC ({@code trace_id}, {@code span_id}, {@code traceparent}),
 * so every structured JSON log line carries correlation ids (US-OBS-01).
 */
public final class TraceContext {

    public static final String MDC_TRACE_ID = "trace_id";
    public static final String MDC_SPAN_ID = "span_id";
    public static final String MDC_TRACEPARENT = "traceparent";
    public static final String MDC_TENANT_ID = "tenant_id";

    private TraceContext() {
    }

    /** Binds the (validated or freshly generated) traceparent to MDC; close restores previous values. */
    public static Scope bind(String incomingTraceparent) {
        String traceparent = ObservabilityLgpdSanitizer.ensureTraceparent(incomingTraceparent);
        String[] parts = traceparent.split("-");
        Scope scope = new Scope(MDC.get(MDC_TRACE_ID), MDC.get(MDC_SPAN_ID), MDC.get(MDC_TRACEPARENT));
        MDC.put(MDC_TRACE_ID, parts[1]);
        MDC.put(MDC_SPAN_ID, parts[2]);
        MDC.put(MDC_TRACEPARENT, traceparent);
        return scope;
    }

    /** Current traceparent (MDC), or a new valid one when none is bound. */
    public static String currentTraceparent() {
        return ObservabilityLgpdSanitizer.ensureTraceparent(MDC.get(MDC_TRACEPARENT));
    }

    public static final class Scope implements AutoCloseable {
        private final String traceId;
        private final String spanId;
        private final String traceparent;

        private Scope(String traceId, String spanId, String traceparent) {
            this.traceId = traceId;
            this.spanId = spanId;
            this.traceparent = traceparent;
        }

        @Override
        public void close() {
            restore(MDC_TRACE_ID, traceId);
            restore(MDC_SPAN_ID, spanId);
            restore(MDC_TRACEPARENT, traceparent);
        }
    }

    static void restore(String key, String previous) {
        Objects.requireNonNull(key);
        if (previous == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, previous);
        }
    }
}
