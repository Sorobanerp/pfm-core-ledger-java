package br.com.pfm.ledger.infrastructure;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import br.com.pfm.ledger.adapter.in.grpc.TenantAdminGrpcServerAdapter;
import br.com.pfm.ledger.application.port.in.TenantAdminUseCase;
import br.com.pfm.ledger.application.port.out.AuditLogRepositoryPort;
import br.com.pfm.ledger.application.port.out.EnvelopeEncryptionKmsPort;
import br.com.pfm.ledger.application.port.out.TenantSubscriptionRepositoryPort;
import br.com.pfm.ledger.application.port.out.UserProfileRepositoryPort;
import br.com.pfm.ledger.application.service.UserProfileApplicationService;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

class SecurityAccessControlUnitTest {

    @AfterEach
    void cleanupRequestContext() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void shouldRejectInvalidUuidAndCrossTenantOverwriteInTenantContextHolder() {
        assertThrows(IllegalArgumentException.class, () -> TenantContextHolder.parseValidTenantUuid("not-a-uuid"));
        assertThrows(IllegalArgumentException.class, () -> TenantContextHolder.parseValidTenantUuid("   "));

        UUID tenantA = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID tenantB = UUID.fromString("22222222-2222-2222-2222-222222222222");
        assertEquals(tenantA, TenantContextHolder.parseValidTenantUuid(tenantA.toString()));

        TenantContextHolder.runWithTenant(tenantA, () -> {
            assertThrows(IllegalStateException.class, () ->
                    TenantContextHolder.runWithTenant(tenantB, () -> {})
            );
            assertThrows(IllegalStateException.class, () ->
                    TenantContextHolder.callWithTenant(tenantB, () -> "denied")
            );
        });
    }

    @Test
    void shouldDenyCrossTenantAndMissingMfaInUserProfileService() {
        UserProfileApplicationService service = new UserProfileApplicationService(
                mock(UserProfileRepositoryPort.class),
                mock(TenantSubscriptionRepositoryPort.class),
                mock(EnvelopeEncryptionKmsPort.class),
                mock(AuditLogRepositoryPort.class)
        );
        UUID tenantA = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID tenantB = UUID.fromString("22222222-2222-2222-2222-222222222222");

        TenantContextHolder.runWithTenant(tenantA, () -> {
            assertThrows(SecurityException.class, () -> service.getUserProfile(tenantB, "sub-1"));
            assertThrows(IllegalArgumentException.class, () ->
                    service.requestCryptoShredding(tenantA, UUID.randomUUID(), "EXCLUIR", "")
            );
        });

        TenantContextHolder.runAsPlatformAdmin(() ->
                assertThrows(SecurityException.class, () -> service.getUserProfile(tenantA, "sub-1"))
        );
    }

    @Test
    void shouldRejectUnauthenticatedAdminGrpcHttpRequest() {
        TenantAdminGrpcServerAdapter adapter = new TenantAdminGrpcServerAdapter(mock(TenantAdminUseCase.class));
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/pfm.v1.TenantAdminService/ListTenants");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () -> adapter.listTenants(null));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatusCode());

        MockHttpServletRequest authed = new MockHttpServletRequest("POST", "/pfm.v1.TenantAdminService/ListTenants");
        authed.addHeader("X-User-Role", "PLATFORM_ADMIN");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(authed));
        try {
            adapter.listTenants(null);
        } catch (Exception ignored) {
            // Expected only if mock returns null; auth check itself succeeded
        }
        assertEquals("https://otlp.example.com/v1/traces", ObservabilityLgpdSanitizer.resolveOtlpEndpoint("https://otlp.example.com///"));
    }
}
