package br.com.pfm.ledger.adapter.in.grpc;

import br.com.pfm.ledger.infrastructure.TraceContext;
import io.grpc.ForwardingServerCallListener.SimpleForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;

/** Extracts W3C {@code traceparent} gRPC metadata and binds trace_id/span_id to MDC for every listener callback. */
public class TraceContextServerInterceptor implements ServerInterceptor {

    static final Metadata.Key<String> TRACEPARENT_KEY =
            Metadata.Key.of("traceparent", Metadata.ASCII_STRING_MARSHALLER);

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
            ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        final String traceparent = headers.get(TRACEPARENT_KEY);
        // normalise once so every callback of this call shares the same ids
        final String normalised;
        try (TraceContext.Scope ignored = TraceContext.bind(traceparent)) {
            normalised = TraceContext.currentTraceparent();
        }
        ServerCall.Listener<ReqT> delegate;
        try (TraceContext.Scope ignored = TraceContext.bind(normalised)) {
            delegate = next.startCall(call, headers);
        }
        return new SimpleForwardingServerCallListener<>(delegate) {
            @Override
            public void onMessage(ReqT message) {
                try (TraceContext.Scope ignored = TraceContext.bind(normalised)) {
                    super.onMessage(message);
                }
            }

            @Override
            public void onHalfClose() {
                try (TraceContext.Scope ignored = TraceContext.bind(normalised)) {
                    super.onHalfClose();
                }
            }

            @Override
            public void onCancel() {
                try (TraceContext.Scope ignored = TraceContext.bind(normalised)) {
                    super.onCancel();
                }
            }

            @Override
            public void onComplete() {
                try (TraceContext.Scope ignored = TraceContext.bind(normalised)) {
                    super.onComplete();
                }
            }

            @Override
            public void onReady() {
                try (TraceContext.Scope ignored = TraceContext.bind(normalised)) {
                    super.onReady();
                }
            }
        };
    }
}
