package br.com.pfm.ledger.domain;

/**
 * Thrown when an accounting operation attempts an illegal state transition on a terminal
 * {@link LedgerEntry} (e.g., reconciling a {@code FINALIZED}, {@code REVERSED}, or {@code SHREDDED}
 * entry directly instead of issuing a compensating entry per RN03).
 */
public class IllegalStateTransitionException extends RuntimeException {

    public IllegalStateTransitionException(String message) {
        super(message);
    }
}
