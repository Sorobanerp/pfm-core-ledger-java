package br.com.pfm.ledger.domain;

/**
 * Official SaaS Subscription Plans for Single-Owner PF / PJ accounts (v2.0.0).
 */
public enum SubscriptionPlan {
    FREE(1, 3),
    INDIVIDUAL_PRO(10, 30),
    BUSINESS_PJ(20, 100);

    private final int defaultMaxCards;
    private final int defaultMonthlyPdfQuota;

    SubscriptionPlan(int defaultMaxCards, int defaultMonthlyPdfQuota) {
        this.defaultMaxCards = defaultMaxCards;
        this.defaultMonthlyPdfQuota = defaultMonthlyPdfQuota;
    }

    public int getDefaultMaxCards() {
        return defaultMaxCards;
    }

    public int getDefaultMonthlyPdfQuota() {
        return defaultMonthlyPdfQuota;
    }
}
