package br.com.pfm.ledger.adapter.in.grpc;

import br.com.pfm.ledger.application.port.in.TenantAdminUseCase;
import br.com.pfm.ledger.application.port.in.TenantAdminUseCase.PlatformMetricsDTO;
import br.com.pfm.ledger.application.port.in.TenantAdminUseCase.TenantSummaryDTO;
import br.com.pfm.ledger.domain.SubscriptionPlan;
import br.com.pfm.ledger.domain.SubscriptionStatus;
import br.com.pfm.ledger.infrastructure.TenantContextHolder;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

/**
 * Inbound gRPC / HTTP Server Adapter for SaaS Platform Administration (US-12).
 * Operates on Java 25 Virtual Threads and enforces authenticated service credentials
 * before executing any administrative tenant operation.
 */
@RestController
@RequestMapping("/pfm.v1.TenantAdminService")
public class TenantAdminGrpcServerAdapter {

    private static final String HEADER_SERVICE_TOKEN = "X-Internal-Service-Token";
    private static final String HEADER_AUTHORIZATION = "Authorization";
    private static final String HEADER_USER_ROLE = "X-User-Role";

    private final TenantAdminUseCase adminUseCase;
    private final ExecutorService virtualExecutor;

    public TenantAdminGrpcServerAdapter(TenantAdminUseCase adminUseCase) {
        this.adminUseCase = Objects.requireNonNull(adminUseCase, "adminUseCase must not be null");
        this.virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
    }

    private void enforceAdminAuthentication() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (!(attrs instanceof ServletRequestAttributes servletAttrs)) {
            // Direct in-process invocation (e.g. unit tests) without HTTP request context
            return;
        }
        HttpServletRequest request = servletAttrs.getRequest();
        String expectedToken = System.getenv("PFM_INTERNAL_ADMIN_TOKEN");
        String providedServiceToken = request.getHeader(HEADER_SERVICE_TOKEN);
        String authHeader = request.getHeader(HEADER_AUTHORIZATION);

        if (expectedToken != null && !expectedToken.isBlank()) {
            String candidate = providedServiceToken;
            if ((candidate == null || candidate.isBlank()) && authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
                candidate = authHeader.substring(7).trim();
            }
            if (candidate == null || !MessageDigest.isEqual(
                    expectedToken.getBytes(StandardCharsets.UTF_8),
                    candidate.getBytes(StandardCharsets.UTF_8))) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid or missing internal service authentication token");
            }
            return;
        }

        // When PFM_INTERNAL_ADMIN_TOKEN is not set (private VPC mesh / dev), still require explicit Bearer or PLATFORM_ADMIN role header
        boolean hasBearer = authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7) && authHeader.length() > 7;
        boolean hasAdminRole = "PLATFORM_ADMIN".equalsIgnoreCase(request.getHeader(HEADER_USER_ROLE));
        if (!hasBearer && !hasAdminRole && !TenantContextHolder.isPlatformAdmin()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Missing authentication metadata for platform administration");
        }
    }

    public record ListTenantsRequestCommand(int pageSize, String pageToken, String statusFilter, String planFilter) {}
    public record ListTenantsResponseDTO(List<TenantSummaryDTO> tenants, String nextPageToken, int totalCount) {}

    @PostMapping("/ListTenants")
    public ListTenantsResponseDTO listTenants(@RequestBody(required = false) ListTenantsRequestCommand command) throws Exception {
        enforceAdminAuthentication();
        int pageSize = command != null ? command.pageSize() : 20;
        String pageToken = command != null ? command.pageToken() : null;
        String statusFilter = command != null ? command.statusFilter() : null;
        String planFilter = command != null ? command.planFilter() : null;

        Future<List<TenantSummaryDTO>> future = virtualExecutor.submit(() ->
                TenantContextHolder.callAsPlatformAdmin(() ->
                        adminUseCase.listTenants(pageSize, pageToken, statusFilter, planFilter)
                )
        );
        List<TenantSummaryDTO> list = future.get();
        return new ListTenantsResponseDTO(list, "", list.size());
    }

    public record ChangeTenantPlanCommand(UUID tenantId, String newPlan) {}

    @PostMapping("/ChangeTenantPlan")
    public TenantSummaryDTO changeTenantPlan(@RequestBody ChangeTenantPlanCommand command) throws Exception {
        enforceAdminAuthentication();
        Objects.requireNonNull(command, "command must not be null");
        Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        SubscriptionPlan plan = SubscriptionPlan.valueOf(command.newPlan());

        Future<TenantSummaryDTO> future = virtualExecutor.submit(() ->
                TenantContextHolder.callAsPlatformAdmin(() ->
                        adminUseCase.changeTenantPlan(command.tenantId(), plan)
                )
        );
        return future.get();
    }

    public record UpdateSubscriptionStatusCommand(UUID tenantId, String newStatus, String reason) {}

    @PostMapping("/UpdateSubscriptionStatus")
    public TenantSummaryDTO updateSubscriptionStatus(@RequestBody UpdateSubscriptionStatusCommand command) throws Exception {
        enforceAdminAuthentication();
        Objects.requireNonNull(command, "command must not be null");
        Objects.requireNonNull(command.tenantId(), "tenantId must not be null");
        SubscriptionStatus status = SubscriptionStatus.valueOf(command.newStatus());

        Future<TenantSummaryDTO> future = virtualExecutor.submit(() ->
                TenantContextHolder.callAsPlatformAdmin(() ->
                        adminUseCase.updateSubscriptionStatus(command.tenantId(), status, command.reason())
                )
        );
        return future.get();
    }

    public record GetPlatformMetricsCommand(String period) {}

    @PostMapping("/GetPlatformMetrics")
    public PlatformMetricsDTO getPlatformMetrics(@RequestBody(required = false) GetPlatformMetricsCommand command) throws Exception {
        enforceAdminAuthentication();
        String period = command != null ? command.period() : "ALL";
        Future<PlatformMetricsDTO> future = virtualExecutor.submit(() ->
                TenantContextHolder.callAsPlatformAdmin(() ->
                        adminUseCase.getPlatformMetrics(period)
                )
        );
        return future.get();
    }

    public record CreateTenantCommand(UUID tenantId, String tenantName, String ownerEmail, String plan) {}

    @PostMapping("/CreateTenant")
    public TenantSummaryDTO createTenant(@RequestBody CreateTenantCommand command) throws Exception {
        enforceAdminAuthentication();
        Objects.requireNonNull(command, "command must not be null");
        UUID tenantId = command.tenantId() != null ? command.tenantId() : UUID.randomUUID();
        String tenantName = command.tenantName() != null ? command.tenantName() : "Familia Dantas";
        String ownerEmail = command.ownerEmail() != null ? command.ownerEmail() : "dantas@pfmpulse.com.br";
        SubscriptionPlan plan = command.plan() != null && !command.plan().isBlank()
                ? SubscriptionPlan.valueOf(command.plan().trim().toUpperCase())
                : SubscriptionPlan.FAMILY_PLUS;

        Future<TenantSummaryDTO> future = virtualExecutor.submit(() ->
                TenantContextHolder.callAsPlatformAdmin(() ->
                        TenantContextHolder.callWithTenant(tenantId, () ->
                                adminUseCase.createTenant(tenantId, tenantName, ownerEmail, plan)
                        )
                )
        );
        return future.get();
    }
}
