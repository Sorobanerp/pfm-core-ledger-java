package br.com.pfm.ledger.domain;

/**
 * Subscription Lifecycle Status (Single-Owner PF / PJ).
 */
public enum SubscriptionStatus {
    TRIAL(true, true),
    ACTIVE(true, true),
    PAST_DUE(true, true),
    SUSPENDED(false, true),
    CRYPTO_SHREDDED(false, false);

    private final boolean ingestionAllowed;
    private final boolean readOnlyAllowed;

    SubscriptionStatus(boolean ingestionAllowed, boolean readOnlyAllowed) {
        this.ingestionAllowed = ingestionAllowed;
        this.readOnlyAllowed = readOnlyAllowed;
    }

    public boolean isIngestionAllowed() {
        return ingestionAllowed;
    }

    public boolean isReadOnlyAllowed() {
        return readOnlyAllowed;
    }
}
