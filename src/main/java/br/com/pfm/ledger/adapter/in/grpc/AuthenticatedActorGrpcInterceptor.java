package br.com.pfm.ledger.adapter.in.grpc;

import br.com.pfm.ledger.domain.AccountHolderType;
import br.com.pfm.ledger.infrastructure.AuthenticatedActorContext;
import br.com.pfm.ledger.infrastructure.TenantContextHolder;
import io.grpc.ForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Cryptographic gRPC {@link ServerInterceptor} & internal BFF token verifier.
 * Validates HMAC-SHA256 JWT signatures from the BFF and binds an immutable
 * {@link AuthenticatedActorContext} to Java 25 {@link TenantContextHolder}.
 */
@Component
public class AuthenticatedActorGrpcInterceptor implements ServerInterceptor {

    public static final Metadata.Key<String> AUTHORIZATION_KEY =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    public static final Metadata.Key<String> SERVICE_TOKEN_KEY =
            Metadata.Key.of("x-internal-service-token", Metadata.ASCII_STRING_MARSHALLER);

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String HMAC_SHA256 = "HmacSHA256";

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
            ServerCall<ReqT, RespT> call,
            Metadata headers,
            ServerCallHandler<ReqT, RespT> next) {
        String authHeader = headers.get(AUTHORIZATION_KEY);
        String serviceToken = headers.get(SERVICE_TOKEN_KEY);

        final AuthenticatedActorContext actor;
        try {
            actor = authenticateBearerOrServiceToken(authHeader, serviceToken);
        } catch (ResponseStatusException ex) {
            Status grpcStatus = ex.getStatusCode().value() == HttpStatus.FORBIDDEN.value()
                    ? Status.PERMISSION_DENIED.withDescription(ex.getReason())
                    : Status.UNAUTHENTICATED.withDescription(ex.getReason());
            call.close(grpcStatus, new Metadata());
            return new ServerCall.Listener<>() {};
        }

        ServerCall.Listener<ReqT> delegate = next.startCall(call, headers);
        return new ForwardingServerCallListener.SimpleForwardingServerCallListener<>(delegate) {
            @Override
            public void onMessage(ReqT message) {
                TenantContextHolder.runWithActor(actor, () -> super.onMessage(message));
            }

            @Override
            public void onHalfClose() {
                TenantContextHolder.runWithActor(actor, super::onHalfClose);
            }
        };
    }

    public static AuthenticatedActorContext authenticateBearerOrServiceToken(
            String authHeader, String serviceToken) {
        String jwtSecret = resolveConfiguredSecret();
        String rawToken = extractBearerToken(authHeader);
        if (rawToken == null && serviceToken != null && !serviceToken.isBlank()) {
            rawToken = serviceToken.trim();
        }
        if (rawToken == null || rawToken.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Missing cryptographic authentication token");
        }

        // Direct internal shared service token match (admin service-to-service)
        String adminToken = System.getenv("PFM_INTERNAL_ADMIN_TOKEN");
        if (adminToken != null && !adminToken.isBlank()
                && MessageDigest.isEqual(adminToken.getBytes(StandardCharsets.UTF_8), rawToken.getBytes(StandardCharsets.UTF_8))) {
            return AuthenticatedActorContext.platformAdmin(UUID.fromString("00000000-0000-0000-0000-000000000001"));
        }

        // Standard 3-part HS256 JWT cryptographic verification
        return verifyHs256Jwt(rawToken, jwtSecret);
    }

    public static AuthenticatedActorContext verifyHs256Jwt(String token, String secret) {
        if (secret == null || secret.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "JWT verification secret is not configured");
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Malformed JWT token");
        }
        try {
            byte[] headerBytes = Base64.getUrlDecoder().decode(parts[0]);
            JsonNode headerNode = MAPPER.readTree(headerBytes);
            String alg = headerNode.path("alg").asString("");
            if (!"HS256".equals(alg)) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Unsupported JWT algorithm: " + alg);
            }

            String signingInput = parts[0] + "." + parts[1];
            Mac mac = Mac.getInstance(HMAC_SHA256);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_SHA256));
            byte[] expectedSig = mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8));
            byte[] actualSig = Base64.getUrlDecoder().decode(parts[2]);
            if (!MessageDigest.isEqual(expectedSig, actualSig)) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid JWT cryptographic signature");
            }

            JsonNode claims = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));
            long nowEpoch = Instant.now().getEpochSecond();
            long exp = claims.path("exp").asLong(0L);
            if (exp <= 0L || nowEpoch > exp + 30L) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "JWT token is expired or missing exp claim");
            }
            long nbf = claims.path("nbf").asLong(0L);
            if (nbf > 0L && nowEpoch + 30L < nbf) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "JWT token is not yet valid (nbf)");
            }
            String expectedIss = System.getenv("JWT_ISSUER");
            if (expectedIss != null && !expectedIss.isBlank()
                    && !expectedIss.trim().equals(claims.path("iss").asString(""))) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "JWT issuer mismatch");
            }
            String expectedAud = System.getenv("JWT_AUDIENCE");
            if (expectedAud != null && !expectedAud.isBlank()) {
                String targetAud = expectedAud.trim();
                JsonNode audNode = claims.path("aud");
                boolean audMatched = false;
                if (audNode.isString()) {
                    audMatched = targetAud.equals(audNode.asString(""));
                } else if (audNode.isArray()) {
                    for (JsonNode item : audNode) {
                        if (targetAud.equals(item.asString(""))) {
                            audMatched = true;
                            break;
                        }
                    }
                }
                if (!audMatched) {
                    throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "JWT audience mismatch");
                }
            }

            boolean isPlatformAdmin = claims.path("platform_admin").asBoolean(false)
                    || "PLATFORM_ADMIN".equalsIgnoreCase(claims.path("role").asString(""));
            UUID actorUserId = parseUuidOrDefault(claims.path("sub").asString(""),
                    UUID.fromString("00000000-0000-0000-0000-000000000001"));
            if (isPlatformAdmin) {
                return AuthenticatedActorContext.platformAdmin(actorUserId);
            }

            String tenantStr = claims.path("tenant_id").asString("");
            UUID tenantId = TenantContextHolder.parseValidTenantUuid(tenantStr);
            AccountHolderType holderType = AccountHolderType.fromStringOrDefault(claims.path("holder_type").asString("PF"));
            boolean mfaVerified = claims.path("mfa_verified").asBoolean(false);
            return AuthenticatedActorContext.tenantOwner(tenantId, actorUserId, holderType, mfaVerified);
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "JWT verification failed");
        }
    }

    public static AuthenticatedActorContext verifyHttpRequestActor(HttpServletRequest request, boolean requireAdmin) {
        String authHeader = request != null ? request.getHeader("Authorization") : null;
        String serviceToken = request != null ? request.getHeader("X-Internal-Service-Token") : null;

        AuthenticatedActorContext actor = null;
        if ((authHeader != null && !authHeader.isBlank()) || (serviceToken != null && !serviceToken.isBlank())) {
            actor = authenticateBearerOrServiceToken(authHeader, serviceToken);
        } else {
            actor = TenantContextHolder.currentActor().orElse(null);
        }

        if (actor == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Missing cryptographic authentication token");
        }
        if (requireAdmin && !actor.platformAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Requires verified PLATFORM_ADMIN privileges");
        }
        return actor;
    }

    /**
     * Resolves the cryptographically verified actor from the active HTTP request or ScopedValue
     * and enforces {@code actor.tenantId().equals(requestedTenantId)} (401 if unauthenticated, 403 on mismatch).
     */
    public static AuthenticatedActorContext resolveAndVerifyTenantActor(UUID requestedTenantId) {
        java.util.Objects.requireNonNull(requestedTenantId, "tenantId must not be null");
        AuthenticatedActorContext actor;
        org.springframework.web.context.request.RequestAttributes attrs =
                org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (attrs instanceof org.springframework.web.context.request.ServletRequestAttributes servletAttrs) {
            actor = verifyHttpRequestActor(servletAttrs.getRequest(), false);
        } else {
            actor = TenantContextHolder.currentActor()
                    .orElseThrow(() -> new ResponseStatusException(
                            HttpStatus.UNAUTHORIZED, "Missing cryptographic authentication token"));
        }
        if (actor.tenantId() == null || !actor.tenantId().equals(requestedTenantId)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Authenticated actor tenant does not match requested tenantId");
        }
        return actor;
    }

    private static String resolveConfiguredSecret() {
        String s = System.getenv("PFM_INTERNAL_JWT_SECRET");
        if (s == null || s.isBlank()) {
            s = System.getenv("JWT_SECRET");
        }
        return s;
    }

    private static String extractBearerToken(String authHeader) {
        if (authHeader == null) {
            return null;
        }
        String trimmed = authHeader.trim();
        if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return trimmed.substring(7).trim();
        }
        return null;
    }

    private static UUID parseUuidOrDefault(String raw, UUID fallback) {
        try {
            return (raw != null && !raw.isBlank()) ? UUID.fromString(raw.trim()) : fallback;
        } catch (IllegalArgumentException ex) {
            return fallback;
        }
    }
}
