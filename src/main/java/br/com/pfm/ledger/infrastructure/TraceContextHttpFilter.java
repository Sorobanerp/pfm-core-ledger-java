package br.com.pfm.ledger.infrastructure;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Extracts W3C {@code traceparent} from HTTP requests into MDC (generates one when absent/invalid). */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class TraceContextHttpFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try (TraceContext.Scope ignored = TraceContext.bind(request.getHeader("traceparent"))) {
            response.setHeader("traceparent", TraceContext.currentTraceparent());
            chain.doFilter(request, response);
        }
    }
}
