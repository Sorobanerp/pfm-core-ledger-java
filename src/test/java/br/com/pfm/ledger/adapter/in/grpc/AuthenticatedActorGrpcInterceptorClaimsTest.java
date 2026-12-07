package br.com.pfm.ledger.adapter.in.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import br.com.pfm.ledger.infrastructure.AuthenticatedActorContext;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class AuthenticatedActorGrpcInterceptorClaimsTest {

    private static final String SECRET = "core-ledger-test-hs256-secret-32bytes!";
    private static final UUID TENANT_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID USER_ID = UUID.fromString("22222222-2222-4222-8222-222222222222");

    private static String signJwt(String payloadJson) throws Exception {
        String header = Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payload = Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        String input = header + "." + payload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
        return input + "." + sig;
    }

    @Test
    void verifyHs256JwtAcceptsValidNotBeforeAndRejectsFutureNotBefore() throws Exception {
        long now = Instant.now().getEpochSecond();
        String validPayload = String.format(
                "{\"sub\":\"%s\",\"tenant_id\":\"%s\",\"role\":\"OWNER\",\"exp\":%d,\"nbf\":%d}",
                USER_ID, TENANT_ID, now + 3600, now - 60);
        AuthenticatedActorContext actor = AuthenticatedActorGrpcInterceptor.verifyHs256Jwt(signJwt(validPayload), SECRET);
        assertNotNull(actor);
        assertEquals(TENANT_ID, actor.tenantId());

        String futureNbfPayload = String.format(
                "{\"sub\":\"%s\",\"tenant_id\":\"%s\",\"role\":\"OWNER\",\"exp\":%d,\"nbf\":%d}",
                USER_ID, TENANT_ID, now + 3600, now + 600);
        ResponseStatusException ex = assertThrows(
                ResponseStatusException.class,
                () -> AuthenticatedActorGrpcInterceptor.verifyHs256Jwt(signJwt(futureNbfPayload), SECRET));
        assertEquals(401, ex.getStatusCode().value());
    }
}
