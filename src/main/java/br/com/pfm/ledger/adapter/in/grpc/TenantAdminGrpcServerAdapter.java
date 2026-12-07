package br.com.pfm.ledger.adapter.in.grpc;

import br.com.pfm.ledger.application.port.in.TenantAdminUseCase;
import br.com.pfm.ledger.application.port.in.TenantAdminUseCase.PlatformMetricsDTO;
import br.com.pfm.ledger.application.port.in.TenantAdminUseCase.TenantSummaryDTO;
import br.com.pfm.ledger.domain.SubscriptionPlan;
import br.com.pfm.ledger.domain.SubscriptionStatus;
import br.com.pfm.ledger.infrastructure.AuthenticatedActorContext;
import br.com.pfm.ledger.infrastructure.TenantContextHolder;
import jakarta.servlet.http.HttpServletRequest;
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
 * Operates on Java 25 Virtual Threads and enforces verified platformAdmin actor context
 * via {@link AuthenticatedActorGrpcInterceptor}.
 */
@RestController
@RequestMapping("/pfm.v1.TenantAdminService")
public class TenantAdminGrpcServerAdapter {

    private final TenantAdminUseCase adminUseCase;
    private final ExecutorService virtualExecutor;

    public TenantAdminGrpcServerAdapter(TenantAdminUseCase adminUseCase) {
        this.adminUseCase = Objects.requireNonNull(adminUseCase, "adminUseCase must not be null");
        this.virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
    }

    private void enforceAdminAuthentication() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (!(attrs instanceof ServletRequestAttributes servletAttrs)) {
            if (TenantContextHolder.getActorContext().isPresent() && !TenantContextHolder.isPlatformAdmin()) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Requires verified PLATFORM_ADMIN privileges");
            }
            return;
        }
        HttpServletRequest request = servletAttrs.getRequest();
        AuthenticatedActorContext actor = AuthenticatedActorGrpcInterceptor.verifyHttpRequestActor(request, true);
        if (actor == null || !actor.platformAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Requires verified PLATFORM_ADMIN privileges");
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
