package br.com.pfm.ledger.application.service;

/** Raised when an NFC-e 44-digit access key was already ingested for the current tenant (RN04). */
public class DuplicateReceiptException extends RuntimeException {

    private final String accessKey;

    public DuplicateReceiptException(String accessKey) {
        super("duplicate SEFAZ NFC-e 44-digit access_key already ingested for tenant");
        this.accessKey = accessKey;
    }

    public String accessKey() {
        return accessKey;
    }
}
