package br.com.pfm.ledger.infrastructure;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import br.com.pfm.ledger.adapter.in.grpc.AuthenticatedActorGrpcInterceptor;
import br.com.pfm.ledger.adapter.in.grpc.TenantAdminGrpcServerAdapter;
import br.com.pfm.ledger.adapter.out.AesGcmEnvelopeEncryptionKmsAdapter;
import br.com.pfm.ledger.application.port.in.TenantAdminUseCase;
import br.com.pfm.ledger.application.port.out.AuditLogRepositoryPort;
import br.com.pfm.ledger.application.port.out.UserProfileRepositoryPort;
import br.com.pfm.ledger.application.service.AccessDeniedException;
import br.com.pfm.ledger.application.service.TenantSecurityPolicy;
import br.com.pfm.ledger.application.service.UserProfileApplicationService;
import br.com.pfm.ledger.domain.AccountHolderType;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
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
    void shouldRejectInvalidUuidCrossTenantOverwriteAndPrivilegeEscalation() {
        assertThrows(IllegalArgumentException.class, () -> TenantContextHolder.parseValidTenantUuid("not-a-uuid"));
        assertThrows(IllegalArgumentException.class, () -> TenantContextHolder.parseValidTenantUuid("   "));

        UUID tenantA = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID tenantB = UUID.fromString("22222222-2222-2222-2222-222222222222");
        UUID ownerA = UUID.fromString("11111111-1111-1111-1111-111111111112");
        assertEquals(tenantA, TenantContextHolder.parseValidTenantUuid(tenantA.toString()));

        AuthenticatedActorContext actorA = AuthenticatedActorContext.tenantOwner(tenantA, ownerA, AccountHolderType.PF, false);
        AuthenticatedActorContext actorB = AuthenticatedActorContext.tenantOwner(tenantB, UUID.randomUUID(), AccountHolderType.PF, false);
        AuthenticatedActorContext admin = AuthenticatedActorContext.platformAdmin(UUID.randomUUID());
        TenantContextHolder.runWithActor(actorA, () -> {
            assertThrows(IllegalStateException.class, () -> TenantContextHolder.runWithActor(actorB, () -> {}));
            assertThrows(IllegalStateException.class, () -> TenantContextHolder.callWithActor(actorB, () -> "denied"));
            assertThrows(IllegalStateException.class, () -> TenantContextHolder.runWithActor(admin, () -> {}));
        });
    }

    @Test
    void shouldEnforceSingleOwnerIsolationAndMfaCryptoShreddingPolicy() {
        UserProfileRepositoryPort profileRepo = mock(UserProfileRepositoryPort.class);
        when(profileRepo.saveLgpdErasureRecord(any())).thenAnswer(inv -> inv.getArgument(0));
        UserProfileApplicationService service = new UserProfileApplicationService(
                profileRepo,
                new AesGcmEnvelopeEncryptionKmsAdapter(),
                mock(AuditLogRepositoryPort.class),
                new TenantSecurityPolicy()
        );
        UUID tenantA = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID tenantB = UUID.fromString("22222222-2222-2222-2222-222222222222");
        UUID ownerUser = UUID.fromString("11111111-1111-1111-1111-111111111112");

        // Owner without MFA cannot crypto-shred and cannot access tenant B
        AuthenticatedActorContext ownerNoMfa = AuthenticatedActorContext.tenantOwner(tenantA, ownerUser, AccountHolderType.PF, false);
        TenantContextHolder.runWithActor(ownerNoMfa, () -> {
            assertThrows(AccessDeniedException.class, () -> service.getUserProfile(tenantB, "sub-1"));
            assertThrows(AccessDeniedException.class, () ->
                    service.requestCryptoShredding(tenantA, ownerUser, "EXCLUIR_DEFINITIVAMENTE_MINHA_CONTA", "123456"));
        });

        // Owner with verified MFA cannot crypto-shred with mismatched ownerId, succeeds with matching ownerId
        AuthenticatedActorContext ownerMfa = AuthenticatedActorContext.tenantOwner(tenantA, ownerUser, AccountHolderType.PJ, true);
        TenantContextHolder.runWithActor(ownerMfa, () -> {
            assertThrows(AccessDeniedException.class, () ->
                    service.requestCryptoShredding(tenantA, UUID.randomUUID(), "EXCLUIR_DEFINITIVAMENTE_MINHA_CONTA", "654321"));
            var rec = service.requestCryptoShredding(tenantA, ownerUser, "EXCLUIR_DEFINITIVAMENTE_MINHA_CONTA", "654321");
            assertEquals(ownerUser, rec.getUserId());
            assertTrue(rec.getDestroyedKeyId().contains("shredded-"));
        });

        // Platform admin cannot access private tenant profile
        TenantContextHolder.runWithActor(AuthenticatedActorContext.platformAdmin(UUID.randomUUID()), () ->
                assertThrows(AccessDeniedException.class, () -> service.getUserProfile(tenantA, "sub-1")));
    }

    @Test
    void shouldIrreversiblyDestroyRandomDekOnCryptoShredding() {
        AesGcmEnvelopeEncryptionKmsAdapter kms = new AesGcmEnvelopeEncryptionKmsAdapter();
        UUID tenantId = UUID.randomUUID();
        byte[] secret = "fatura-itau-pdf-pass".getBytes(StandardCharsets.UTF_8);

        byte[] ciphertext = kms.encryptForTenant(tenantId, secret);
        assertArrayEquals(secret, kms.decryptForTenant(tenantId, ciphertext));

        String destroyedId = kms.destroyTenantDek(tenantId);
        assertNotNull(destroyedId);
        assertThrows(IllegalStateException.class, () -> kms.decryptForTenant(tenantId, ciphertext));
        assertThrows(IllegalStateException.class, () -> kms.encryptForTenant(tenantId, secret));
    }

    @Test
    void shouldVerifyCryptographicGrpcJwtForSingleOwnerPfPj() throws Exception {
        String key = "unit-test-hmac-256-key-for-grpc-interceptor";
        String hdr = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        long exp = Instant.now().getEpochSecond() + 3600;
        String payJson = "{\"sub\":\"11111111-1111-1111-1111-111111111112\",\"tenant_id\":\"11111111-1111-1111-1111-111111111111\",\"holder_type\":\"PJ\",\"mfa_verified\":true,\"exp\":" + exp + "}";
        String pay = Base64.getUrlEncoder().withoutPadding().encodeToString(payJson.getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal((hdr + "." + pay).getBytes(StandardCharsets.UTF_8)));

        AuthenticatedActorContext verified = AuthenticatedActorGrpcInterceptor.verifyHs256Jwt(hdr + "." + pay + "." + sig, key);
        assertEquals(AccountHolderType.PJ, verified.holderType());
        assertTrue(verified.mfaVerified());

        assertThrows(ResponseStatusException.class, () ->
                AuthenticatedActorGrpcInterceptor.verifyHs256Jwt(hdr + "." + pay + ".tampered", key));

        TenantAdminGrpcServerAdapter adminAdapter = new TenantAdminGrpcServerAdapter(mock(TenantAdminUseCase.class));
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/pfm.v1.TenantAdminService/ListTenants");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () -> adminAdapter.listTenants(null));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatusCode());
    }
}
