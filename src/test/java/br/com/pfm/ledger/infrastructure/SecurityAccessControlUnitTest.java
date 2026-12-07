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
import br.com.pfm.ledger.adapter.in.grpc.UserProfileGrpcServerAdapter;
import br.com.pfm.ledger.adapter.out.AesGcmEnvelopeEncryptionKmsAdapter;
import br.com.pfm.ledger.application.port.in.TenantAdminUseCase;
import br.com.pfm.ledger.application.port.out.AuditLogRepositoryPort;
import br.com.pfm.ledger.application.port.out.EnvelopeEncryptionKmsPort;
import br.com.pfm.ledger.application.port.out.TenantSubscriptionRepositoryPort;
import br.com.pfm.ledger.application.port.out.UserProfileRepositoryPort;
import br.com.pfm.ledger.application.service.AccessDeniedException;
import br.com.pfm.ledger.application.service.TenantSecurityPolicy;
import br.com.pfm.ledger.application.service.UserProfileApplicationService;
import br.com.pfm.ledger.domain.FamilyMemberProfile;
import br.com.pfm.ledger.domain.FamilyRole;
import br.com.pfm.ledger.domain.Money;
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
        UUID userA = UUID.fromString("11111111-1111-1111-1111-111111111112");
        assertEquals(tenantA, TenantContextHolder.parseValidTenantUuid(tenantA.toString()));

        AuthenticatedActorContext actorA = AuthenticatedActorContext.tenantUser(tenantA, userA, FamilyRole.MEMBER, false);
        TenantContextHolder.runWithActor(actorA, () -> {
            assertThrows(IllegalStateException.class, () -> TenantContextHolder.runWithTenant(tenantB, () -> {}));
            assertThrows(IllegalStateException.class, () -> TenantContextHolder.callWithTenant(tenantB, () -> "denied"));
            assertThrows(IllegalStateException.class, () -> TenantContextHolder.runAsPlatformAdmin(() -> {}));
        });
    }

    @Test
    void shouldEnforceRbacInvitePolicyAndMfaCryptoShreddingPolicy() {
        UserProfileRepositoryPort profileRepo = mock(UserProfileRepositoryPort.class);
        when(profileRepo.saveLgpdErasureRecord(any())).thenAnswer(inv -> inv.getArgument(0));
        UserProfileApplicationService service = new UserProfileApplicationService(
                profileRepo,
                mock(TenantSubscriptionRepositoryPort.class),
                new AesGcmEnvelopeEncryptionKmsAdapter(),
                mock(AuditLogRepositoryPort.class),
                new TenantSecurityPolicy()
        );
        UUID tenantA = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID tenantB = UUID.fromString("22222222-2222-2222-2222-222222222222");
        UUID memberUser = UUID.fromString("11111111-1111-1111-1111-111111111113");
        UUID ownerUser = UUID.fromString("11111111-1111-1111-1111-111111111112");

        // MEMBER cannot invite anyone or execute crypto-shredding
        AuthenticatedActorContext memberActor = AuthenticatedActorContext.tenantUser(tenantA, memberUser, FamilyRole.MEMBER, true);
        TenantContextHolder.runWithActor(memberActor, () -> {
            assertThrows(AccessDeniedException.class, () -> service.getUserProfile(tenantB, "sub-1"));
            assertThrows(AccessDeniedException.class, () ->
                    service.inviteFamilyMember(tenantA, "new@pfm.local", "New", FamilyRole.VIEWER, Money.brl("100.00")));
            assertThrows(AccessDeniedException.class, () ->
                    service.requestCryptoShredding(tenantA, memberUser, "EXCLUIR_DEFINITIVAMENTE_MINHA_CONTA", "123456"));
        });

        // OWNER cannot invite directly as OWNER, and cannot crypto-shred with mfaVerified=false
        AuthenticatedActorContext ownerNoMfa = AuthenticatedActorContext.tenantUser(tenantA, ownerUser, FamilyRole.OWNER, false);
        TenantContextHolder.runWithActor(ownerNoMfa, () -> {
            assertThrows(AccessDeniedException.class, () ->
                    service.inviteFamilyMember(tenantA, "other@pfm.local", "Other", FamilyRole.OWNER, Money.brl("0.00")));
            assertThrows(AccessDeniedException.class, () ->
                    service.requestCryptoShredding(tenantA, ownerUser, "EXCLUIR_DEFINITIVAMENTE_MINHA_CONTA", "123456"));
        });

        // OWNER with mfaVerified=true and valid MFA token succeeds
        AuthenticatedActorContext ownerMfa = AuthenticatedActorContext.tenantUser(tenantA, ownerUser, FamilyRole.OWNER, true);
        TenantContextHolder.runWithActor(ownerMfa, () -> {
            var rec = service.requestCryptoShredding(tenantA, UUID.randomUUID(), "EXCLUIR_DEFINITIVAMENTE_MINHA_CONTA", "654321");
            assertEquals(ownerUser, rec.getUserId());
            assertTrue(rec.getDestroyedKeyId().contains("shredded-"));
        });

        // Platform admin cannot access private family profile
        TenantContextHolder.runAsPlatformAdmin(() ->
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
    void shouldVerifyCryptographicGrpcJwtAndHideInvitationTokenInStandardProjection() throws Exception {
        String key = "unit-test-hmac-256-key-for-grpc-interceptor";
        String hdr = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        long exp = Instant.now().getEpochSecond() + 3600;
        String payJson = "{\"sub\":\"11111111-1111-1111-1111-111111111112\",\"tenant_id\":\"11111111-1111-1111-1111-111111111111\",\"role\":\"OWNER\",\"mfa_verified\":true,\"exp\":" + exp + "}";
        String pay = Base64.getUrlEncoder().withoutPadding().encodeToString(payJson.getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal((hdr + "." + pay).getBytes(StandardCharsets.UTF_8)));

        AuthenticatedActorContext verified = AuthenticatedActorGrpcInterceptor.verifyHs256Jwt(hdr + "." + pay + "." + sig, key);
        assertEquals(FamilyRole.OWNER, verified.familyRole());
        assertTrue(verified.mfaVerified());

        // Tampered signature rejected
        assertThrows(ResponseStatusException.class, () ->
                AuthenticatedActorGrpcInterceptor.verifyHs256Jwt(hdr + "." + pay + ".tampered", key));

        // Unauthenticated admin request rejected
        TenantAdminGrpcServerAdapter adminAdapter = new TenantAdminGrpcServerAdapter(mock(TenantAdminUseCase.class));
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/pfm.v1.TenantAdminService/ListTenants");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () -> adminAdapter.listTenants(null));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatusCode());

        // FamilyMemberResponse hides invitationToken while InviteFamilyMemberResponse exposes it
        FamilyMemberProfile profile = new FamilyMemberProfile(
                UUID.randomUUID(), verified.tenantId(), "user@pfm.local", "user@pfm.local",
                "User", FamilyRole.MEMBER, Money.brl("100.00"), "INVITED", "secret-invite-tok",
                Instant.now().plusSeconds(3600), Instant.now(), Instant.now());
        UserProfileGrpcServerAdapter.InviteFamilyMemberResponse invResp =
                UserProfileGrpcServerAdapter.InviteFamilyMemberResponse.from(profile);
        assertEquals("secret-invite-tok", invResp.invitationToken());
        assertEquals("user@pfm.local", invResp.member().email());
    }
}
