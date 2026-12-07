package br.com.pfm.ledger.application.service;

/**
 * Thrown when an authenticated actor violates Zero-Trust tenant isolation,
 * Family RBAC policy, or MFA verification requirements (OWASP A01 / LGPD Art. 18).
 */
public class AccessDeniedException extends SecurityException {

    public AccessDeniedException(String message) {
        super(message);
    }
}
