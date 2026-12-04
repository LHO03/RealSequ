package com.docversion.dlp.api;

/** Type-specific format/checksum validation; PASS does not establish issuance. */
public enum ValidationStatus {
    PASS,
    FAIL,
    UNKNOWN,
    NOT_APPLICABLE
}
