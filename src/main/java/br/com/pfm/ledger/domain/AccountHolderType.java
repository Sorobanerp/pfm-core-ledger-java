package br.com.pfm.ledger.domain;

/**
 * Single-Owner Account Holder Type (PF = Pessoa Física, PJ = Pessoa Jurídica).
 */
public enum AccountHolderType {
    PF,
    PJ;

    public static AccountHolderType fromStringOrDefault(String raw) {
        if (raw == null || raw.isBlank()) {
            return PF;
        }
        return AccountHolderType.valueOf(raw.trim().toUpperCase());
    }
}
